//! JNI for the Search tab (SearchNative.kt): rich search, per-filter paging and browse pages.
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

fn expected(
    env: &mut JNIEnv,
    value: &JString,
) -> Result<crate::collection_session::CollectionSession, Error> {
    let raw = string(env, value)?;
    serde_json::from_str(&raw).map_err(Error::invalid_argument)
}

fn offset(value: jint) -> Result<u32, Error> {
    u32::try_from(value).map_err(|_| Error::invalid_argument("Negative offset"))
}

/// Runs `call` and returns its JSON, or throws IllegalStateException with `what` and the error.
fn respond(
    env: &mut JNIEnv,
    what: &str,
    call: impl FnOnce(&mut JNIEnv) -> Result<String, Error>,
) -> jstring {
    match call(env) {
        Ok(json) => env
            .new_string(json)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        Err(error) => {
            let _ = env.throw_new("java/lang/IllegalStateException", format!("{what}: {error}"));
            std::ptr::null_mut()
        }
    }
}

fn json<T: serde::Serialize>(value: &T) -> Result<String, Error> {
    serde_json::to_string(value).map_err(Error::internal)
}

#[unsafe(export_name = "Java_app_musique_core_search_SearchNative_searchAll")]
pub extern "system" fn search_all(
    mut env: JNIEnv,
    _this: JObject,
    session: JString,
    query: JString,
) -> jstring {
    crate::jni_utils::guard("SearchNative.searchAll", std::ptr::null_mut(), || {
        respond(&mut env, "Cannot search", |env| {
            let expected = expected(env, &session)?;
            let query = string(env, &query)?;
            let session = crate::session::with_session(Clone::clone)?;
            let results = crate::network_rt().block_on(crate::spotify::search::search_all(
                &session, &expected, &query,
            ))?;
            json(&results)
        })
    })
}

#[unsafe(export_name = "Java_app_musique_core_search_SearchNative_searchCategory")]
pub extern "system" fn search_category(
    mut env: JNIEnv,
    _this: JObject,
    session: JString,
    query: JString,
    category: JString,
    from: jint,
    limit: jint,
) -> jstring {
    crate::jni_utils::guard("SearchNative.searchCategory", std::ptr::null_mut(), || {
        respond(&mut env, "Cannot search", |env| {
            let expected = expected(env, &session)?;
            let query = string(env, &query)?;
            let category = string(env, &category)?;
            let from = offset(from)?;
            let limit = offset(limit)?;
            let session = crate::session::with_session(Clone::clone)?;
            let page = crate::network_rt().block_on(crate::spotify::search::search_category(
                &session, &expected, &query, &category, from, limit,
            ))?;
            json(&page)
        })
    })
}

#[unsafe(export_name = "Java_app_musique_core_search_SearchNative_browseAll")]
pub extern "system" fn browse_all(mut env: JNIEnv, _this: JObject, session: JString) -> jstring {
    crate::jni_utils::guard("SearchNative.browseAll", std::ptr::null_mut(), || {
        respond(&mut env, "Cannot load browse", |env| {
            let expected = expected(env, &session)?;
            let session = crate::session::with_session(Clone::clone)?;
            let page = crate::network_rt().block_on(crate::browse::browse_all(&session, &expected))?;
            json(&page)
        })
    })
}

#[unsafe(export_name = "Java_app_musique_core_search_SearchNative_browsePage")]
pub extern "system" fn browse_page(
    mut env: JNIEnv,
    _this: JObject,
    session: JString,
    uri: JString,
    from: jint,
) -> jstring {
    crate::jni_utils::guard("SearchNative.browsePage", std::ptr::null_mut(), || {
        respond(&mut env, "Cannot load category", |env| {
            let expected = expected(env, &session)?;
            let uri = string(env, &uri)?;
            let from = offset(from)?;
            let session = crate::session::with_session(Clone::clone)?;
            let page = crate::network_rt().block_on(crate::browse::browse_page(
                &session, &expected, &uri, from,
            ))?;
            json(&page)
        })
    })
}

#[unsafe(export_name = "Java_app_musique_core_search_SearchNative_browseSection")]
pub extern "system" fn browse_section(
    mut env: JNIEnv,
    _this: JObject,
    session: JString,
    uri: JString,
    from: jint,
) -> jstring {
    crate::jni_utils::guard("SearchNative.browseSection", std::ptr::null_mut(), || {
        respond(&mut env, "Cannot load shelf", |env| {
            let expected = expected(env, &session)?;
            let uri = string(env, &uri)?;
            let from = offset(from)?;
            let session = crate::session::with_session(Clone::clone)?;
            let page = crate::network_rt().block_on(crate::browse::browse_section(
                &session, &expected, &uri, from,
            ))?;
            json(&page)
        })
    })
}
