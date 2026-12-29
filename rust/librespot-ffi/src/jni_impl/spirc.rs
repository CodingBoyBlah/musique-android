use std::{
    sync::{Arc, Mutex},
    time::Duration,
};

use jni::{
    JNIEnv,
    objects::{JClass, JObject, JObjectArray, JString},
    sys::{jboolean, jint, jlong, jobjectArray, jstring},
};
use librespot_playback::config::Bitrate;
use once_cell::sync::OnceCell;
use serde::{Deserialize, Serialize};

use crate::{
    jni_utils::{
        guard,
        jni_bridge::{JavaCallback, dispatch},
    },
    native::{self, player::PlaybackSettings, queue::QueueItem},
    outifyuri::{OutifyUri, UsernameCache, resolve_uri},
};

// BufferCallback: void started(), void stopped()
pub static BUFFER_CB: OnceCell<Mutex<Option<Arc<JavaCallback>>>> = OnceCell::new();
// DeviceCallback: void becameActive(), void becameInactive(), void volumeChanged(int)
pub static DEVICE_CB: OnceCell<Mutex<Option<Arc<JavaCallback>>>> = OnceCell::new();

pub const METHOD_BUFFER_STARTED: usize = 0;
pub const METHOD_BUFFER_STOPPED: usize = 1;

pub const METHOD_DEVICE_ACTIVE: usize = 0;
pub const METHOD_DEVICE_INACTIVE: usize = 1;
pub const METHOD_DEVICE_VOLUME: usize = 2;

pub fn buffer_cb() -> Option<Arc<JavaCallback>> {
    let m = BUFFER_CB.get()?;
    m.lock().ok()?.clone()
}

