//! Shared HTTP client tuned for Android mobile networks (Wi-Fi / 5G handoffs).
//!
//! Supports resetting the connection pool when Android switches default
//! networks so dead half-open TCP sockets are evicted immediately instead of
//! stalling range requests for 20 seconds.

use std::sync::RwLock;
use std::time::Duration;

use once_cell::sync::Lazy;
use reqwest::Client;

static CLIENT: Lazy<RwLock<Client>> = Lazy::new(|| RwLock::new(build_client()));

fn build_client() -> Client {
    Client::builder()
        .connect_timeout(Duration::from_secs(10))
        .pool_idle_timeout(Duration::from_secs(60))
        .pool_max_idle_per_host(8)
        .tcp_keepalive(Duration::from_secs(25))
        .tcp_nodelay(true)
        .user_agent("Musique-Android/1.0")
        .build()
        .expect("failed to build native reqwest client")
}

/// Returns a cheap clone (`Arc`) of the current HTTP client.
pub fn client() -> Client {
    CLIENT
        .read()
        .unwrap_or_else(|e| e.into_inner())
        .clone()
}

/// Replaces the HTTP client pool after an Android network transition so stale
/// pooled connections from the previous interface are never reused.
pub fn reset_pool() {
    let fresh = build_client();
    let mut guard = CLIENT.write().unwrap_or_else(|e| e.into_inner());
    *guard = fresh;
}
