//! Plays downloaded songs and episodes with no network (airplane mode).
//!
//! The Connect runtime (spirc.rs) cannot start offline: it needs the access point and the dealer.
//! This is a separate, plain librespot `Player` on a session that never connects. Everything it
//! needs comes from the download location: the encrypted file, its saved audio key and the saved
//! metadata (see the patched librespot cache, audio key manager and `Metadata::get`). It reports
//! through the same player listener as the Connect runtime, so the now playing UI, the media
//! session and the audio output follow it unchanged. The queue lives in Kotlin
//! (OfflinePlayback.kt), which gets end of track / unavailable through the downloads listener.
//!
//! Only one of the two may produce audio: Kotlin stops this player before Connect plays again.

use std::{
    sync::{Arc, Mutex, atomic::{AtomicU64, Ordering}},
    time::Duration,
};

use librespot_core::{Session, SessionConfig, SpotifyUri};
use librespot_playback::{
    audio_backend::android::AndroidSink,
    config::{AudioFormat, PlayerConfig},
    mixer::{self, Mixer, MixerConfig},
    player::{Player, PlayerEvent},
};
use once_cell::sync::Lazy;

use crate::jni_impl::playback::{METHOD_PLAYING_STATUS, METHOD_POSITION_UPDATE, METHOD_TRACK_CHANGE, player_cb};
use crate::jni_utils::jni_bridge::{BridgeArg, dispatch};

struct OfflinePlayer {
    player: Arc<Player>,
    _mixer: Arc<dyn Mixer>,
    _session: Session,
}

static PLAYER: Lazy<Mutex<Option<OfflinePlayer>>> = Lazy::new(|| Mutex::new(None));
static PLAYER_GENERATION: AtomicU64 = AtomicU64::new(0);
/// Metadata JSON of the item playing, for position updates.
static CURRENT: Lazy<Mutex<Option<(String, String)>>> = Lazy::new(|| Mutex::new(None));

fn build() -> Result<OfflinePlayer, librespot_core::Error> {
    let cache = crate::downloads::location()
        .ok_or_else(|| librespot_core::Error::failed_precondition("no downloads for this account"))?;
    let rt = crate::TOKIO_RUNTIME
        .get()
        .ok_or_else(|| librespot_core::Error::internal("tokio runtime not available"))?;
    // Never connected: the player only reads the download location through this cache.
    let session = Session::with_handle(SessionConfig::default(), Some(cache.for_offline_playback()), rt.handle().clone());

    let player_config = PlayerConfig {
        position_update_interval: Some(Duration::from_millis(5_000)),
        gapless: true,
        ..Default::default()
    };
    let mixer_builder =
        mixer::find(None).ok_or_else(|| librespot_core::Error::internal("no mixer available"))?;
    let mixer = mixer_builder(MixerConfig {
        volume_ctrl: librespot_playback::config::VolumeCtrl::Linear,
        ..Default::default()
    })?;
    // Android's stream volume does the rest, as with the Connect player.
    mixer.set_volume(u16::MAX);

    let player = {
        let _enter = rt.enter();
        Player::new(player_config, session.clone(), mixer.get_soft_volume(), move || {
            Box::new(AndroidSink::offline(AudioFormat::S16))
        })
    };

    let mut events = player.get_player_event_channel();
    let generation = PLAYER_GENERATION.fetch_add(1, Ordering::AcqRel) + 1;
    rt.spawn(async move {
        while let Some(event) = events.recv().await {
            if generation == PLAYER_GENERATION.load(Ordering::Acquire) && is_active() {
                handle_event(event).await;
            }
        }
    });

    Ok(OfflinePlayer { player, _mixer: mixer, _session: session })
}

pub fn begin() {
    AndroidSink::set_offline_output(true);
    crate::jni_utils::playback::clear_track();
}

pub fn is_active() -> bool {
    AndroidSink::is_offline_output()
}

fn with_player<R>(f: impl FnOnce(&Player) -> R) -> Result<R, librespot_core::Error> {
    let mut guard = PLAYER.lock().unwrap();
    if guard.is_none() {
        *guard = Some(build()?);
    }
    Ok(f(&guard.as_ref().expect("built above").player))
}

