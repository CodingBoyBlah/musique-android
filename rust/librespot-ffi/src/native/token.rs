//! Persistent OAuth PKCE & login5 bearer token management for the native engine.
//!
//! Three seamless paths to a first-party Spotify bearer token (`CLIENT_ID =
//! 65b708073fc0480ea92a077233ca87bd`), tried in priority order:
//!
//! 1. **Native OAuth PKCE grant** (`filesDir/native_oauth.json`): saved directly
//!    when signing in through the single browser OAuth flow, with automatic
//!    `refresh_token` renewal 90 seconds before expiry (singleflight mutex).
//! 2. **Login5 carryover** (`filesDir/credentials.json`, `auth_type = 1`):
//!    automatically trades an existing user's stored reusable Spotify credential
//!    for a first-party bearer via `login5`, so OTA upgrades never require a new
//!    login.
//! 3. **Emergency session fallback**: if a live catalog `Session` is present
//!    while credentials are still migrating (e.g. `auth_type = 3` right after
//!    initial login), borrows a token from it.

use std::path::{Path, PathBuf};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use ring::rand::{SecureRandom, SystemRandom};
use serde::{Deserialize, Serialize};
use tokio::sync::Mutex;

use super::spclient::NativeError;

/// Official Spotify Desktop/Keymaster first-party client id.
pub const PLAYBACK_CLIENT_ID: &str = "65b708073fc0480ea92a077233ca87bd";
const TOKEN_ENDPOINT: &str = "https://accounts.spotify.com/api/token";
const REFRESH_MARGIN: Duration = Duration::from_secs(90);
const OAUTH_TIMEOUT: Duration = Duration::from_secs(15);

/// A usable first-party bearer and its device identity.
#[derive(Clone, Debug)]
pub struct Bearer {
    pub token: String,
    /// The account's canonical username, when known (empty => trust the token).
    pub username: String,
    pub device_id: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
struct StoredOAuth {
    access_token: String,
    refresh_token: String,
    expires_at_ms: u64,
    #[serde(default)]
    username: String,
    #[serde(default = "default_client_id")]
    client_id: String,
}

fn default_client_id() -> String {
    PLAYBACK_CLIENT_ID.to_string()
}

struct CachedBearer {
    token: String,
    username: String,
    expires_at: Instant,
}

/// Singleflight mutex so concurrent track loads + Connect never double-refresh.
static CACHED: Mutex<Option<CachedBearer>> = Mutex::const_new(None);
static DEVICE_ID_CACHE: std::sync::Mutex<Option<String>> = std::sync::Mutex::new(None);

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn oauth_file(files_dir: &Path) -> PathBuf {
    files_dir.join("native_oauth.json")
}

fn credentials_file(files_dir: &Path) -> PathBuf {
    files_dir.join("credentials.json")
}

fn device_id_file(files_dir: &Path) -> PathBuf {
    files_dir.join("connect_device_id")
}

/// Drop cached tokens (sign-out, account switch).
pub async fn reset() {
    *CACHED.lock().await = None;
}

/// Delete persisted native OAuth tokens on sign-out.
pub fn clear_persisted() {
    if let Some(dir) = crate::FILES_DIR.get() {
        let _ = std::fs::remove_file(oauth_file(dir));
    }
}

/// Persist the OAuth PKCE access + refresh tokens obtained during sign-in.
pub fn save_oauth_grant(access_token: &str, refresh_token: &str, expires_in_secs: u64) {
    let Some(dir) = crate::FILES_DIR.get() else {
        warn!("[native token] FILES_DIR unset; cannot save native OAuth grant");
        return;
    };
    let expires_at_ms = now_unix_ms().saturating_add(expires_in_secs.saturating_mul(1000));
    let grant = StoredOAuth {
        access_token: access_token.to_string(),
        refresh_token: refresh_token.to_string(),
        expires_at_ms,
        username: String::new(),
        client_id: PLAYBACK_CLIENT_ID.to_string(),
    };
    write_oauth_file(&oauth_file(dir), &grant);
    // Update in-memory cache immediately on a background task if runtime is up.
    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        let tok = access_token.to_string();
        let ttl = Duration::from_secs(expires_in_secs).saturating_sub(REFRESH_MARGIN);
        rt.spawn(async move {
            let mut guard = CACHED.lock().await;
            *guard = Some(CachedBearer {
                token: tok,
                username: String::new(),
                expires_at: Instant::now() + ttl,
            });
        });
    }
}

