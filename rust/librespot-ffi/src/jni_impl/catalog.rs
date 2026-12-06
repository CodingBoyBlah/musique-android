//! JNI for artist / album / track catalogue pages (CatalogNative.kt).
use jni::{
    JNIEnv,
    objects::{JObject, JString},
    sys::jstring,
};

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, librespot_core::Error> {
    env.get_string(value)
        .map(Into::into)
        .map_err(librespot_core::Error::invalid_argument)
}

fn finish(env: &mut JNIEnv, what: &str, result: Result<String, librespot_core::Error>) -> jstring {
    match result {
        Ok(json) => env
            .new_string(json)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        Err(error) => {
            let _ = env.throw_new(
                "java/lang/IllegalStateException",
                format!("Cannot load {what}: {error}"),
            );
            std::ptr::null_mut()
        }
    }
}

/// One allowlisted Pathfinder read (see catalog.rs) as its `data` JSON.
#[unsafe(export_name = "Java_app_musique_core_catalog_CatalogNative_query")]
pub extern "system" fn query(
    mut env: JNIEnv,
    _this: JObject,
    operation: JString,
    variables: JString,
) -> jstring {
    crate::jni_utils::guard("CatalogNative.query", std::ptr::null_mut(), || {
        let result = (|| -> Result<String, librespot_core::Error> {
            let operation = string(&mut env, &operation)?;
            let variables = string(&mut env, &variables)?;
            let session = crate::session::with_session(Clone::clone)?;
            crate::network_rt().block_on(crate::catalog::query(&session, &operation, &variables))
        })();
        finish(&mut env, "catalogue page", result)
    })
}

/// A track's credits (performers, writers, producers, sources) as JSON.
#[unsafe(export_name = "Java_app_musique_core_catalog_CatalogNative_credits")]
pub extern "system" fn credits(mut env: JNIEnv, _this: JObject, track_uri: JString) -> jstring {
    crate::jni_utils::guard("CatalogNative.credits", std::ptr::null_mut(), || {
        let result = (|| -> Result<String, librespot_core::Error> {
            let uri = string(&mut env, &track_uri)?;
            let session = crate::session::with_session(Clone::clone)?;
            crate::network_rt().block_on(crate::catalog::credits(&session, &uri))
        })();
        finish(&mut env, "credits", result)
    })
}