/// Starts `uri` (which must be downloaded) at `position_ms`.
pub fn load(uri: &str, start_playing: bool, position_ms: u32) -> Result<(), librespot_core::Error> {
    if !crate::downloads::is_offline_playable(uri) {
        return Err(librespot_core::Error::unavailable("no complete offline audio"));
    }
    let uri = SpotifyUri::from_uri(uri)?;
    with_player(|player| player.load(uri, start_playing, position_ms))
}

/// Gets the next item ready so it follows without a gap.
pub fn preload(uri: &str) -> Result<(), librespot_core::Error> {
    if !crate::downloads::is_offline_playable(uri) {
        return Ok(());
    }
    let uri = SpotifyUri::from_uri(uri)?;
    with_player(|player| player.preload(uri))
}

pub fn play() -> Result<(), librespot_core::Error> {
    with_player(|player| player.play())
}

pub fn pause() -> Result<(), librespot_core::Error> {
    with_player(|player| player.pause())
}

pub fn seek(position_ms: u32) -> Result<(), librespot_core::Error> {
    with_player(|player| player.seek(position_ms))
}

/// Stops and frees the player, so the Connect runtime has the output to itself.
pub fn stop() {
    PLAYER_GENERATION.fetch_add(1, Ordering::AcqRel);
    if let Some(offline) = PLAYER.lock().unwrap().take() {
        offline.player.stop();
    }
    *CURRENT.lock().unwrap() = None;
    AndroidSink::set_offline_output(false);
}

async fn current_json(track_id: &SpotifyUri) -> Option<(String, String)> {
    let uri = track_id.to_uri();
    if let Some(current) = CURRENT.lock().unwrap().as_ref().filter(|(u, _)| *u == uri) {
        return Some(current.clone());
    }
    let json = crate::downloads::saved_json(&uri)?;
    *CURRENT.lock().unwrap() = Some((uri.clone(), json.clone()));
    Some((uri, json))
}

async fn position(track_id: &SpotifyUri, position_ms: u32) {
    let (Some(cb), Some((uri, json))) = (player_cb(), current_json(track_id).await) else { return };
    dispatch(
        cb,
        METHOD_POSITION_UPDATE,
        vec![BridgeArg::Str(uri), BridgeArg::Long(position_ms as i64), BridgeArg::Str(json)],
    );
}

fn status(playing: bool) {
    if let Some(cb) = player_cb() {
        dispatch(cb, METHOD_PLAYING_STATUS, vec![BridgeArg::Bool(playing)]);
    }
}

async fn handle_event(event: PlayerEvent) {
    match event {
        PlayerEvent::TrackChanged { audio_item } => {
            let id = audio_item.track_id.clone();
            if let (Some(cb), Some((uri, json))) = (player_cb(), current_json(&id).await) {
                dispatch(cb, METHOD_TRACK_CHANGE, vec![BridgeArg::Str(uri), BridgeArg::Str(json)]);
            }
            crate::jni_impl::downloads::offline_event("track", &id.to_uri(), 0);
        }
        PlayerEvent::Playing { track_id, position_ms, .. } => {
            position(&track_id, position_ms).await;
            status(true);
        }
        PlayerEvent::Paused { track_id, position_ms, .. } => {
            position(&track_id, position_ms).await;
            status(false);
        }
        PlayerEvent::Seeked { track_id, position_ms, .. }
        | PlayerEvent::PositionCorrection { track_id, position_ms, .. }
        | PlayerEvent::PositionChanged { track_id, position_ms, .. } => {
            position(&track_id, position_ms).await;
        }
        PlayerEvent::Stopped { .. } => status(false),
        PlayerEvent::TimeToPreloadNextTrack { track_id, .. } => {
            crate::jni_impl::downloads::offline_event("preload", &track_id.to_uri(), 0);
        }
        PlayerEvent::EndOfTrack { track_id, .. } => {
            crate::jni_impl::downloads::offline_event("end", &track_id.to_uri(), 0);
        }
        PlayerEvent::Unavailable { track_id, .. } => {
            crate::jni_impl::downloads::offline_event("unavailable", &track_id.to_uri(), 0);
        }
        _ => {}
    }
}
