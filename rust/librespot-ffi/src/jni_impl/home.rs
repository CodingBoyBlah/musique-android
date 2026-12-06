//! JNI for home pages beyond the main feed (HomeNative.kt).
use jni::{
    JNIEnv,
    objects::{JObject, JString},
    sys::{jint, jstring},
};

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, librespot_core::Error> {
    env.get_string(value)
        .map(Into::into)
        .map_err(librespot_core::Error::invalid_argument)
}

/// A home shelf's "Show all" page as JSON, bound to the displayed playback login.
#[unsafe(export_name = "Java_app_musique_core_home_HomeNative_getHomeSection")]
pub extern "system" fn get_home_section(
    mut env: JNIEnv,
    _this: JObject,
    expected: JString,
    zone: JString,
    uri: JString,
    offset: jint,
) -> jstring {
    crate::jni_utils::guard("HomeNative.getHomeSection", std::ptr::null_mut(), || {
        let result = (|| -> Result<String, librespot_core::Error> {
            let expected = string(&mut env, &expected)?;
            let expected =
                serde_json::from_str(&expected).map_err(librespot_core::Error::invalid_argument)?;
            let zone = string(&mut env, &zone)?;
            let uri = string(&mut env, &uri)?;
            let offset = u32::try_from(offset)
                .map_err(|_| librespot_core::Error::invalid_argument("Negative section offset"))?;
            let session = crate::session::with_session(Clone::clone)?;
            let page = crate::network_rt().block_on(crate::home::fetch_section(
                &session, &expected, &zone, &uri, offset,
            ))?;
            serde_json::to_string(&page).map_err(librespot_core::Error::internal)
        })();
        match result {
            Ok(json) => env
                .new_string(json)
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Err(error) => {
                let _ = env.throw_new(
                    "java/lang/IllegalStateException",
                    format!("Cannot load home section: {error}"),
                );
                std::ptr::null_mut()
            }
        }
    })
}
