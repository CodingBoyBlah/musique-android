//! Login5: trades a reusable Spotify credential for a first-party access token.
//!
//! Existing Musique Android users already have a saved `credentials.json`
//! (`auth_type = 1`, reusable stored Spotify credential). Login5 turns it into
//! the exact first-party bearer token the native engine needs, so upgrading via
//! OTA never forces anyone back to the browser.

use std::time::Duration;

use sha1::{Digest, Sha1};

use super::proto::{Fields, Msg};
use super::spclient::NativeError;

const ENDPOINT: &str = "https://login5.spotify.com/v3/login";
const TIMEOUT: Duration = Duration::from_secs(20);
/// Challenge rounds one login answers before giving up.
const ROUNDS: usize = 3;
/// Cap on hashcash difficulty bits (Spotify asks for ~10).
const HARDEST: u32 = 24;
const MOST_CHALLENGES: usize = 4;
/// `LoginError` values meaning the credential itself is no longer accepted.
const INVALID_CREDENTIALS: u64 = 1;
const UNKNOWN_IDENTIFIER: u64 = 5;

/// What a successful login5 exchange hands back.
pub struct Granted {
    pub access_token: String,
    pub lifetime: Duration,
    pub username: String,
}

struct Hashcash {
    prefix: Vec<u8>,
    length: u32,
}

/// Log `username` in with a reusable `credential`.
pub async fn login(
    client_id: &str,
    device_id: &str,
    username: &str,
    credential: &[u8],
) -> Result<Granted, NativeError> {
    let mut context: Vec<u8> = Vec::new();
    let mut solutions: Option<Msg> = None;
    let client = super::http::client();

    for round in 1..=ROUNDS {
        let mut request =
            Msg::new().msg(1, Msg::new().string(1, client_id).string(2, device_id));
        if !context.is_empty() {
            request = request.bytes(2, &context);
        }
        if let Some(solved) = solutions.take() {
            request = request.msg(3, solved);
        }
        request = request.msg(100, Msg::new().string(1, username).bytes(2, credential));

        let response = client
            .post(ENDPOINT)
            .timeout(TIMEOUT)
            .header("Content-Type", "application/x-protobuf")
            .header("Accept", "application/x-protobuf")
            .body(request.into_vec())
            .send()
            .await
            .map_err(|e| NativeError::Network(format!("login5: {e}")))?;

        let status = response.status();
        if status.as_u16() == 429 {
            return Err(NativeError::RateLimited("login5 rate limited".into()));
        }
        if !status.is_success() {
            return Err(NativeError::Auth(format!(
                "login5 refused the sign-in ({status})"
            )));
        }

        let body = response
            .bytes()
            .await
            .map_err(|e| NativeError::Network(format!("login5: {e}")))?;
        let reply = Fields::parse(&body)
            .ok_or_else(|| NativeError::Auth("login5 sent an unreadable answer".into()))?;

        if let Some(ok) = reply.msg(1) {
            let access_token = ok.string(2).unwrap_or_default().to_string();
            let granted_user = ok.string(1).unwrap_or_default();
            if access_token.is_empty() || (!granted_user.is_empty() && granted_user != username) {
                return Err(NativeError::Auth(
                    "login5 granted a different account".into(),
                ));
            }
            return Ok(Granted {
                access_token,
                lifetime: Duration::from_secs(ok.varint(4).unwrap_or(3600)),
                username: if granted_user.is_empty() {
                    username.to_string()
                } else {
                    granted_user.to_string()
                },
            });
        }

        let challenges: Vec<Hashcash> = reply
            .msg(3)
            .map(|c| {
                c.all_bytes(1)
                    .into_iter()
                    .filter_map(Fields::parse)
                    .filter_map(|challenge| {
                        let h = challenge.msg(1)?;
                        Some(Hashcash {
                            prefix: h.bytes(1)?.to_vec(),
                            length: h.varint(2)? as u32,
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();

        if !challenges.is_empty() && round < ROUNDS {
            let ctx = reply.bytes(5).unwrap_or_default().to_vec();
            let solved = {
                let ctx = ctx.clone();
                tokio::task::spawn_blocking(move || solve(&ctx, &challenges))
                    .await
                    .map_err(|e| NativeError::Auth(format!("login5 challenge: {e}")))??
            };
            context = ctx;
            solutions = Some(solved);
            continue;
        }

        return Err(match reply.varint(2) {
            Some(INVALID_CREDENTIALS | UNKNOWN_IDENTIFIER) => {
                NativeError::Auth("Spotify no longer accepts the saved sign-in".into())
            }
            other => NativeError::Auth(format!("login5 refused the sign-in (error {other:?})")),
        });
    }
    Err(NativeError::Auth(
        "login5 kept asking for challenges".into(),
    ))
}

fn solve(context: &[u8], challenges: &[Hashcash]) -> Result<Msg, NativeError> {
    if challenges.len() > MOST_CHALLENGES {
        return Err(NativeError::Auth("login5 set too many challenges".into()));
    }
    let mut out = Msg::new();
    for challenge in challenges {
        let suffix = hashcash_suffix(context, challenge)?;
        out = out.msg(1, Msg::new().msg(1, Msg::new().bytes(1, &suffix)));
    }
    Ok(out)
}

/// The suffix whose SHA-1 after the prefix ends in `length` zero bits, counting
/// up from a start fixed by the login context, as Spotify's own clients do.
fn hashcash_suffix(context: &[u8], challenge: &Hashcash) -> Result<Vec<u8>, NativeError> {
    let wanted = challenge.length;
    if wanted > HARDEST {
        return Err(NativeError::Auth("login5 asked for too much work".into()));
    }
    let start = tail(&Sha1::digest(context));
    for counter in 0..1_i64 << (wanted + 8) {
        let mut suffix = start.wrapping_add(counter).to_be_bytes().to_vec();
        suffix.extend_from_slice(&counter.to_be_bytes());
        let mut hasher = Sha1::new();
        hasher.update(&challenge.prefix);
        hasher.update(&suffix);
        if tail(&hasher.finalize()).trailing_zeros() >= wanted {
            return Ok(suffix);
        }
    }
    Err(NativeError::Auth(
        "login5 challenge has no answer".into(),
    ))
}

/// Bytes 12..20 of a SHA-1 digest as a big-endian number.
fn tail(hash: &[u8]) -> i64 {
    hash.get(12..20)
        .and_then(|b| <[u8; 8]>::try_from(b).ok())
        .map_or(0, i64::from_be_bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hashcash_answer_has_the_asked_zero_bits() {
        let challenge = Hashcash {
            prefix: b"musique".to_vec(),
            length: 10,
        };
        let suffix = hashcash_suffix(b"context", &challenge).unwrap();
        assert_eq!(suffix.len(), 16);
        let mut h = Sha1::new();
        h.update(&challenge.prefix);
        h.update(&suffix);
        assert!(tail(&h.finalize()).trailing_zeros() >= 10);
    }
}