fn write_oauth_file(path: &Path, grant: &StoredOAuth) {
    let Ok(bytes) = serde_json::to_vec(grant) else {
        return;
    };
    let tmp = path.with_extension("json.tmp");
    if std::fs::write(&tmp, &bytes).is_ok() {
        if let Err(e) = std::fs::rename(&tmp, path) {
            warn!("[native token] rename failed: {e}");
            let _ = std::fs::write(path, &bytes);
        }
    }
}

fn read_oauth_file(path: &Path) -> Option<StoredOAuth> {
    let bytes = std::fs::read(path).ok()?;
    let grant: StoredOAuth = serde_json::from_slice(&bytes).ok()?;
    if grant.refresh_token.is_empty() && grant.access_token.is_empty() {
        return None;
    }
    Some(grant)
}

/// Persisted 40-hex-char device ID shared across runs so Connect never spawns
/// duplicate ghost devices.
pub fn device_id() -> String {
    let mut cache = DEVICE_ID_CACHE.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(id) = cache.as_ref() {
        return id.clone();
    }
    if let Some(dir) = crate::FILES_DIR.get() {
        let path = device_id_file(dir);
        if let Ok(saved) = std::fs::read_to_string(&path) {
            let saved = saved.trim();
            if !saved.is_empty() && saved.len() <= 64 {
                let id = saved.to_string();
                *cache = Some(id.clone());
                return id;
            }
        }
        let generated = random_hex(40);
        let _ = std::fs::write(&path, &generated);
        *cache = Some(generated.clone());
        return generated;
    }
    let generated = random_hex(40);
    *cache = Some(generated.clone());
    generated
}

pub fn random_hex(chars: usize) -> String {
    let byte_len = (chars + 1) / 2;
    let mut bytes = vec![0u8; byte_len];
    let _ = SystemRandom::new().fill(&mut bytes);
    let mut out = String::with_capacity(byte_len * 2);
    for b in bytes {
        use std::fmt::Write;
        let _ = write!(out, "{b:02x}");
    }
    out.truncate(chars);
    out
}

/// Check whether `filesDir` has either a native OAuth grant or saved librespot
/// credentials.
pub fn has_credentials() -> bool {
    let Some(dir) = crate::FILES_DIR.get() else {
        return false;
    };
    oauth_file(dir).is_file() || credentials_file(dir).is_file()
}

/// Read librespot's saved credential: `{username, auth_type, auth_data}`.
fn saved_reusable_credential(file: &Path) -> Option<(String, Vec<u8>)> {
    let body = std::fs::read(file).ok()?;
    let v: serde_json::Value = serde_json::from_slice(&body).ok()?;
    // AUTHENTICATION_STORED_SPOTIFY_CREDENTIALS == 1
    if v["auth_type"].as_i64() != Some(1) {
        return None;
    }
    let username = v["username"]
        .as_str()
        .filter(|u| !u.is_empty())?
        .to_string();
    let data = base64::engine::general_purpose::STANDARD
        .decode(v["auth_data"].as_str()?)
        .ok()?;
    Some((username, data))
}

/// Read a saved `SPOTIFY_TOKEN` credential (`auth_type == 3`) if present before
/// reusable credentials are generated.
fn saved_access_token_credential(file: &Path) -> Option<(String, String)> {
    let body = std::fs::read(file).ok()?;
    let v: serde_json::Value = serde_json::from_slice(&body).ok()?;
    if v["auth_type"].as_i64() != Some(3) {
        return None;
    }
    let username = v["username"].as_str().unwrap_or_default().to_string();
    let raw = base64::engine::general_purpose::STANDARD
        .decode(v["auth_data"].as_str()?)
        .ok()?;
    let token = String::from_utf8(raw).ok()?;
    (!token.is_empty()).then_some((username, token))
}

/// Returns a valid first-party bearer token, automatically renewing if expired.
pub async fn bearer() -> Result<Bearer, NativeError> {
    bearer_inner(false).await
}

/// Forces a fresh token renewal (e.g. after receiving HTTP 401 from spclient or
/// AP `KeyError::Credentials`).
pub async fn refresh_bearer() -> Result<Bearer, NativeError> {
    bearer_inner(true).await
}

