//! Dedicated Native Spotify Playback Engine for Musique Android.
//!
//! Completely independent of `librespot-playback` and `librespot-connect`
//! (`Spirc`). Implements Spotify's internal metadata, CDN storage resolution,
//! pipelined Access Point key exchange, AES-128-CTR decryption, progressive
//! HTTP 206 streaming with mirror failover, rolling on-disk instant-resume
//! cache, 4-second decoupled playout ring, Musique-owned queue, and optional
//! Spotify Connect dealer integration.

pub mod ap;
pub mod audio;
pub mod connect;
pub mod http;
pub mod login5;
pub mod player;
pub mod playout;
pub mod proto;
pub mod queue;
pub mod remote;
pub mod resume_cache;
pub mod spclient;
pub mod token;
pub mod wire;

use player::PlaybackSettings;

/// Initialize native engine threads early during `LibrespotFfi.libInit`.
pub fn init() {
    player::init();
}

/// Apply initial settings, warm up AP + discovery, and start optional Connect.
pub fn start(settings: PlaybackSettings) {
    player::init();
    player::update_settings(settings);
    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        rt.spawn(async {
            player::warmup().await;
        });
    }
}

/// Called by Android's `ConnectivityManager` whenever the default network
/// switches (Wi-Fi <-> 5G) or reconnects. Immediately drops stale pooled HTTP
/// sockets, refreshes discovery, reconnects AP & Connect, and resets active
/// stream retry budgets.
pub fn on_network_changed() {
    info!("[native] network transition detected; refreshing pools & connections");
    http::reset_pool();
    spclient::invalidate_discovery();
    remote::bump_network_epoch();
    connect::reconnect_on_network_change();
    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        rt.spawn(async {
            ap::reconnect_on_network_change().await;
            player::warmup().await;
        });
    }
}

/// Tear down playback, Connect, cached tokens, AP keys, and on-disk resume
/// cache when the user signs out.
pub fn clear_on_logout() {
    info!("[native] clearing playback engine state on sign-out");
    player::stop();
    player::clear_prepared();
    connect::stop();
    token::clear_persisted();
    resume_cache::clear_all();
    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        rt.spawn(async {
            ap::reset().await;
            token::reset().await;
        });
    }
}

/// Diagnostic snapshot exposed via `Spirc.diagnostics()`.
pub fn diagnostics() -> Vec<(&'static str, String)> {
    let eng = player::engine();
    let cfg = player::settings();
    let snap = player::snapshot();
    vec![
        ("engine", "native".to_string()),
        ("playing", snap.playing.to_string()),
        ("buffering", snap.buffering.to_string()),
        ("track_uri", snap.track_uri.unwrap_or_default()),
        ("heard_ms", eng.ring.heard_ms().to_string()),
        ("ring_buffered_ms", eng.ring.buffered_ms().to_string()),
        ("ring_underruns", eng.ring.underruns().to_string()),
        ("prepared_cache", player::prepared_cache_count().to_string()),
        (
            "last_resume_cache_hit",
            player::last_resume_was_cache_hit().to_string(),
        ),
        ("ap_connected", ap::is_connected().to_string()),
        ("connect_enabled", connect::is_enabled().to_string()),
        ("connect_connected", connect::is_connected().to_string()),
        ("bitrate", cfg.bitrate.to_string()),
        ("normalisation", cfg.normalisation.to_string()),
        ("gapless", cfg.gapless.to_string()),
        ("crossfade_ms", cfg.crossfade_ms.to_string()),
        ("device_name", cfg.device_name),
        ("device_id", token::device_id()),
    ]
}
