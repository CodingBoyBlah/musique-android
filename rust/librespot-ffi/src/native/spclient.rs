//! Service discovery and bearer-authenticated spclient requests.
//!
//! Independent of librespot: resolves Spotify's access points, spclient hosts,
//! and Connect dealers from `apresolve.spotify.com`, fails over cleanly across
//! multiple regional/global hosts, handles rate limits (`429 Retry-After`) and
//! transient 5xx/timeouts with bounded exponential backoff, and validates every
//! host against `*.spotify.com` before attaching a bearer token.

use std::sync::Mutex;
use std::time::{Duration, Instant};

use reqwest::{Method, StatusCode};
use thiserror::Error;

const DISCOVERY: &str =
    "https://apresolve.spotify.com/v2?type=accesspoint&type=dealer&type=spclient";
/// Discovery answers are stable for hours; refreshed periodically or on network switch.
const DISCOVERY_TTL: Duration = Duration::from_secs(30 * 60);
const API_TIMEOUT: Duration = Duration::from_secs(18);
const MAX_RATE_LIMIT_WAIT: Duration = Duration::from_secs(10);

#[derive(Error, Debug, Clone)]
pub enum NativeError {
    #[error("auth: {0}")]
    Auth(String),
    #[error("not found: {0}")]
    NotFound(String),
    #[error("unavailable: {0}")]
    Unavailable(String),
    #[error("rate limited: {0}")]
    RateLimited(String),
    #[error("network: {0}")]
    Network(String),
    #[error("playback: {0}")]
    Playback(String),
    #[error("invalid input: {0}")]
    InvalidInput(String),
}

impl NativeError {
    pub fn is_auth(&self) -> bool {
        matches!(self, Self::Auth(_))
    }

    pub fn is_unavailable(&self) -> bool {
        matches!(self, Self::Unavailable(_))
    }

    pub fn is_transient(&self) -> bool {
        matches!(self, Self::Network(_) | Self::RateLimited(_))
    }
}

/// Spotify's hosts, in the order discovery ranks them.
#[derive(Clone, Debug, Default)]
pub struct Endpoints {
    pub accesspoint: Vec<String>,
    pub spclient: Vec<String>,
    pub dealer: Vec<String>,
}

static DISCOVERED: Mutex<Option<(Instant, Endpoints)>> = Mutex::new(None);

/// Clears cached service discovery (e.g. after Wi-Fi/cellular transition).
pub fn invalidate_discovery() {
    *DISCOVERED.lock().unwrap_or_else(|e| e.into_inner()) = None;
}

fn hosts(value: &serde_json::Value, key: &str) -> Vec<String> {
    let list = match &value[key] {
        // v2 splits spclient into regional/global; older answers are a flat list
        serde_json::Value::Object(groups) => ["regional", "global"]
            .iter()
            .flat_map(|g| {
                groups
                    .get(*g)
                    .and_then(|v| v.as_array())
                    .cloned()
                    .unwrap_or_default()
            })
            .collect(),
        serde_json::Value::Array(items) => items.clone(),
        _ => Vec::new(),
    };
    let mut out: Vec<String> = Vec::new();
    for host in list.iter().filter_map(|v| v.as_str()) {
        // Only Spotify's own hosts ever see the bearer token.
        let name = host.rsplit_once(':').map_or(host, |(h, _)| h);
        if name.ends_with(".spotify.com")
            && name
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'-'))
            && !out.iter().any(|h| h == host)
        {
            out.push(host.to_string());
        }
    }
    out
}

fn fallback_endpoints() -> Endpoints {
    Endpoints {
        accesspoint: vec![
            "ap.spotify.com:443".into(),
            "ap.spotify.com:4070".into(),
            "ap-gew4.spotify.com:443".into(),
        ],
        spclient: vec![
            "spclient.wg.spotify.com:443".into(),
            "gew4-spclient.spotify.com:443".into(),
        ],
        dealer: vec![
            "dealer.spotify.com:443".into(),
            "gew4-dealer.spotify.com:443".into(),
        ],
    }
}

/// Spotify's access points, API hosts, and dealers.
pub async fn endpoints() -> Result<Endpoints, NativeError> {
    if let Some((at, found)) = DISCOVERED.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
        if at.elapsed() < DISCOVERY_TTL {
            return Ok(found.clone());
        }
    }
    let client = super::http::client();
    let mut last_err = None;
    for attempt in 0..2 {
        match client.get(DISCOVERY).timeout(API_TIMEOUT).send().await {
            Ok(resp) if resp.status().is_success() => match resp.json::<serde_json::Value>().await {
                Ok(value) => {
                    let mut found = Endpoints {
                        accesspoint: hosts(&value, "accesspoint"),
                        spclient: hosts(&value, "spclient"),
                        dealer: hosts(&value, "dealer"),
                    };
                    let fb = fallback_endpoints();
                    if found.accesspoint.is_empty() {
                        found.accesspoint = fb.accesspoint;
                    }
                    if found.spclient.is_empty() {
                        found.spclient = fb.spclient;
                    }
                    if found.dealer.is_empty() {
                        found.dealer = fb.dealer;
                    }
                    *DISCOVERED.lock().unwrap_or_else(|e| e.into_inner()) =
                        Some((Instant::now(), found.clone()));
                    return Ok(found);
                }
                Err(e) => last_err = Some(format!("spotify discovery json: {e}")),
            },
            Ok(resp) => last_err = Some(format!("spotify discovery HTTP {}", resp.status())),
            Err(e) => last_err = Some(format!("spotify discovery: {e}")),
        }
        if attempt == 0 {
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    }
    // Never let a transient apresolve glitch kill playback when canonical
    // Spotify hosts are still reachable directly.
    warn!(
        "[native] apresolve failed ({}), falling back to canonical hosts",
        last_err.unwrap_or_default()
    );
    Ok(fallback_endpoints())
}