async fn bearer_inner(force_refresh: bool) -> Result<Bearer, NativeError> {
    let dev_id = device_id();
    let mut cached = CACHED.lock().await;

    if !force_refresh {
        if let Some(c) = cached.as_ref() {
            if c.expires_at > Instant::now() {
                return Ok(Bearer {
                    token: c.token.clone(),
                    username: c.username.clone(),
                    device_id: dev_id,
                });
            }
        }
    }

    let files_dir = crate::FILES_DIR
        .get()
        .cloned()
        .ok_or_else(|| NativeError::Auth("storage directory not initialized".into()))?;

    // 1. Native OAuth PKCE grant (fastest, zero librespot dependency)
    let oauth_path = oauth_file(&files_dir);
    if let Some(grant) = tokio::task::spawn_blocking({
        let p = oauth_path.clone();
        move || read_oauth_file(&p)
    })
    .await
    .ok()
    .flatten()
    {
        let margin_ms = REFRESH_MARGIN.as_millis() as u64;
        if !force_refresh
            && !grant.access_token.is_empty()
            && grant.expires_at_ms > now_unix_ms().saturating_add(margin_ms)
        {
            let remaining = Duration::from_millis(
                grant
                    .expires_at_ms
                    .saturating_sub(now_unix_ms())
                    .saturating_sub(margin_ms),
            );
            let username = resolve_known_username(&grant.username);
            *cached = Some(CachedBearer {
                token: grant.access_token.clone(),
                username: username.clone(),
                expires_at: Instant::now() + remaining,
            });
            return Ok(Bearer {
                token: grant.access_token,
                username,
                device_id: dev_id,
            });
        }

        if !grant.refresh_token.is_empty() {
            match refresh_oauth(&grant.client_id, &grant.refresh_token).await {
                Ok(refreshed) => {
                    let updated = StoredOAuth {
                        access_token: refreshed.access_token.clone(),
                        refresh_token: refreshed
                            .refresh_token
                            .filter(|s| !s.is_empty())
                            .unwrap_or_else(|| grant.refresh_token.clone()),
                        expires_at_ms: now_unix_ms()
                            .saturating_add(refreshed.expires_in.saturating_mul(1000)),
                        username: resolve_known_username(&grant.username),
                        client_id: grant.client_id.clone(),
                    };
                    let save_path = oauth_path.clone();
                    let to_save = updated.clone();
                    let _ = tokio::task::spawn_blocking(move || {
                        write_oauth_file(&save_path, &to_save);
                    })
                    .await;
                    let ttl = Duration::from_secs(refreshed.expires_in)
                        .saturating_sub(REFRESH_MARGIN);
                    *cached = Some(CachedBearer {
                        token: updated.access_token.clone(),
                        username: updated.username.clone(),
                        expires_at: Instant::now() + ttl,
                    });
                    info!("[native token] renewed OAuth access token");
                    return Ok(Bearer {
                        token: updated.access_token,
                        username: updated.username,
                        device_id: dev_id,
                    });
                }
                Err(e) => {
                    warn!("[native token] OAuth refresh failed ({e}), trying login5 fallback");
                }
            }
        }
    }

    // 2. Carry over existing librespot reusable credential via login5
    let cred_path = credentials_file(&files_dir);
    let saved_cred = tokio::task::spawn_blocking({
        let p = cred_path.clone();
        move || saved_reusable_credential(&p)
    })
    .await
    .ok()
    .flatten();

    if let Some((username, credential)) = saved_cred {
        let mut last_err = None;
        for attempt in 0..2 {
            match super::login5::login(PLAYBACK_CLIENT_ID, &dev_id, &username, &credential).await {
                Ok(granted) => {
                    let ttl = granted.lifetime.saturating_sub(REFRESH_MARGIN);
                    *cached = Some(CachedBearer {
                        token: granted.access_token.clone(),
                        username: granted.username.clone(),
                        expires_at: Instant::now() + ttl,
                    });
                    info!("[native token] acquired bearer via login5 for {}", granted.username);
                    return Ok(Bearer {
                        token: granted.access_token,
                        username: granted.username,
                        device_id: dev_id,
                    });
                }
                Err(e) if e.is_transient() && attempt == 0 => {
                    last_err = Some(e);
                    tokio::time::sleep(Duration::from_millis(400)).await;
                }
                Err(e) => {
                    last_err = Some(e);
                    break;
                }
            }
        }
        warn!(
            "[native token] login5 failed: {}",
            last_err
                .as_ref()
                .map(|e| e.to_string())
                .unwrap_or_default()
        );
    }

    // 3. Access-token-only credentials.json (immediately after legacy sign-in)
    if !force_refresh {
        if let Some((username, token)) = tokio::task::spawn_blocking(move || {
            saved_access_token_credential(&cred_path)
        })
        .await
        .ok()
        .flatten()
        {
            *cached = Some(CachedBearer {
                token: token.clone(),
                username: username.clone(),
                expires_at: Instant::now() + Duration::from_secs(300),
            });
            return Ok(Bearer {
                token,
                username,
                device_id: dev_id,
            });
        }
    }

    // 4. Emergency fallback to live librespot catalog Session login5 token
    if let Ok(session) = crate::session::with_session(|s| s.clone()) {
        if let Ok(tok) = session.login5().auth_token().await {
            let username = session.username();
            let username = if username == "UNKNOWN" {
                String::new()
            } else {
                username
            };
            *cached = Some(CachedBearer {
                token: tok.access_token.clone(),
                username: username.clone(),
                expires_at: Instant::now() + Duration::from_secs(1800),
            });
            return Ok(Bearer {
                token: tok.access_token,
                username,
                device_id: dev_id,
            });
        }
    }

    Err(NativeError::Auth(
        "No valid Spotify credentials available; sign in again".into(),
    ))
}

