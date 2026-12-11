//! JNI for offline downloads and the offline player (DownloadsNative.kt).
use std::sync::{Arc, Mutex};

use jni::{
    JNIEnv,
    objects::{JObject, JObjectArray, JString},
    sys::{jboolean, jint, jlong, jstring},
};
use once_cell::sync::Lazy;

use crate::jni_utils::{
    guard,
    jni_bridge::{BridgeArg, JavaCallback, dispatch},
};

// DownloadsListener:
//   void onProgress(String uri, long done, long total)
//   void onOfflineEvent(String type, String uri, long positionMs)
const METHOD_PROGRESS: usize = 0;
const METHOD_OFFLINE_EVENT: usize = 1;
const METHODS: [(&str, &str); 2] = [
    ("onProgress", "(Ljava/lang/String;JJ)V"),
    ("onOfflineEvent", "(Ljava/lang/String;Ljava/lang/String;J)V"),
];

static LISTENER: Lazy<Mutex<Option<Arc<JavaCallback>>>> = Lazy::new(|| Mutex::new(None));

fn listener() -> Option<Arc<JavaCallback>> {
    LISTENER.lock().ok()?.clone()
}

/// Forwards an offline player event (track, preload, end, unavailable) to Kotlin.
pub fn offline_event(kind: &str, uri: &str, position_ms: u32) {
    if let Some(cb) = listener() {
        dispatch(
            cb,
            METHOD_OFFLINE_EVENT,
            vec![
                BridgeArg::Str(kind.to_owned()),
                BridgeArg::Str(uri.to_owned()),
                BridgeArg::Long(position_ms as i64),
            ],
        );
    }
}

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, librespot_core::Error> {
    env.get_string(value)
        .map(Into::into)
        .map_err(librespot_core::Error::invalid_argument)
}

fn throw(env: &mut JNIEnv, what: &str, error: impl std::fmt::Display) {
    let _ = env.throw_new("java/lang/IllegalStateException", format!("Cannot {what}: {error}"));
}

