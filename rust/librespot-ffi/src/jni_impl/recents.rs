//! JNI for Recents page (RecentsNative.kt).
use jni::{
    JNIEnv,
    objects::{JObject, JString},
    sys::{jint, jstring},
};
use librespot_core::Error;

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, Error> {
    env.get_string(value)
        .map(Into::into)
        .map_err(Error::invalid_argument)
}

fn optional(env: &mut JNIEnv, value: &JString) -> Result<Option<String>, Error> {
    if value.is_null() {
        return Ok(None);
    }
    Ok(Some(string(env, value)?).filter(|s| !s.is_empty()))
}

#[unsafe(export_name = "Java_app_musique_core_recents_RecentsNative_getRecents")]
pub extern "system" fn get_recents(
    mut env: JNIEnv,
    _this: JObject,
    expected: JString,
    offset: jint,
    limit: jint,
) -> jstring {
    crate::jni_utils::guard("RecentsNative.getRecents", std::ptr::null_mut(), || {
        let result = (|| -> Result<String, Error> {
            let expected = optional(&mut env, &expected)?
                .map(|raw| serde_json::from_str(&raw).map_err(Error::invalid_argument))
                .transpose()?;
            let offset = u32::try_from(offset)
                .map_err(|_| Error::invalid_argument("Negative recents offset"))?;
            let limit = u32::try_from(limit)
                .map_err(|_| Error::invalid_argument("Negative recents limit"))?;
            let session = crate::session::with_session(Clone::clone)?;
            let page = crate::network_rt().block_on(crate::recents::fetch(
                &session, expected, offset, limit,
            ))?;
            serde_json::to_string(&page).map_err(Error::internal)
        })();
        match result {
            Ok(json) => env
                .new_string(json)
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Err(error) => {
                let _ = env.throw_new(
                    "java/lang/IllegalStateException",
                    format!("Cannot load Recents: {error}"),
                );
                std::ptr::null_mut()
            }
        }
    })
}
