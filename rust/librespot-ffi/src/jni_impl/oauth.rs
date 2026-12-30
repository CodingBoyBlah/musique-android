use std::path::PathBuf;

use jni::{
    JNIEnv,
    objects::{JClass, JObject, JString},
    sys::{jboolean, jstring},
};
use librespot_core::{authentication::Credentials, cache::Cache};

// Checks for cached credentials. Does NOT use Session
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_AuthManager_hasCachedCredentials(
    _env: JNIEnv,
    _this: JClass,
) -> jboolean {
    let dir = match crate::FILES_DIR.get() {
        Some(d) => d,
        None => {
            warn!("FILES_DIR not set for cached credentials check");
            return 0;
        }
    };

    (dir.join("native_oauth.json").is_file() || dir.join("credentials.json").is_file()) as jboolean
}

// Returns a fresh Spotify OAuth PKCE authorization URL (never depends on Session)
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_AuthManager_getAuthorizationURL(
    env: JNIEnv,
    _this: JObject,
) -> jstring {
    let rt = crate::network_rt();

    let auth_url = match rt.block_on(crate::oauth::create_authorization_url()) {
        Ok(u) => u,
        Err(e) => {
            error!("oauth authorization url creation failed: {e}");
            return env
                .new_string("")
                .map(JString::into_raw)
                .unwrap_or(std::ptr::null_mut());
        }
    };

    match env.new_string(auth_url.to_string()) {
        Ok(java_str) => java_str.into_raw(),
        Err(e) => {
            warn!("jni new_string failed for auth url: {e:?}");
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_musique_core_AuthManager_handleOAuthCode(
    mut env: JNIEnv,
    _this: JObject,
    code: JString,
    _state: JString,
) -> jstring {
    let code: String = match env.get_string(&code) {
        Ok(js) => js.into(),
        Err(e) => {
            error!("jni get_string failed for oauth code: {e}");
            return make_error_json(&env, "authentication", "Failed to read OAuth code");
        }
    };

    let rt = crate::network_rt();

    let token = match rt.block_on(crate::oauth::exchange_code(code)) {
        Ok(tok) => tok,
        Err(e) => {
            error!("get_access_token failed: {e}");
            let err_type = classify_oauth_error(&e);
            return make_error_json(&env, err_type, &e.to_string());
        }
    };

    // Persist the full OAuth PKCE grant (access_token + refresh_token) for the
    // dedicated native Spotify engine's automatic token renewal.
    let expires_in_secs = token
        .expires_at
        .saturating_duration_since(std::time::Instant::now())
        .as_secs()
        .max(60);
    crate::native::token::save_oauth_grant(
        &token.access_token,
        &token.refresh_token,
        expires_in_secs,
    );

    // Also persist credentials.json directly into FILES_DIR so catalog Session
    // authentication does not depend on any pre-existing Session instance.
    if let Some(files_dir) = crate::FILES_DIR.get() {
        match Cache::new(Some(files_dir), None, None, None) {
            Ok(cache) => {
                let cred = Credentials::with_access_token(&token.access_token);
                cache.save_credentials(&cred);
            }
            Err(e) => {
                warn!("direct credential cache open failed: {e}");
            }
        }
    } else {
        warn!("FILES_DIR unset while persisting OAuth credentials");
    }

    crate::session::clear_cached_username();
    crate::spirc::on_oauth_login_succeeded();

    make_success_json(&env)
}

fn make_error_json(env: &JNIEnv, error_type: &str, message: &str) -> jstring {
    let json = serde_json::json!({
        "error": {
            "type": error_type,
            "message": message,
        }
    })
    .to_string();
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn make_success_json(env: &JNIEnv) -> jstring {
    match env.new_string(r#"{"success":true}"#) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn classify_oauth_error(err: &librespot_core::Error) -> &'static str {
    let msg = err.to_string().to_lowercase();
    if msg.contains("unavailable") || msg.contains("service") {
        "service_unavailable"
    } else if msg.contains("auth")
        || msg.contains("token")
        || msg.contains("credential")
        || msg.contains("unauthorized")
    {
        "authentication_error"
    } else if msg.contains("rate") {
        "rate_limit"
    } else {
        "unknown"
    }
}

#[unsafe(export_name = "Java_app_musique_core_AuthManager_logout")]
pub extern "system" fn logout(_env: JNIEnv, _class: JClass) -> jboolean {
    crate::native::clear_on_logout();
    crate::session::clear_on_logout();

    let Some(dir) = crate::FILES_DIR.get() else {
        return 1;
    };
    let cred_path: PathBuf = dir.join("credentials.json");
    if cred_path.exists() {
        match std::fs::remove_file(&cred_path) {
            Ok(_) => {
                info!("oauth credentials removed");
                1
            }
            Err(e) => {
                error!("oauth credential file removal failed: {e}");
                0
            }
        }
    } else {
        info!("native oauth credentials removed");
        1
    }
}