fn to_jstring(env: &mut JNIEnv, value: String) -> jstring {
    env.new_string(value).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_registerListener")]
pub extern "system" fn register_listener(mut env: JNIEnv, _this: JObject, callback: JObject) {
    guard("DownloadsNative.registerListener", (), || {
        match JavaCallback::register(&mut env, callback, &METHODS) {
            Ok(cb) => *LISTENER.lock().unwrap() = Some(cb),
            Err(e) => error!("cannot register the downloads listener: {e}"),
        }
    })
}

/// Points downloads at the signed-in account (null when signed out).
#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_setAccount")]
pub extern "system" fn set_account(mut env: JNIEnv, _this: JObject, username: JString) {
    guard("DownloadsNative.setAccount", (), || {
        let username = if username.is_null() { None } else { string(&mut env, &username).ok() };
        if let Err(e) = crate::downloads::set_account(username.as_deref()) {
            throw(&mut env, "switch the downloads account", e);
        }
    })
}

/// Downloads one song or episode; blocks until done and returns its index entry as JSON.
#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_download")]
pub extern "system" fn download(mut env: JNIEnv, _this: JObject, uri: JString, quality: jint) -> jstring {
    guard("DownloadsNative.download", std::ptr::null_mut(), || {
        let result = (|| -> Result<String, librespot_core::Error> {
            let uri = string(&mut env, &uri)?;
            let session = crate::session::with_session(Clone::clone)?;
            let quality = crate::downloads::Quality::from_index(quality);
            let listener = listener();
            let progress_uri = uri.clone();
            let mut last_reported = 0u64;
            let entry = crate::network_rt().block_on(crate::downloads::download(
                &session,
                &uri,
                quality,
                move |done, total| {
                    // About every 256 KiB is plenty for a progress ring.
                    if done != total && done.saturating_sub(last_reported) < 256 * 1024 {
                        return;
                    }
                    last_reported = done;
                    if let Some(cb) = listener.clone() {
                        dispatch(
                            cb,
                            METHOD_PROGRESS,
                            vec![
                                BridgeArg::Str(progress_uri.clone()),
                                BridgeArg::Long(done as i64),
                                BridgeArg::Long(total as i64),
                            ],
                        );
                    }
                },
            ))?;
            serde_json::to_string(&entry).map_err(librespot_core::Error::internal)
        })();
        match result {
            Ok(json) => to_jstring(&mut env, json),
            Err(e) => {
                throw(&mut env, "download", e);
                std::ptr::null_mut()
            }
        }
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_cancel")]
pub extern "system" fn cancel(mut env: JNIEnv, _this: JObject, uri: JString) {
    guard("DownloadsNative.cancel", (), || {
        if let Ok(uri) = string(&mut env, &uri) {
            crate::downloads::cancel(&uri);
        }
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_remove")]
pub extern "system" fn remove(mut env: JNIEnv, _this: JObject, uris: JObjectArray) {
    guard("DownloadsNative.remove", (), || {
        let result = (|| -> Result<(), librespot_core::Error> {
            let count = env.get_array_length(&uris).map_err(librespot_core::Error::internal)?;
            let mut list = Vec::with_capacity(count as usize);
            for i in 0..count {
                let item = env.get_object_array_element(&uris, i).map_err(librespot_core::Error::internal)?;
                list.push(string(&mut env, &JString::from(item))?);
            }
            crate::downloads::remove(&list)
        })();
        if let Err(e) = result {
            throw(&mut env, "remove downloads", e);
        }
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_removeAll")]
pub extern "system" fn remove_all(mut env: JNIEnv, _this: JObject) {
    guard("DownloadsNative.removeAll", (), || {
        if let Err(e) = crate::downloads::remove_all() {
            throw(&mut env, "remove all downloads", e);
        }
    })
}

/// Every complete download as a JSON array of index entries.
#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_list")]
pub extern "system" fn list(mut env: JNIEnv, _this: JObject) -> jstring {
    guard("DownloadsNative.list", std::ptr::null_mut(), || {
        let json = serde_json::to_string(&crate::downloads::list()).unwrap_or_else(|_| "[]".into());
        to_jstring(&mut env, json)
    })
}

/// Saved metadata of downloaded items (JSON array of track / episode JSON; missing ones skipped).
#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_savedMetadata")]
pub extern "system" fn saved_metadata(mut env: JNIEnv, _this: JObject, uris: JObjectArray) -> jstring {
    guard("DownloadsNative.savedMetadata", std::ptr::null_mut(), || {
        let count = env.get_array_length(&uris).unwrap_or(0);
        let mut items = Vec::with_capacity(count as usize);
        for i in 0..count {
            let Ok(item) = env.get_object_array_element(&uris, i) else { continue };
            let Ok(uri) = string(&mut env, &JString::from(item)) else { continue };
            if let Some(json) = crate::downloads::saved_json(&uri) {
                items.push(json);
            }
        }
        to_jstring(&mut env, format!("[{}]", items.join(",")))
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_storageUsed")]
pub extern "system" fn storage_used(_env: JNIEnv, _this: JObject) -> jlong {
    guard("DownloadsNative.storageUsed", 0, || crate::downloads::storage_used() as jlong)
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_offlineLoad")]
pub extern "system" fn offline_load(
    mut env: JNIEnv,
    _this: JObject,
    uri: JString,
    start_playing: jboolean,
    position_ms: jlong,
) -> jboolean {
    guard("DownloadsNative.offlineLoad", 0, || {
        let Ok(uri) = string(&mut env, &uri) else { return 0 };
        match crate::offline_player::load(&uri, start_playing != 0, position_ms.max(0) as u32) {
            Ok(()) => 1,
            Err(e) => {
                warn!("offline load of {uri} failed: {e}");
                0
            }
        }
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_offlineBegin")]
pub extern "system" fn offline_begin(_env: JNIEnv, _this: JObject) {
    guard("DownloadsNative.offlineBegin", (), crate::offline_player::begin)
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_canPlayOffline")]
pub extern "system" fn can_play_offline(mut env: JNIEnv, _this: JObject, uri: JString) -> jboolean {
    guard("DownloadsNative.canPlayOffline", 0, || {
        string(&mut env, &uri).is_ok_and(|uri| crate::downloads::is_offline_playable(&uri)) as jboolean
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_prepareConnect")]
pub extern "system" fn prepare_connect(
    mut env: JNIEnv,
    _this: JObject,
    context: JString,
    uri: JString,
    position_ms: jlong,
) -> jboolean {
    guard("DownloadsNative.prepareConnect", 0, || {
        let (Ok(context), Ok(uri)) = (string(&mut env, &context), string(&mut env, &uri)) else { return 0 };
        match crate::network_rt().block_on(crate::spirc::prepare_offline_return(context, uri, position_ms.max(0) as u32)) {
            Ok(ready) => ready as jboolean,
            Err(error) => {
                debug!("Connect handback is not ready: {error}");
                0
            }
        }
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_offlinePreload")]
pub extern "system" fn offline_preload(mut env: JNIEnv, _this: JObject, uri: JString) {
    guard("DownloadsNative.offlinePreload", (), || {
        if let Ok(uri) = string(&mut env, &uri) {
            let _ = crate::offline_player::preload(&uri);
        }
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_offlinePlay")]
pub extern "system" fn offline_play(_env: JNIEnv, _this: JObject) -> jboolean {
    guard("DownloadsNative.offlinePlay", 0, || crate::offline_player::play().is_ok() as jboolean)
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_offlinePause")]
pub extern "system" fn offline_pause(_env: JNIEnv, _this: JObject) -> jboolean {
    guard("DownloadsNative.offlinePause", 0, || crate::offline_player::pause().is_ok() as jboolean)
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_offlineSeek")]
pub extern "system" fn offline_seek(_env: JNIEnv, _this: JObject, position_ms: jlong) -> jboolean {
    guard("DownloadsNative.offlineSeek", 0, || {
        crate::offline_player::seek(position_ms.max(0) as u32).is_ok() as jboolean
    })
}

#[unsafe(export_name = "Java_app_musique_core_downloads_DownloadsNative_offlineStop")]
pub extern "system" fn offline_stop(_env: JNIEnv, _this: JObject) {
    guard("DownloadsNative.offlineStop", (), crate::offline_player::stop)
}
