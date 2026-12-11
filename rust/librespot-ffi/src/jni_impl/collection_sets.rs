//! JNI for collection-v2 feature sets (`playcontextbans` for hidden tracks,
//! `ignoreinrecs` for playlist taste-profile exclusions).
use jni::{
    JNIEnv,
    objects::{JObject, JString},
    sys::{jboolean, jstring},
};
use librespot_core::Error;

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, Error> {
    env.get_string(value)
        .map(Into::into)
        .map_err(Error::invalid_argument)
}

fn session() -> Result<librespot_core::Session, Error> {
    crate::session::with_session(Clone::clone)
}

fn block<T>(future: impl std::future::Future<Output = Result<T, Error>>) -> Result<T, Error> {
    crate::network_rt().block_on(future)
}

fn throw(env: &mut JNIEnv, action: &str, error: Error) {
    let _ = env.throw_new(
        "java/lang/IllegalStateException",
        format!("Cannot {action}: {error}"),
    );
}

#[unsafe(export_name = "Java_app_musique_core_collection_CollectionSetsNative_getContextBans")]
pub extern "system" fn get_context_bans(mut env: JNIEnv, _this: JObject) -> jstring {
    crate::jni_utils::guard("CollectionSetsNative.getContextBans", std::ptr::null_mut(), || {
        let result = (|| -> Result<String, Error> {
            let session = session()?;
            let items = block(crate::collection_api::context_bans(&session))?;
            serde_json::to_string(&items).map_err(Error::internal)
        })();
        match result {
            Ok(json) => env
                .new_string(json)
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Err(error) => {
                throw(&mut env, "load hidden songs", error);
                std::ptr::null_mut()
            }
        }
    })
}

#[unsafe(export_name = "Java_app_musique_core_collection_CollectionSetsNative_setContextBan")]
pub extern "system" fn set_context_ban(
    mut env: JNIEnv,
    _this: JObject,
    track_uri: JString,
    context_uri: JString,
    banned: jboolean,
) {
    crate::jni_utils::guard("CollectionSetsNative.setContextBan", (), || {
        let result = (|| -> Result<(), Error> {
            let track_uri = string(&mut env, &track_uri)?;
            let context_uri = string(&mut env, &context_uri)?;
            let session = session()?;
            block(crate::collection_api::set_context_ban(
                &session,
                &track_uri,
                &context_uri,
                banned != 0,
            ))
        })();
        if let Err(error) = result {
            throw(&mut env, "update hidden song", error);
        }
    });
}

#[unsafe(export_name = "Java_app_musique_core_collection_CollectionSetsNative_getIgnoredInRecs")]
pub extern "system" fn get_ignored_in_recs(mut env: JNIEnv, _this: JObject) -> jstring {
    crate::jni_utils::guard("CollectionSetsNative.getIgnoredInRecs", std::ptr::null_mut(), || {
        let result = (|| -> Result<String, Error> {
            let session = session()?;
            let items = block(crate::collection_api::ignored_in_recs(&session))?;
            serde_json::to_string(&items).map_err(Error::internal)
        })();
        match result {
            Ok(json) => env
                .new_string(json)
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Err(error) => {
                throw(&mut env, "load taste profile exclusions", error);
                std::ptr::null_mut()
            }
        }
    })
}

#[unsafe(export_name = "Java_app_musique_core_collection_CollectionSetsNative_setIgnoredInRecs")]
pub extern "system" fn set_ignored_in_recs(
    mut env: JNIEnv,
    _this: JObject,
    playlist_uri: JString,
    ignored: jboolean,
) {
    crate::jni_utils::guard("CollectionSetsNative.setIgnoredInRecs", (), || {
        let result = (|| -> Result<(), Error> {
            let playlist_uri = string(&mut env, &playlist_uri)?;
            let session = session()?;
            block(crate::collection_api::set_ignored_in_recs(
                &session,
                &playlist_uri,
                ignored != 0,
            ))
        })();
        if let Err(error) = result {
            throw(&mut env, "update taste profile setting", error);
        }
    });
}
