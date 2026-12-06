use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::jstring;

/// Canvas video URL for a track, or null when it has none or the lookup failed.
#[unsafe(export_name = "Java_app_musique_core_SpClient_getCanvas")]
pub extern "system" fn get_canvas(mut env: JNIEnv, _class: JClass, track_uri: JString) -> jstring {
    crate::jni_utils::guard("SpClient.getCanvas", std::ptr::null_mut(), || {
        let result = (|| -> Result<Option<String>, librespot_core::Error> {
            let uri: String = env
                .get_string(&track_uri)
                .map_err(librespot_core::Error::invalid_argument)?
                .into();
            let session = crate::session::with_session(Clone::clone)?;
            crate::network_rt().block_on(crate::canvas::fetch(&session, &uri))
        })();
        match result {
            Ok(Some(url)) => env.new_string(url).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut()),
            Ok(None) => std::ptr::null_mut(),
            Err(error) => {
                debug!("canvas lookup failed: {error}");
                std::ptr::null_mut()
            }
        }
    })
}
