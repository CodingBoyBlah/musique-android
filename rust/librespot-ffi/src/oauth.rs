use librespot_core::{Error, config::KEYMASTER_CLIENT_ID};
use librespot_oauth::{OAuthClient, OAuthClientBuilder, OAuthToken};
use oauth2::{AuthorizationCode, PkceCodeVerifier, url::Url};
use once_cell::sync::OnceCell;
use tokio::sync::Mutex;

pub const SPOTIFY_CALLBACK_URI: &str = "http://127.0.0.1:5588/login";
static OAUTH_SCOPES: &[&str] = &[
    "app-remote-control",
    "playlist-modify",
    "playlist-modify-private",
    "playlist-modify-public",
    "playlist-read",
    "playlist-read-collaborative",
    "playlist-read-private",
    "streaming",
    "ugc-image-upload",
    "user-follow-modify",
    "user-follow-read",
    "user-library-modify",
    "user-library-read",
    "user-modify",
    "user-modify-playback-state",
    "user-modify-private",
    "user-personalized",
    "user-read-birthdate",
    "user-read-currently-playing",
    "user-read-email",
    "user-read-play-history",
    "user-read-playback-position",
    "user-read-playback-state",
    "user-read-private",
    "user-read-recently-played",
    "user-top-read",
];

static OAUTH_SESSION: OnceCell<Mutex<Option<OAuthSession>>> = OnceCell::new();

fn oauth_slot() -> &'static Mutex<Option<OAuthSession>> {
    OAUTH_SESSION.get_or_init(|| Mutex::new(None))
}

pub struct OAuthSession {
    client: OAuthClient,
    pub pkce_verifier: Option<PkceCodeVerifier>,
    pub auth_url: Url,
}

impl OAuthSession {
    pub fn new(client_id: &str, redirect_uri: &str, scopes: &[&str]) -> Result<Self, Error> {
        debug!("creating oauth session with client_id: {client_id}, redirect_uri: {redirect_uri}");
        let client = OAuthClientBuilder::new(client_id, redirect_uri, scopes.to_vec())
            .build()
            .map_err(|e| Error::internal(format!("Unable to build OAuth client: {e}")))?;
        let (auth_url, pkce_verifier) = client.set_auth_url();
        debug!("oauth session created with auth_url: {auth_url}");

        Ok(Self {
            client,
            pkce_verifier: Some(pkce_verifier),
            auth_url,
        })
    }

    pub fn auth_url(&self) -> &Url {
        &self.auth_url
    }

    /// Retrieves the access blob using the OAuth code.
    pub async fn get_access_token(&mut self, code: String) -> Result<OAuthToken, Error> {
        let pkce_verifier = self
            .pkce_verifier
            .take()
            .ok_or_else(|| Error::internal("Missing Pkce Verifier".to_string()))?;

        let auth_code = AuthorizationCode::new(code);

        debug!("exchanging oauth code for token");
        let token_response = self
            .client
            .get_access_token_with_verifier_async(pkce_verifier, auth_code)
            .await
            .map_err(|e| {
                error!("oauth token exchange failed: {e}");
                Error::unavailable(format!("Unable to get OAuth token: {e}"))
            })?;
        debug!("oauth token exchange succeeded");

        Ok(token_response)
    }
}

/// Always creates a fresh PKCE `OAuthSession` using Spotify's first-party
/// desktop/keymaster client ID (independent of `librespot-core::Session`),
/// so repeated logins, cancellations, and post-logout sign-ins never fail with
/// `Missing Pkce Verifier`.
pub async fn create_authorization_url() -> Result<Url, Error> {
    let fresh = OAuthSession::new(KEYMASTER_CLIENT_ID, SPOTIFY_CALLBACK_URI, OAUTH_SCOPES)?;
    let url = fresh.auth_url().clone();
    let mut guard = oauth_slot().lock().await;
    *guard = Some(fresh);
    Ok(url)
}

/// Exchanges the OAuth callback `code` against the active PKCE session.
pub async fn exchange_code(code: String) -> Result<OAuthToken, Error> {
    let mut guard = oauth_slot().lock().await;
    let Some(mut session) = guard.take() else {
        return Err(Error::unauthenticated(
            "OAuth session not initialized; start login again",
        ));
    };
    drop(guard);
    session.get_access_token(code).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_spotify_callback_uri_is_valid() {
        assert!(SPOTIFY_CALLBACK_URI.starts_with("http://"));
        assert!(SPOTIFY_CALLBACK_URI.contains("127.0.0.1"));
    }

    #[test]
    fn test_oauth_scopes_not_empty() {
        assert!(!OAUTH_SCOPES.is_empty());
    }

    #[test]
    fn test_oauth_scopes_contains_streaming() {
        assert!(OAUTH_SCOPES.contains(&"streaming"));
    }

    #[test]
    fn test_oauth_scopes_contains_user_read_private() {
        assert!(OAUTH_SCOPES.contains(&"user-read-private"));
    }

    #[test]
    fn test_oauth_scopes_count() {
        assert_eq!(OAUTH_SCOPES.len(), 26);
    }

    #[tokio::test]
    async fn repeated_authorization_urls_refresh_pkce_verifier() {
        let first = create_authorization_url().await.expect("first auth url");
        let second = create_authorization_url().await.expect("second auth url");
        assert_ne!(first.as_str(), second.as_str());
        let guard = oauth_slot().lock().await;
        assert!(
            guard
                .as_ref()
                .and_then(|s| s.pkce_verifier.as_ref())
                .is_some(),
            "fresh oauth session must always hold an unconsumed PKCE verifier"
        );
    }
}