fn resolve_known_username(existing: &str) -> String {
    if !existing.is_empty() {
        return existing.to_string();
    }
    crate::session::get_username().unwrap_or_default()
}

/// Update cached username once discovered (e.g. from AP WELCOME packet or catalog Session).
pub async fn note_username(username: &str) {
    if username.is_empty() || username == "UNKNOWN" {
        return;
    }
    let mut cached = CACHED.lock().await;
    if let Some(c) = cached.as_mut() {
        if c.username.is_empty() {
            c.username = username.to_string();
        }
    }
    drop(cached);
    if let Some(dir) = crate::FILES_DIR.get().cloned() {
        let uname = username.to_string();
        let _ = tokio::task::spawn_blocking(move || {
            let path = oauth_file(&dir);
            if let Some(mut grant) = read_oauth_file(&path) {
                if grant.username.is_empty() {
                    grant.username = uname;
                    write_oauth_file(&path, &grant);
                }
            }
        })
        .await;
    }
}

/// Returns the best-known canonical username without performing network I/O.
pub fn cached_username() -> Option<String> {
    if let Ok(u) = crate::session::get_username() {
        if !u.is_empty() {
            return Some(u);
        }
    }
    if let Some(dir) = crate::FILES_DIR.get() {
        if let Some((u, _)) = saved_reusable_credential(&credentials_file(dir)) {
            return Some(u);
        }
        if let Some(g) = read_oauth_file(&oauth_file(dir)) {
            if !g.username.is_empty() {
                return Some(g.username);
            }
        }
    }
    None
}

#[derive(Deserialize)]
struct TokenReply {
    access_token: String,
    #[serde(default)]
    refresh_token: Option<String>,
    #[serde(default = "default_expires")]
    expires_in: u64,
}

fn default_expires() -> u64 {
    3600
}

async fn refresh_oauth(client_id: &str, refresh_token: &str) -> Result<TokenReply, NativeError> {
    let client = super::http::client();
    let params = [
        ("grant_type", "refresh_token"),
        ("refresh_token", refresh_token),
        ("client_id", client_id),
    ];
    let mut last_err = NativeError::Network("oauth refresh failed".into());
    for attempt in 0..2 {
        match client
            .post(TOKEN_ENDPOINT)
            .timeout(OAUTH_TIMEOUT)
            .form(&params)
            .send()
            .await
        {
            Ok(resp) if resp.status().is_success() => {
                return resp
                    .json::<TokenReply>()
                    .await
                    .map_err(|e| NativeError::Auth(format!("oauth json: {e}")));
            }
            Ok(resp) if resp.status().as_u16() == 429 || resp.status().is_server_error() => {
                last_err = NativeError::Network(format!("oauth refresh HTTP {}", resp.status()));
            }
            Ok(resp) => {
                let status = resp.status();
                let body = resp.text().await.unwrap_or_default();
                return Err(NativeError::Auth(format!(
                    "oauth refresh refused ({status}): {}",
                    &body[..body.len().min(160)]
                )));
            }
            Err(e) => {
                last_err = NativeError::Network(format!("oauth refresh: {e}"));
            }
        }
        if attempt == 0 {
            tokio::time::sleep(Duration::from_millis(300)).await;
        }
    }
    Err(last_err)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_saved_reusable_credential() {
        let dir = std::env::temp_dir().join(format!("musique-android-tok-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let file = dir.join("credentials.json");
        std::fs::write(
            &file,
            r#"{"username":"listener","auth_type":1,"auth_data":"AQID"}"#,
        )
        .unwrap();
        assert_eq!(
            saved_reusable_credential(&file),
            Some(("listener".into(), vec![1, 2, 3]))
        );
        std::fs::write(
            &file,
            r#"{"username":"listener","auth_type":3,"auth_data":"dG9rZW4="}"#,
        )
        .unwrap();
        assert_eq!(saved_reusable_credential(&file), None);
        assert_eq!(
            saved_access_token_credential(&file),
            Some(("listener".into(), "token".into()))
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn random_hex_has_exact_length() {
        let id = random_hex(40);
        assert_eq!(id.len(), 40);
        assert!(id.bytes().all(|b| b.is_ascii_hexdigit()));
    }
}