pub fn device_cb() -> Option<Arc<JavaCallback>> {
    let m = DEVICE_CB.get()?;
    m.lock().ok()?.clone()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_setTransferPreferences(
    _env: JNIEnv,
    _this: JClass,
    auto_transfer: jboolean,
    smart_transfer: jboolean,
) {
    guard("Spirc.setTransferPreferences", (), || {
        crate::spirc::set_transfer_preferences(auto_transfer != 0, smart_transfer != 0);
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_initializeSpirc(
    mut env: JNIEnv,
    _this: JClass,
    callback: JObject,
    gapless: jboolean,
    normalisation: jboolean,
    bitrate: jint,
    crossfade: jint,
    device_name: JString,
) -> jboolean {
    guard("Spirc.initializeSpirc", 0, || {
        info!("initializing native Spotify playback engine");

        let rt = match crate::TOKIO_RUNTIME.get() {
            Some(rt) => rt,
            None => {
                error!("tokio runtime not available for initialize_spirc");
                return 0;
            }
        };

        let global_callback = match JavaCallback::register(
            &mut env,
            callback,
            &[("initialized", "()V"), ("failed", "()V")],
        ) {
            Ok(c) => c,
            Err(e) => {
                error!("jni register failed for spirc callback: {e}");
                return 0;
            }
        };

        let name: String = match env.get_string(&device_name) {
            Ok(s) => s.into(),
            Err(e) => {
                error!("jni get_string failed for device_name: {e}");
                "Musique".to_string()
            }
        };

        let bitrate_enum = match bitrate {
            320 => Bitrate::Bitrate320,
            160 => Bitrate::Bitrate160,
            96 => Bitrate::Bitrate96,
            _ => Bitrate::Bitrate320,
        };
        let crossfade_ms = crossfade.max(0) as u64;

        crate::spirc::store_settings(
            name,
            gapless != 0,
            normalisation != 0,
            bitrate_enum,
            Duration::from_millis(crossfade_ms),
        );

        rt.handle().spawn(async move {
            match crate::spirc::start_runtime().await {
                Ok(()) => {
                    crate::spirc::set_state(crate::spirc::SpircState::Ready);
                    dispatch(global_callback, 0, vec![]);
                }
                Err(e) => {
                    error!("native playback startup failed: {e}");
                    crate::spirc::set_state(crate::spirc::SpircState::Failed);
                    dispatch(global_callback, 1, vec![]);
                }
            }
        });

        1
    })
}

/// Applies updated playback settings live to the native engine without interrupting playback.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_requestRestart(
    mut env: JNIEnv,
    _this: JClass,
    reason: JString,
    gapless: jboolean,
    normalisation: jboolean,
    bitrate: jint,
    crossfade: jint,
    device_name: JString,
    auto_transfer: jboolean,
) -> jboolean {
    guard("Spirc.requestRestart", 0, || {
        let reason: String = if reason.is_null() {
            "unspecified".to_string()
        } else {
            env.get_string(&reason)
                .map(Into::into)
                .unwrap_or_else(|_| "unspecified".to_string())
        };

        let name: String = env
            .get_string(&device_name)
            .map(Into::into)
            .unwrap_or_else(|_| "Musique".to_string());

        let bitrate_enum = match bitrate {
            320 => Bitrate::Bitrate320,
            160 => Bitrate::Bitrate160,
            96 => Bitrate::Bitrate96,
            _ => Bitrate::Bitrate320,
        };

        crate::spirc::store_settings(
            name,
            gapless != 0,
            normalisation != 0,
            bitrate_enum,
            Duration::from_millis(crossfade.max(0) as u64),
        );
        crate::spirc::set_auto_transfer(auto_transfer != 0);

        let Some(rt) = crate::TOKIO_RUNTIME.get() else {
            return 0;
        };
        rt.handle().spawn(async move {
            let _ = crate::spirc::request_restart(&reason).await;
        });
        1
    })
}

/// Returns the native engine diagnostic snapshot as `key=value` lines.
#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_diagnostics")]
pub extern "system" fn diagnostics(env: JNIEnv, _this: JClass) -> jstring {
    guard("Spirc.diagnostics", std::ptr::null_mut(), || {
        let text = crate::spirc::diagnostics()
            .into_iter()
            .map(|(k, v)| format!("{k}={v}"))
            .collect::<Vec<_>>()
            .join("\n");

        env.new_string(text)
            .map(JString::into_raw)
            .unwrap_or(std::ptr::null_mut())
    })
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_shutdown")]
pub extern "system" fn shutdown(_env: JNIEnv, _this: JClass) {
    guard("Spirc.shutdown", (), || {
        crate::spirc::set_state(crate::spirc::SpircState::Stopped);
        crate::spirc::shutdown();
    });
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_unregisterBufferCallback")]
pub extern "system" fn unregister_buffer_callback(_env: JNIEnv, _this: JClass) {
    if let Some(m) = BUFFER_CB.get() {
        *m.lock().unwrap() = None;
    }
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_unregisterDeviceCallback")]
pub extern "system" fn unregister_device_callback(_env: JNIEnv, _this: JClass) {
    if let Some(m) = DEVICE_CB.get() {
        *m.lock().unwrap() = None;
    }
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_bufferCallback")]
pub extern "system" fn set_buffer_callback(
    mut env: JNIEnv,
    _this: JClass,
    callback: JObject,
) -> jboolean {
    let cb = match JavaCallback::register(
        &mut env,
        callback,
        &[("started", "()V"), ("stopped", "()V")],
    ) {
        Ok(c) => c,
        Err(e) => {
            error!("jni register failed for buffer callback: {e}");
            return 0;
        }
    };

    let m = BUFFER_CB.get_or_init(|| Mutex::new(None));
    *m.lock().unwrap() = Some(cb);
    1
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_deviceCallback")]
pub extern "system" fn set_device_callback(
    mut env: JNIEnv,
    _this: JClass,
    callback: JObject,
) -> jboolean {
    let cb = match JavaCallback::register(
        &mut env,
        callback,
        &[
            ("becameActive", "()V"),
            ("becameInactive", "()V"),
            ("volumeChanged", "(I)V"),
        ],
    ) {
        Ok(c) => c,
        Err(e) => {
            error!("jni register failed for device callback: {e}");
            return 0;
        }
    };

    let m = DEVICE_CB.get_or_init(|| Mutex::new(None));
    *m.lock().unwrap() = Some(cb);
    1
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_load(
    mut env: JNIEnv,
    _this: JClass,
    juri: JString,
    jplaying_track: JString,
) -> jboolean {
    guard("Spirc.load", 0, || {
        let uri = match resolve_uri_or_collection(&mut env, juri) {
            Ok(u) => u,
            Err(()) => return 0,
        };
        let playing_track = match jstring_to_option(&mut env, jplaying_track) {
            Ok(opt) => opt,
            Err(()) => return 0,
        };
        native::player::load_context(uri, playing_track, None, None, None, 0, false);
        1
    })
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_shuffleLoad")]
pub extern "system" fn shuffle_load(mut env: JNIEnv, _this: JClass, juri: JString) -> jboolean {
    guard("Spirc.shuffleLoad", 0, || {
        let uri = match resolve_uri_or_collection(&mut env, juri) {
            Ok(u) => u,
            Err(()) => return 0,
        };
        native::player::load_context(uri, None, Some(true), Some(true), Some(false), 0, false);
        1
    })
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_localLoad")]
pub extern "system" fn local_load(mut env: JNIEnv, _this: JClass, juri: JString) -> jboolean {
    guard("Spirc.localLoad", 0, || {
        let Ok(uri) = env.get_string(&juri).map(String::from) else {
            return 0;
        };
        native::player::load_context(uri, None, None, None, None, 0, false);
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_addToQueue(
    mut env: JNIEnv,
    _this: JClass,
    juri: JString,
) -> jboolean {
    guard("Spirc.addToQueue", 0, || {
        if juri.is_null() {
            return 0;
        }
        let uri: String = match env.get_string(&juri) {
            Ok(u) => u.into(),
            Err(e) => {
                warn!("jni get_string failed for add_to_queue uri: {e}");
                return 0;
            }
        };
        let outify_uri = OutifyUri::from_uri(&uri);
        let resolved = resolve_uri(&outify_uri, &UsernameCache::new()).unwrap_or(uri);
        native::player::add_to_queue(resolved, None);
        1
    })
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_setQueue")]
pub extern "system" fn set_queue(
    mut env: JNIEnv,
    _this: JClass,
    tracks: jobjectArray,
    playing_track: JString,
) -> jboolean {
    guard("Spirc.setQueue", 0, || {
        let tracks_array = unsafe { JObjectArray::from_raw(tracks) };
        let len = match env.get_array_length(&tracks_array) {
            Ok(l) => l,
            Err(_) => return 0,
        };
        let username = UsernameCache::new();
        let mut items = Vec::with_capacity(len as usize);
        for i in 0..len {
            let Ok(obj) = env.get_object_array_element(&tracks_array, i) else {
                continue;
            };
            let jstr = JString::from(obj);
            let Ok(raw) = env.get_string(&jstr).map(String::from) else {
                continue;
            };
            let outify_uri = OutifyUri::from_uri(&raw);
            let resolved = resolve_uri(&outify_uri, &username).unwrap_or(raw);
            items.push(QueueItem::new(resolved, "context"));
        }
        let playing = jstring_to_option(&mut env, playing_track)
            .ok()
            .flatten()
            .map(|raw| {
                let outify_uri = OutifyUri::from_uri(&raw);
                resolve_uri(&outify_uri, &username).unwrap_or(raw)
            });
        native::player::set_queue(items, playing);
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_setVolume(
    _env: JNIEnv,
    _this: JClass,
    jvolume: jint,
) -> jboolean {
    guard("Spirc.setVolume", 0, || {
        native::player::set_volume(jvolume.clamp(0, 65535) as u16);
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_activate(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    guard("Spirc.activate", 0, || {
        native::player::set_local_active(true);
        native::connect::poke();
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_automaticTransfer(
    _env: JNIEnv,
    _this: JClass,
    _force_smart: jboolean,
) -> jboolean {
    guard("Spirc.automaticTransfer", 0, || {
        native::player::set_local_active(true);
        native::connect::poke();
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_transfer(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    guard("Spirc.transfer", 0, || {
        let Some(rt) = crate::TOKIO_RUNTIME.get() else {
            return 0;
        };
        rt.spawn(async {
            if let Err(e) = native::connect::transfer_here().await {
                warn!("[native connect] transfer_here failed: {e}");
            }
        });
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_seekTo(
    _env: JNIEnv,
    _this: JClass,
    jposition: jlong,
) -> jboolean {
    guard("Spirc.seekTo", 0, || {
        native::player::seek_to(jposition.max(0).min(u32::MAX as i64) as u32);
        1
    })
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_shuffle")]
pub extern "system" fn shuffle_spirc(_env: JNIEnv, _this: JClass, enabled: jboolean) -> jboolean {
    guard("Spirc.shuffle", 0, || {
        native::player::set_shuffle(enabled != 0);
        1
    })
}

#[unsafe(export_name = "Java_app_musique_core_spirc_Spirc_repeat")]
pub extern "system" fn repeat_spirc(
    _env: JNIEnv,
    _this: JClass,
    repeat: jboolean,
    repeat_track: jboolean,
) -> jboolean {
    guard("Spirc.repeat", 0, || {
        native::player::set_repeat(repeat != 0, repeat_track != 0);
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_playerPlay(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    guard("Spirc.playerPlay", 0, || {
        native::player::play();
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_setPlaybackPaused(
    _env: JNIEnv,
    _this: JClass,
    paused: jboolean,
) {
    crate::spirc::set_playback_paused(paused != 0);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_playerPause(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    guard("Spirc.playerPause", 0, || {
        native::player::pause();
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_playerPlayPause(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    guard("Spirc.playerPlayPause", 0, || {
        native::player::play_pause();
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_playerNext(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    guard("Spirc.playerNext", 0, || {
        native::player::next();
        1
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_playerPrevious(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    guard("Spirc.playerPrevious", 0, || {
        native::player::prev();
        1
    })
}

#[derive(Serialize, Deserialize)]
struct TrackDto {
    uri: String,
    is_queue: bool,
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_previousTracks(
    env: JNIEnv,
    _this: JClass,
) -> jstring {
    guard("Spirc.previousTracks", std::ptr::null_mut(), || {
        let tracks: Vec<TrackDto> = native::player::prev_tracks_dto()
            .into_iter()
            .map(|(uri, is_queue)| TrackDto { uri, is_queue })
            .collect();
        let json = serde_json::to_string(&tracks).unwrap_or_else(|_| "[]".to_string());
        env.new_string(&json)
            .map(JString::into_raw)
            .unwrap_or(std::ptr::null_mut())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_nextTracks(
    env: JNIEnv,
    _this: JClass,
) -> jstring {
    guard("Spirc.nextTracks", std::ptr::null_mut(), || {
        let tracks: Vec<TrackDto> = native::player::next_tracks_dto()
            .into_iter()
            .map(|(uri, is_queue)| TrackDto { uri, is_queue })
            .collect();
        let json = serde_json::to_string(&tracks).unwrap_or_else(|_| "[]".to_string());
        env.new_string(&json)
            .map(JString::into_raw)
            .unwrap_or(std::ptr::null_mut())
    })
}

// ---------------------------------------------------------------------------
// New Native Engine JNI Entrypoints (Instant Cold-Start Resume, Network, Live Settings)
// ---------------------------------------------------------------------------

/// Pre-arms `uri` at `position_ms` into the 4-second playout ring while paused
/// (reading straight from `resume_cache` / offline downloads with zero network wait).
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_warmResume(
    mut env: JNIEnv,
    _this: JClass,
    juri: JString,
    position_ms: jlong,
) {
    guard("Spirc.warmResume", (), || {
        let Ok(uri) = env.get_string(&juri).map(String::from) else {
            return;
        };
        native::player::warm_resume(uri, position_ms.max(0).min(u32::MAX as i64) as u32);
    });
}

/// Restores the persisted queue immediately on startup with zero network calls.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_restoreQueue(
    mut env: JNIEnv,
    _this: JClass,
    context_uri: JString,
    current_uri: JString,
    prev_json: JString,
    next_json: JString,
    shuffle: jboolean,
    repeat_context: jboolean,
    repeat_track: jboolean,
) {
    guard("Spirc.restoreQueue", (), || {
        let ctx = jstring_to_option(&mut env, context_uri)
            .ok()
            .flatten()
            .unwrap_or_default();
        let cur = jstring_to_option(&mut env, current_uri)
            .ok()
            .flatten()
            .unwrap_or_default();
        let prev_str = jstring_to_option(&mut env, prev_json)
            .ok()
            .flatten()
            .unwrap_or_default();
        let next_str = jstring_to_option(&mut env, next_json)
            .ok()
            .flatten()
            .unwrap_or_default();
        let prev: Vec<(String, bool)> = serde_json::from_str::<Vec<TrackDto>>(&prev_str)
            .unwrap_or_default()
            .into_iter()
            .map(|t| (t.uri, t.is_queue))
            .collect();
        let next: Vec<(String, bool)> = serde_json::from_str::<Vec<TrackDto>>(&next_str)
            .unwrap_or_default()
            .into_iter()
            .map(|t| (t.uri, t.is_queue))
            .collect();
        native::player::restore_queue(
            ctx,
            cur,
            prev,
            next,
            shuffle != 0,
            repeat_context != 0,
            repeat_track != 0,
        );
    });
}

/// Plays an explicit ordered list of track/episode URIs directly without context resolution.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_loadInOrder(
    mut env: JNIEnv,
    _this: JClass,
    context_uri: JString,
    tracks: jobjectArray,
    start_uri: JString,
    shuffle: jboolean,
    position_ms: jlong,
    start_paused: jboolean,
) -> jboolean {
    guard("Spirc.loadInOrder", 0, || {
        let ctx = jstring_to_option(&mut env, context_uri)
            .ok()
            .flatten()
            .unwrap_or_default();
        let tracks_array = unsafe { JObjectArray::from_raw(tracks) };
        let len = env.get_array_length(&tracks_array).unwrap_or(0);
        let mut uris = Vec::with_capacity(len as usize);
        for i in 0..len {
            let Ok(obj) = env.get_object_array_element(&tracks_array, i) else {
                continue;
            };
            let jstr = JString::from(obj);
            if let Ok(raw) = env.get_string(&jstr).map(String::from) {
                uris.push(raw);
            }
        }
        let start = jstring_to_option(&mut env, start_uri).ok().flatten();
        native::player::load_in_order(
            ctx,
            uris,
            start,
            shuffle != 0,
            position_ms.max(0).min(u32::MAX as i64) as u32,
            start_paused != 0,
        );
        1
    })
}

/// Called on Android network switches (Wi-Fi <-> 5G) to immediately reset stale pools.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_onNetworkChanged(
    _env: JNIEnv,
    _this: JClass,
) {
    guard("Spirc.onNetworkChanged", (), || {
        native::on_network_changed();
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_setConnectEnabled(
    _env: JNIEnv,
    _this: JClass,
    enabled: jboolean,
) {
    guard("Spirc.setConnectEnabled", (), || {
        native::player::set_connect_enabled(enabled != 0);
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_updateSettings(
    mut env: JNIEnv,
    _this: JClass,
    gapless: jboolean,
    normalisation: jboolean,
    bitrate: jint,
    crossfade_ms: jint,
    device_name: JString,
    connect_enabled: jboolean,
) {
    guard("Spirc.updateSettings", (), || {
        let name = jstring_to_option(&mut env, device_name)
            .ok()
            .flatten()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| "Musique".to_string());
        let kbps = match bitrate {
            96 => 96,
            160 => 160,
            _ => 320,
        };
        let bitrate_enum = match kbps {
            96 => Bitrate::Bitrate96,
            160 => Bitrate::Bitrate160,
            _ => Bitrate::Bitrate320,
        };
        crate::spirc::store_settings(
            name.clone(),
            gapless != 0,
            normalisation != 0,
            bitrate_enum,
            Duration::from_millis(crossfade_ms.max(0) as u64),
        );
        native::player::update_settings(PlaybackSettings {
            bitrate: kbps,
            normalisation: normalisation != 0,
            gapless: gapless != 0,
            crossfade_ms: crossfade_ms.max(0) as u32,
            device_name: name,
            connect_enabled: connect_enabled != 0,
        });
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_heardPositionMs(
    _env: JNIEnv,
    _this: JClass,
) -> jlong {
    guard("Spirc.heardPositionMs", 0, || {
        native::player::heard_position_ms() as jlong
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_isAudioPrepared(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    guard("Spirc.isAudioPrepared", 0, || {
        native::player::is_audio_prepared() as jboolean
    })
}

// ---------------------------------------------------------------------------
// Helpers & SpotifyAppGuard JNI
// ---------------------------------------------------------------------------

fn resolve_uri_or_collection(env: &mut JNIEnv, juri: JString) -> Result<String, ()> {
    let outify_uri = if juri.is_null() {
        OutifyUri::Liked
    } else {
        match env.get_string(&juri) {
            Ok(js) => {
                let uri: String = js.into();
                OutifyUri::from_uri(&uri)
            }
            Err(e) => {
                warn!("jni get_string failed for resolve_uri: {e}");
                return Err(());
            }
        }
    };

    if let Ok(resolved) = resolve_uri(&outify_uri, &UsernameCache::new()) {
        return Ok(resolved);
    }
    // Fallback using native token's cached username when catalog session hasn't connected yet.
    match outify_uri {
        OutifyUri::Liked => {
            if let Some(u) = native::token::cached_username() {
                Ok(format!("spotify:user:{u}:collection"))
            } else {
                Ok("spotify:collection:tracks".to_string())
            }
        }
        OutifyUri::ArtistLiked { id } => {
            if let Some(u) = native::token::cached_username() {
                Ok(format!("spotify:user:{u}:collection:artist:{id}"))
            } else {
                Err(())
            }
        }
        OutifyUri::Spotify(s) => Ok(s.to_uri()),
    }
}

fn jstring_to_option(env: &mut JNIEnv, js: JString) -> Result<Option<String>, ()> {
    if js.is_null() {
        Ok(None)
    } else {
        match env.get_string(&js) {
            Ok(s) => Ok(Some(s.into())),
            Err(e) => {
                error!("jni get_string failed for jstring_to_option: {e}");
                Err(())
            }
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_setLocalPeer(
    mut env: JNIEnv,
    _this: JClass,
    device_id: jni::objects::JString,
) {
    let id: Option<String> = env
        .get_string(&device_id)
        .ok()
        .map(String::from)
        .filter(|id| !id.is_empty());
    if let Ok(mut peer) = librespot_connect::LOCAL_PEER.lock() {
        *peer = id;
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_localPeerActivityAt(
    _env: JNIEnv,
    _this: JClass,
) -> jni::sys::jlong {
    librespot_connect::LOCAL_PEER_ACTIVITY_MS.load(std::sync::atomic::Ordering::Relaxed)
        as jni::sys::jlong
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_spirc_Spirc_setLocalPhoneName(
    mut env: JNIEnv,
    _this: JClass,
    name: jni::objects::JString,
) {
    let marks: Vec<String> = env
        .get_string(&name)
        .map(String::from)
        .unwrap_or_default()
        .lines()
        .map(|m| m.trim().to_owned())
        .filter(|m| !m.is_empty())
        .collect();
    if let Ok(mut phone) = librespot_connect::LOCAL_PHONE_NAME.lock() {
        *phone = marks;
    }
}