fn base(host: &str) -> String {
    let name = host.strip_suffix(":443").unwrap_or(host);
    format!("https://{name}")
}

/// Failures worth trying the next host for.
fn transient(status: StatusCode) -> bool {
    matches!(status.as_u16(), 408 | 429 | 500 | 502 | 503 | 504)
}

fn retry_after(headers: &reqwest::header::HeaderMap) -> Option<Duration> {
    let raw = headers.get("retry-after")?.to_str().ok()?.trim();
    let secs = raw.parse::<u64>().ok()?;
    Some(Duration::from_secs(secs).min(MAX_RATE_LIMIT_WAIT))
}

/// One request to spclient, failing over across up to 4 hosts on transient
/// failures and honoring `429 Retry-After`.
pub async fn request(
    token: &str,
    method: Method,
    path: &str,
    headers: &[(&str, &str)],
    body: Option<Vec<u8>>,
) -> Result<(StatusCode, bytes::Bytes), NativeError> {
    request_on(token, method, path, headers, body, true).await
}

/// Like [`request`] for a write that must not land twice (a remote player
/// command): tries the next host only when this one could not be connected at
/// all, never after a timeout or 5xx that might already have applied it.
pub async fn request_once(
    token: &str,
    method: Method,
    path: &str,
    headers: &[(&str, &str)],
    body: Option<Vec<u8>>,
) -> Result<(StatusCode, bytes::Bytes), NativeError> {
    request_on(token, method, path, headers, body, false).await
}

async fn request_on(
    token: &str,
    method: Method,
    path: &str,
    headers: &[(&str, &str)],
    body: Option<Vec<u8>>,
    retry: bool,
) -> Result<(StatusCode, bytes::Bytes), NativeError> {
    let found = endpoints().await?;
    let client = super::http::client();
    let mut last = NativeError::Network("spotify listed no API host".into());

    for (idx, host) in found.spclient.iter().take(4).enumerate() {
        let mut req = client
            .request(method.clone(), format!("{}{path}", base(host)))
            .bearer_auth(token)
            .timeout(API_TIMEOUT);
        for (k, v) in headers {
            req = req.header(*k, *v);
        }
        if let Some(b) = &body {
            req = req.body(b.clone());
        }
        match req.send().await {
            Ok(res) if retry && transient(res.status()) => {
                let status = res.status();
                if status == StatusCode::TOO_MANY_REQUESTS {
                    let wait = retry_after(res.headers())
                        .unwrap_or_else(|| Duration::from_millis(500 * (idx as u64 + 1)));
                    last = NativeError::RateLimited(format!("{path}: 429"));
                    tokio::time::sleep(wait).await;
                } else {
                    last = NativeError::Network(format!("{path}: {status}"));
                    tokio::time::sleep(Duration::from_millis(150 * (idx as u64 + 1))).await;
                }
            }
            Ok(res) => {
                let status = res.status();
                let bytes = res
                    .bytes()
                    .await
                    .map_err(|e| NativeError::Network(format!("{path}: {e}")))?;
                return Ok((status, bytes));
            }
            Err(e) => {
                last = NativeError::Network(format!("{path}: {e}"));
                if !retry && !e.is_connect() {
                    break;
                }
                if idx + 1 < found.spclient.len().min(4) {
                    tokio::time::sleep(Duration::from_millis(150 * (idx as u64 + 1))).await;
                }
            }
        }
    }
    Err(last)
}

/// A request whose answer must be 2xx.
pub async fn fetch(
    token: &str,
    method: Method,
    path: &str,
    headers: &[(&str, &str)],
    body: Option<Vec<u8>>,
) -> Result<bytes::Bytes, NativeError> {
    checked(path, request(token, method, path, headers, body).await?)
}

/// [`fetch`] for a write that must not land twice.
pub async fn fetch_once(
    token: &str,
    method: Method,
    path: &str,
    headers: &[(&str, &str)],
    body: Option<Vec<u8>>,
) -> Result<bytes::Bytes, NativeError> {
    checked(path, request_once(token, method, path, headers, body).await?)
}

fn checked(
    path: &str,
    (status, bytes): (StatusCode, bytes::Bytes),
) -> Result<bytes::Bytes, NativeError> {
    match status.as_u16() {
        200..=299 => Ok(bytes),
        401 | 403 => Err(NativeError::Auth(format!(
            "{path}: Spotify refused the sign-in ({status})"
        ))),
        404 => Err(NativeError::NotFound(format!("{path}: {status}"))),
        429 => Err(NativeError::RateLimited(format!("{path}: {status}"))),
        _ => Err(NativeError::Network(format!("{path}: {status}"))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_only_spotify_hosts_in_order() {
        let v = serde_json::json!({
            "accesspoint": ["ap-gew4.spotify.com:4070", "evil.example:443", "ap-gew4.spotify.com:4070"],
            "spclient": {"regional": ["gew4-spclient.spotify.com:443"], "global": ["spclient.wg.spotify.com:443"]},
        });
        assert_eq!(hosts(&v, "accesspoint"), vec!["ap-gew4.spotify.com:4070"]);
        assert_eq!(
            hosts(&v, "spclient"),
            vec![
                "gew4-spclient.spotify.com:443",
                "spclient.wg.spotify.com:443"
            ]
        );
        assert!(hosts(&v, "dealer").is_empty());
        assert_eq!(
            base("gew4-spclient.spotify.com:443"),
            "https://gew4-spclient.spotify.com"
        );
    }
}
