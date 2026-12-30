//! Optional native Spotify Connect dealer integration for Android.
//!
//! * Registers Musique as a `SMARTPHONE` (`DeviceType = 3`) over a persistent
//!   dealer WebSocket (`wss://<dealer>/?access_token=<token>`).
//! * Enforces 30 s ping / 15 s pong liveness detection so dead mobile NAT
//!   sockets reconnect promptly, plus immediate reconnect on network switches.
//! * Completely decoupled from local playback: if Connect is disabled, offline,
//!   or reconnecting, local playback continues without interruption.
//! * Publishes full player state + queue (`prev_tracks`, `next_tracks`,
//!   `queue_revision`, options, volume, accurate `heard_ms` position).
//! * Routes incoming remote commands (`transfer`, `play`, `pause`, `resume`,
//!   `seek_to`, `skip_next`, `skip_prev`, `add_to_queue`, `set_queue`,
//!   `set_options`, `volume`) straight into `native::player` & `native::queue`.
//! * Preserves `SpotifyAppGuard` (`LOCAL_PEER` / `LOCAL_PHONE_NAME`) protection
//!   against MIUI/HyperOS same-phone Spotify app ghost pauses.

use std::collections::HashMap;
use std::io::Read;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use futures_util::{SinkExt, StreamExt};
use librespot_connect::{ConnectDevices, LOCAL_PEER, LOCAL_PEER_ACTIVITY_MS, LOCAL_PHONE_NAME, UpcomingQueue};
use librespot_core::Error as CoreError;
use librespot_protocol::connect::{Capabilities, Cluster, DeviceInfo};
use librespot_protocol::devices::DeviceType;
use librespot_protocol::player::{ContextPlayerOptions, PlayerState, ProvidedTrack};
use protobuf::{Message as ProtoMessage, MessageField};
use reqwest::Method;
use serde_json::{Value, json};
use tokio::sync::Notify;
use tokio::task::JoinHandle;
use tokio_tungstenite::tungstenite::Message;

use super::audio;
use super::player::{self, LocalPlayerSnapshot};
use super::proto::{Fields, Msg};
use super::queue::{CONNECT_NEXT_CARRIED, CONNECT_PREV_CARRIED, QueueItem};
use super::spclient::{self, NativeError};
use super::token;
use crate::collection_session::CollectionSession;
use crate::types::responses::DevicesResponse;

const PING_EVERY: Duration = Duration::from_secs(30);
const PONG_TIMEOUT: Duration = Duration::from_secs(15);
const STATE_EVERY: Duration = Duration::from_secs(2);
const NEW_DEVICE: u64 = 3;
const PLAYER_STATE_CHANGED: u64 = 4;
const VOLUME_CHANGED: u64 = 5;
const CONNECT_STATE: u64 = 2;
const DEVICE_TYPE_SMARTPHONE: u64 = 3;

static ENABLED: AtomicBool = AtomicBool::new(true);
static CONNECTED: AtomicBool = AtomicBool::new(false);
static RUNTIME_GEN: AtomicU64 = AtomicU64::new(1);
static CONN_GEN: AtomicU64 = AtomicU64::new(0);
static OWN_GEN: AtomicU64 = AtomicU64::new(1);
static SERVER_TIME_DELTA_MS: std::sync::atomic::AtomicI64 = std::sync::atomic::AtomicI64::new(0);

static TASK: OnceLock<Mutex<Option<JoinHandle<()>>>> = OnceLock::new();
static POKE: OnceLock<Arc<Notify>> = OnceLock::new();
static RECONNECT_NOW: OnceLock<Arc<Notify>> = OnceLock::new();
static ROSTER: OnceLock<Mutex<Option<ConnectDevices>>> = OnceLock::new();
static LAST_ACTIVE_ID: OnceLock<Mutex<String>> = OnceLock::new();

fn task_lock() -> &'static Mutex<Option<JoinHandle<()>>> {
    TASK.get_or_init(|| Mutex::new(None))
}

fn poker() -> Arc<Notify> {
    POKE.get_or_init(|| Arc::new(Notify::new())).clone()
}

fn reconnect_signal() -> Arc<Notify> {
    RECONNECT_NOW
        .get_or_init(|| Arc::new(Notify::new()))
        .clone()
}

fn roster_lock() -> &'static Mutex<Option<ConnectDevices>> {
    ROSTER.get_or_init(|| Mutex::new(None))
}

fn last_active_lock() -> &'static Mutex<String> {
    LAST_ACTIVE_ID.get_or_init(|| Mutex::new(String::new()))
}

pub fn is_connected() -> bool {
    CONNECTED.load(Ordering::Relaxed)
}

pub fn is_enabled() -> bool {
    ENABLED.load(Ordering::Relaxed)
}

/// Signal the dealer loop to publish the updated local playback state now.
pub fn poke() {
    if let Some(n) = POKE.get() {
        n.notify_one();
    }
}

/// Immediately tear down and re-establish the dealer WebSocket on network change.
pub fn reconnect_on_network_change() {
    if !ENABLED.load(Ordering::Relaxed) {
        return;
    }
    reconnect_signal().notify_waiters();
}

/// Start or stop the native Connect dealer according to user preference.
pub fn apply_enabled(enabled: bool) {
    ENABLED.store(enabled, Ordering::SeqCst);
    let mut guard = task_lock().lock().unwrap_or_else(|e| e.into_inner());
    let alive = guard.as_ref().is_some_and(|h| !h.is_finished());

    if enabled && !alive {
        if let Some(rt) = crate::TOKIO_RUNTIME.get() {
            let poke = poker();
            let reconn = reconnect_signal();
            *guard = Some(rt.spawn(run_loop(poke, reconn)));
            info!("[native connect] started Connect dealer task");
        }
    } else if !enabled && alive {
        if let Some(handle) = guard.take() {
            handle.abort();
        }
        CONNECTED.store(false, Ordering::SeqCst);
        *roster_lock().lock().unwrap_or_else(|e| e.into_inner()) = None;
        info!("[native connect] stopped Connect dealer (disabled by user)");
    }
}

/// Stop Connect cleanly on sign-out or shutdown.
pub fn stop() {
    let mut guard = task_lock().lock().unwrap_or_else(|e| e.into_inner());
    if let Some(handle) = guard.take() {
        handle.abort();
    }
    CONNECTED.store(false, Ordering::SeqCst);
    *roster_lock().lock().unwrap_or_else(|e| e.into_inner()) = None;
    *last_active_lock().lock().unwrap_or_else(|e| e.into_inner()) = String::new();
    RUNTIME_GEN.fetch_add(1, Ordering::SeqCst);
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Record a received `Cluster` protobuf into `ROSTER` and update ownership generation.
fn remember_cluster(raw: &[u8]) -> Option<String> {
    let cluster = Cluster::parse_from_bytes(raw).ok()?;
    if cluster.device.is_empty() && cluster.active_device_id.is_empty() {
        return None;
    }

    // Track server clock delta for accurate remote progress interpolation.
    if cluster.changed_timestamp_ms > 0 {
        let local_now = now_ms() as i64;
        SERVER_TIME_DELTA_MS.store(
            cluster.changed_timestamp_ms.saturating_sub(local_now),
            Ordering::Relaxed,
        );
    }

    // Auto-detect official Spotify app running on the same Xiaomi/Android phone!
    detect_local_peer(&cluster);

    let active = cluster.active_device_id.clone();
    let mut prev_active = last_active_lock().lock().unwrap_or_else(|e| e.into_inner());
    if *prev_active != active {
        *prev_active = active.clone();
        OWN_GEN.fetch_add(1, Ordering::SeqCst);
    }
    drop(prev_active);

    let player_state = cluster.player_state.into_option();
    let is_playing = !active.is_empty()
        && player_state
            .as_ref()
            .is_some_and(|p| p.is_playing && !p.is_paused);

    let roster = ConnectDevices {
        active_device_id: active.clone(),
        is_playing,
        devices: cluster.device,
        connection_generation: CONN_GEN.load(Ordering::Relaxed),
        ownership_generation: OWN_GEN.load(Ordering::Relaxed),
        player_state,
    };
    *roster_lock().lock().unwrap_or_else(|e| e.into_inner()) = Some(roster);
    Some(active)
}

/// Auto-detect if another Smartphone device in the cluster has this phone's
/// name (i.e. the official Spotify app installed alongside Musique).
fn detect_local_peer(cluster: &Cluster) {
    let local_id = token::device_id();
    let phone_marks: Vec<String> = LOCAL_PHONE_NAME
        .lock()
        .map(|g| g.clone())
        .unwrap_or_default();
    if phone_marks.is_empty() {
        return;
    }
    for (id, info) in &cluster.device {
        if id == &local_id {
            continue;
        }
        if info.device_type.enum_value_or_default() == DeviceType::SMARTPHONE
            && phone_marks
                .iter()
                .any(|m| !m.is_empty() && info.name.eq_ignore_ascii_case(m))
        {
            if let Ok(mut peer) = LOCAL_PEER.lock() {
                if peer.as_deref() != Some(id.as_str()) {
                    *peer = Some(id.clone());
                }
            }
            if cluster.active_device_id == *id {
                LOCAL_PEER_ACTIVITY_MS.store(now_ms(), Ordering::Relaxed);
            }
            break;
        }
    }
}

/// Returns true if `sender_id` is the official Spotify app on this same phone.
fn is_local_peer_sender(sender_id: &str) -> bool {
    if sender_id.is_empty() {
        return false;
    }
    if let Ok(peer) = LOCAL_PEER.lock() {
        if peer.as_deref() == Some(sender_id) {
            return true;
        }
    }
    // Also check latest roster by Smartphone name match in case LOCAL_PEER wasn't cached yet.
    let phone_marks: Vec<String> = LOCAL_PHONE_NAME
        .lock()
        .map(|g| g.clone())
        .unwrap_or_default();
    if phone_marks.is_empty() {
        return false;
    }
    if let Some(roster) = roster_lock().lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
        if let Some(info) = roster.devices.get(sender_id) {
            if info.device_type.enum_value_or_default() == DeviceType::SMARTPHONE
                && phone_marks
                    .iter()
                    .any(|m| !m.is_empty() && info.name.eq_ignore_ascii_case(m))
            {
                return true;
            }
        }
    }
    false
}

/// Construct a local-only `ConnectDevices` roster from `native::player::snapshot()`
/// so Android UI & `ConnectPlaybackMonitor` always know local playback state even
/// when Connect is disabled, offline, or still connecting.
fn local_fallback_roster() -> ConnectDevices {
    let local_id = token::device_id();
    let cfg = player::settings();
    let snap = player::snapshot();

    let mut devices = HashMap::new();
    devices.insert(
        local_id.clone(),
        DeviceInfo {
            can_play: true,
            volume: snap.volume,
            name: cfg.device_name,
            device_type: DeviceType::SMARTPHONE.into(),
            capabilities: MessageField::some(Capabilities {
                can_be_player: true,
                is_observable: true,
                is_controllable: true,
                volume_steps: 64,
                ..Default::default()
            }),
            ..Default::default()
        },
    );

    let player_state = snap.track_uri.as_ref().map(|uri| {
        let mut ps = PlayerState::new();
        ps.timestamp = now_ms() as i64;
        ps.context_uri = if snap.queue.context_uri.is_empty() {
            uri.clone()
        } else {
            snap.queue.context_uri.clone()
        };
        ps.duration = snap.duration_ms as i64;
        ps.position_as_of_timestamp = snap.position_ms as i64;
        ps.playback_speed = 1.0;
        ps.is_playing = true;
        ps.is_paused = !snap.playing;
        ps.is_buffering = snap.buffering;
        ps.track = MessageField::some(ProvidedTrack {
            uri: uri.clone(),
            uid: snap
                .queue
                .current
                .as_ref()
                .map(|c| c.uid.clone())
                .unwrap_or_default(),
            provider: snap
                .queue
                .current
                .as_ref()
                .map(|c| c.provider.clone())
                .unwrap_or_else(|| "context".to_string()),
            ..Default::default()
        });
        ps.options = MessageField::some(ContextPlayerOptions {
            shuffling_context: snap.queue.shuffle,
            repeating_context: snap.queue.repeat_context,
            repeating_track: snap.queue.repeat_track,
            ..Default::default()
        });
        ps.next_tracks = snap
            .queue
            .next
            .iter()
            .map(|t| ProvidedTrack {
                uri: t.uri.clone(),
                uid: t.uid.clone(),
                provider: t.provider.clone(),
                ..Default::default()
            })
            .collect();
        ps
    });

    ConnectDevices {
        active_device_id: if snap.track_uri.is_some() || snap.is_active {
            local_id
        } else {
            String::new()
        },
        is_playing: snap.playing,
        devices,
        connection_generation: CONN_GEN.load(Ordering::Relaxed),
        ownership_generation: OWN_GEN.load(Ordering::Relaxed),
        player_state,
    }
}

fn current_collection_session() -> CollectionSession {
    if let Ok(Ok(identity)) = crate::session::with_session(crate::collection_session::identity) {
        return identity;
    }
    CollectionSession {
        account_id: token::cached_username().unwrap_or_else(|| "native".to_string()),
        session_id: token::device_id(),
    }
}

/// Device picker roster for `SpClient.getDevices`.
pub async fn devices_response() -> Result<DevicesResponse, CoreError> {
    if !token::has_credentials() && !CONNECTED.load(Ordering::Relaxed) {
        return Err(CoreError::failed_precondition(
            "Connect not initialized (no Spotify credentials)",
        ));
    }
    let local_id = token::device_id();
    let roster = roster_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()
        .unwrap_or_else(local_fallback_roster);
    Ok(crate::connect_devices::response(
        roster,
        local_id,
        current_collection_session(),
    ))
}

/// Active Connect or local playback snapshot for `SpClient.getConnectPlayback`.
pub fn playback_snapshot() -> Result<crate::remote_playback::Snapshot, CoreError> {
    let local_id = token::device_id();
    let live = roster_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone();

    // If a REMOTE device is actively playing in the cluster, return the cluster
    // snapshot so Android's Connect monitor displays & controls that device.
    // Otherwise (we are active, or Connect is off/offline), return our accurate
    // local snapshot!
    let (roster, delta) = match live {
        Some(r)
            if !r.active_device_id.is_empty()
                && r.active_device_id != local_id
                && !is_local_peer_sender(&r.active_device_id) =>
        {
            (r, SERVER_TIME_DELTA_MS.load(Ordering::Relaxed))
        }
        _ => (local_fallback_roster(), 0),
    };

    Ok(crate::remote_playback::snapshot(
        &roster,
        local_id,
        current_collection_session(),
        RUNTIME_GEN.load(Ordering::Relaxed),
        now_ms() as i64,
        delta,
    ))
}

/// Remote device upcoming queue for `QueueNative.snapshot(remote = true)`.
pub fn remote_upcoming_queue() -> Option<UpcomingQueue> {
    let local_id = token::device_id();
    let roster = roster_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()?;
    if roster.active_device_id.is_empty() || roster.active_device_id == local_id {
        return None;
    }
    roster.player_state.as_ref().map(UpcomingQueue::from_player)
}

/// Transfer playback to `target_device_id` (local or remote).
pub async fn transfer_to_device(
    target_device_id: String,
    _expected: CollectionSession,
) -> Result<(), CoreError> {
    let local_id = token::device_id();
    let active_id = roster_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .map(|r| r.active_device_id.clone())
        .filter(|id| !id.is_empty())
        .unwrap_or_else(|| local_id.clone());

    if target_device_id == local_id && active_id == local_id {
        player::set_local_active(true);
        player::play();
        poke();
        return Ok(());
    }

    let bearer = token::bearer()
        .await
        .map_err(|e| CoreError::unavailable(e.to_string()))?;
    let path = format!(
        "/connect-state/v1/connect/transfer/from/{}/to/{}",
        crate::native_request::component(&active_id),
        crate::native_request::component(&target_device_id),
    );
    let body = json!({ "transfer_options": { "restore_paused": "restore" } })
        .to_string()
        .into_bytes();

    let (status, bytes) = send_spclient_once(&bearer.token, Method::POST, &path, body)
        .await
        .map_err(|e| CoreError::unavailable(e.to_string()))?;
    if !status.is_success() {
        return Err(CoreError::unavailable(format!(
            "Connect transfer HTTP {status}: {}",
            String::from_utf8_lossy(&bytes[..bytes.len().min(160)])
        )));
    }
    if target_device_id != local_id {
        player::set_local_active(false);
        player::pause();
    } else {
        player::set_local_active(true);
    }
    poke();
    Ok(())
}

/// Transfer playback from the currently active remote device to THIS phone.
pub async fn transfer_here() -> Result<(), CoreError> {
    let local_id = token::device_id();
    transfer_to_device(local_id, current_collection_session()).await
}

/// Validate and send a remote playback command to another active Connect device.
pub async fn send_remote_command(
    command: crate::remote_playback::Command,
) -> Result<(), CoreError> {
    let local_id = token::device_id();
    let roster = roster_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()
        .ok_or_else(|| CoreError::failed_precondition("No Connect cluster available"))?;
    crate::remote_playback::validate(&roster, &command, &local_id)?;
    let (method, endpoint, body) = crate::remote_playback::wire(&command, &local_id)?;
    let req_method = Method::from_bytes(method.as_str().as_bytes())
        .map_err(|e| CoreError::invalid_argument(e.to_string()))?;

    let bearer = token::bearer()
        .await
        .map_err(|e| CoreError::unavailable(e.to_string()))?;
    let (status, bytes) = send_spclient_once(&bearer.token, req_method, &endpoint, body)
        .await
        .map_err(|e| CoreError::unavailable(e.to_string()))?;
    if !status.is_success() {
        return Err(CoreError::unavailable(format!(
            "Connect command HTTP {status}: {}",
            String::from_utf8_lossy(&bytes[..bytes.len().min(160)])
        )));
    }
    Ok(())
}

async fn send_spclient_once(
    token: &str,
    method: Method,
    path: &str,
    body: Vec<u8>,
) -> Result<(reqwest::StatusCode, bytes::Bytes), NativeError> {
    let (status, bytes) = spclient::request_once(
        token,
        method.clone(),
        path,
        &[("Content-Type", "application/json")],
        Some(body.clone()),
    )
    .await?;
    if status.as_u16() == 401 {
        let fresh = token::refresh_bearer().await?;
        return spclient::request_once(
            &fresh.token,
            method,
            path,
            &[("Content-Type", "application/json")],
            Some(body),
        )
        .await;
    }
    Ok((status, bytes))
}

// ---------------------------------------------------------------------------
// Dealer WebSocket Loop & PutStateRequest Protobuf Encoding
// ---------------------------------------------------------------------------

struct DeviceState {
    id: String,
    name: String,
    connection_id: String,
    message_id: u32,
    active: bool,
    active_since: Instant,
    last_sender: String,
    last_command: u32,
    started_at: u64,
    session_id: String,
    playback_id: String,
    sent: Option<(Instant, LocalPlayerSnapshot)>,
}

impl DeviceState {
    fn encode_put_state(&mut self, snap: &LocalPlayerSnapshot, reason: u64) -> Vec<u8> {
        self.message_id = self.message_id.wrapping_add(1);
        let capabilities = Msg::new()
            .varint(2, 1) // can_be_player
            .varint(5, 1) // gaia_eq_connect_id
            .varint(7, 1) // is_observable
            .varint(8, 64) // volume_steps
            .string(9, "audio/track")
            .varint(10, 1) // command_acks
            .varint(16, 1) // is_controllable
            .varint(19, 1) // supports_transfer_command
            .varint(20, 1) // supports_command_request
            .varint(22, 1) // needs_full_player_state
            .varint(23, 1) // supports_gzip_pushes
            .varint(25, 1); // supports_set_options_command

        let info = Msg::new()
            .varint(1, 1) // can_play
            .varint(2, snap.volume as u64)
            .string(3, &self.name)
            .msg(4, capabilities)
            .string(6, concat!("Musique-Android ", env!("CARGO_PKG_VERSION")))
            .varint(7, DEVICE_TYPE_SMARTPHONE)
            .string(9, "3.2.6")
            .string(10, &self.id)
            .string(13, token::PLAYBACK_CLIENT_ID)
            .string(14, "musique")
            .string(15, "Musique");

        let mut player_msg = Msg::new().varint(1, now_ms()).double(9, 1.0);
        if let Some(uri) = &snap.track_uri {
            let context = if snap.queue.context_uri.is_empty() {
                uri.as_str()
            } else {
                snap.queue.context_uri.as_str()
            };
            let current = snap
                .queue
                .current
                .clone()
                .filter(|c| c.uri == *uri)
                .unwrap_or_else(|| QueueItem::new(uri.clone(), "context"));

            let options = Msg::new()
                .varint(1, snap.queue.shuffle as u64)
                .varint(2, snap.queue.repeat_context as u64)
                .varint(3, snap.queue.repeat_track as u64);

            player_msg = player_msg
                .string(2, context)
                .string(3, &format!("context://{context}"))
                .msg(7, encode_provided_track(&current, context))
                .string(8, &self.playback_id)
                .varint(10, snap.position_ms as u64)
                .varint(11, snap.duration_ms)
                .varint(12, 1) // is_playing (track loaded)
                .varint(13, (!snap.playing) as u64) // is_paused
                .varint(14, (snap.buffering && snap.playing) as u64) // is_buffering
                .msg(16, options);

            for prev in snap.queue.prev.iter().take(CONNECT_PREV_CARRIED) {
                player_msg = player_msg.msg(19, encode_provided_track(prev, context));
            }
            for next in snap.queue.next.iter().take(CONNECT_NEXT_CARRIED) {
                player_msg = player_msg.msg(20, encode_provided_track(next, context));
            }
            player_msg = player_msg
                .string(23, &self.session_id)
                .string(24, &snap.queue.revision);
        }

        Msg::new()
            .msg(2, Msg::new().msg(1, info).msg(2, player_msg))
            .varint(3, CONNECT_STATE)
            .varint(4, self.active as u64)
            .varint(5, reason)
            .varint(6, self.message_id as u64)
            .string(7, &self.last_sender)
            .varint(8, self.last_command as u64)
            .varint(9, self.started_at)
            .varint(12, now_ms())
            .into_vec()
    }

    async fn put_state(&mut self, snap: &LocalPlayerSnapshot, reason: u64) {
        let body = self.encode_put_state(snap, reason);
        let bearer = match token::bearer().await {
            Ok(b) => b,
            Err(e) => {
                debug!("[native connect] no bearer for put_state: {e}");
                return;
            }
        };
        let path = format!("/connect-state/v1/devices/{}", self.id);
        let headers = [
            ("X-Spotify-Connection-Id", self.connection_id.as_str()),
            ("Content-Type", "application/x-protobuf"),
            ("Accept", "application/x-protobuf"),
        ];
        let mut res =
            spclient::request(&bearer.token, Method::PUT, &path, &headers, Some(body.clone()))
                .await;
        if let Ok((status, _)) = &res {
            if status.as_u16() == 401 {
                if let Ok(fresh) = token::refresh_bearer().await {
                    res = spclient::request(&fresh.token, Method::PUT, &path, &headers, Some(body))
                        .await;
                }
            }
        }
        match res {
            Ok((status, cluster)) if status.is_success() => {
                remember_cluster(&cluster);
            }
            Ok((status, _)) => debug!("[native connect] put_state refused: HTTP {status}"),
            Err(e) => debug!("[native connect] put_state network error: {e}"),
        }
        self.sent = Some((Instant::now(), snap.clone()));
    }

    fn has_changed(&self, snap: &LocalPlayerSnapshot) -> bool {
        let Some((at, last)) = &self.sent else {
            return true;
        };
        if last.track_uri != snap.track_uri
            || last.playing != snap.playing
            || last.buffering != snap.buffering
            || last.volume != snap.volume
            || last.queue.revision != snap.queue.revision
            || last.queue.shuffle != snap.queue.shuffle
            || last.queue.repeat_context != snap.queue.repeat_context
            || last.queue.repeat_track != snap.queue.repeat_track
        {
            return true;
        }
        let expected = if last.playing && !last.buffering {
            last.position_ms as u64 + at.elapsed().as_millis() as u64
        } else {
            last.position_ms as u64
        };
        (snap.position_ms as u64).abs_diff(expected) > 2500
    }

    async fn publish_if_changed(&mut self) {
        let cfg_name = player::settings().device_name;
        if !cfg_name.trim().is_empty() && cfg_name != self.name {
            self.name = cfg_name;
        }
        let snap = player::snapshot();
        if snap.track_uri != self.sent.as_ref().and_then(|(_, s)| s.track_uri.clone()) {
            self.playback_id = token::random_hex(32);
        }
        if snap.playing && snap.track_uri.is_some() && !self.active {
            self.active = true;
            self.active_since = Instant::now();
            self.started_at = now_ms();
            player::set_local_active(true);
        }
        if self.has_changed(&snap) {
            let volume_only = self.sent.as_ref().is_some_and(|(_, s)| {
                s.volume != snap.volume
                    && s.track_uri == snap.track_uri
                    && s.playing == snap.playing
                    && s.queue.revision == snap.queue.revision
            });
            self.put_state(
                &snap,
                if volume_only {
                    VOLUME_CHANGED
                } else {
                    PLAYER_STATE_CHANGED
                },
            )
            .await;
        }
    }

    async fn handle_cluster_active(&mut self, now_active: &str) {
        if !self.active || now_active.is_empty() || now_active == self.id {
            return;
        }
        if self.active_since.elapsed() < Duration::from_secs(3) {
            return;
        }
        // Ignore ghost activations from the official Spotify app on THIS phone.
        if is_local_peer_sender(now_active) {
            LOCAL_PEER_ACTIVITY_MS.store(now_ms(), Ordering::Relaxed);
            debug!("[native connect] ignoring same-phone Spotify peer cluster flap");
            return;
        }
        info!("[native connect] playback moved to remote device {}", &now_active[..now_active.len().min(8)]);
        self.active = false;
        player::set_local_active(false);
        player::pause();
        let snap = player::snapshot();
        self.put_state(&snap, PLAYER_STATE_CHANGED).await;
    }

    async fn handle_command(&mut self, request: &Value) -> bool {
        let command = &request["command"];
        let endpoint = command["endpoint"].as_str().unwrap_or_default();
        let sender = request["sent_by_device_id"]
            .as_str()
            .unwrap_or_default()
            .to_string();
        self.last_sender = sender.clone();
        self.last_command = request["message_id"].as_u64().unwrap_or(0) as u32;

        // Protect against MIUI/HyperOS same-phone official Spotify app ghost pauses!
        if endpoint == "pause" && is_local_peer_sender(&sender) && player::is_playing() {
            LOCAL_PEER_ACTIVITY_MS.store(now_ms(), Ordering::Relaxed);
            info!("[native connect] dropped ghost pause from same-phone Spotify app");
            return true;
        }

        info!("[native connect] remote command: {endpoint}");
        match endpoint {
            "transfer" => {
                let Some(raw) = command["data"]
                    .as_str()
                    .and_then(|d| base64::engine::general_purpose::STANDARD.decode(d).ok())
                else {
                    return false;
                };
                let Some(t) = parse_transfer(&raw) else {
                    return false;
                };
                self.active = true;
                self.active_since = Instant::now();
                self.started_at = now_ms();
                player::set_local_active(true);

                let ctx = t
                    .context_uri
                    .filter(|c| !c.is_empty())
                    .or_else(|| t.track_uri.clone())
                    .unwrap_or_default();
                if !ctx.is_empty() {
                    player::load_context(
                        ctx,
                        t.track_uri,
                        t.shuffle,
                        t.repeat_context,
                        t.repeat_track,
                        t.position_ms.min(u32::MAX as u64) as u32,
                        t.paused,
                    );
                    for queued in t.queue {
                        player::add_to_queue(queued, None);
                    }
                    true
                } else {
                    false
                }
            }
            "play" => {
                let options = &command["options"];
                let skip = &options["skip_to"];
                let pages: Vec<String> = command["context"]["pages"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .flat_map(|p| p["tracks"].as_array().cloned().unwrap_or_default())
                    .filter_map(|t| t["uri"].as_str().map(str::to_string))
                    .filter(|u| super::queue::is_playable_uri(u))
                    .collect();
                let start_track = skip["track_uri"]
                    .as_str()
                    .map(str::to_string)
                    .or_else(|| {
                        skip["track_index"]
                            .as_u64()
                            .and_then(|i| pages.get(i as usize).cloned())
                    })
                    .or_else(|| pages.first().cloned());
                let pos_ms = options["seek_to"].as_u64().unwrap_or(0).min(u32::MAX as u64) as u32;
                let paused = options["initially_paused"].as_bool().unwrap_or(false);
                let overrides = &options["player_options_override"];
                let shuffle = overrides["shuffling_context"].as_bool();
                let repeat_ctx = overrides["repeating_context"].as_bool();
                let repeat_trk = overrides["repeating_track"].as_bool();
                let ctx_uri = command["context"]["uri"].as_str().unwrap_or_default().to_string();

                self.active = true;
                self.active_since = Instant::now();
                self.started_at = now_ms();
                player::set_local_active(true);

                if !pages.is_empty() && ctx_uri.is_empty() {
                    player::load_in_order(
                        start_track.clone().unwrap_or_default(),
                        pages,
                        start_track,
                        shuffle.unwrap_or(false),
                        pos_ms,
                        paused,
                    );
                } else {
                    let effective_ctx = if ctx_uri.is_empty() {
                        start_track.clone().unwrap_or_default()
                    } else {
                        ctx_uri
                    };
                    if effective_ctx.is_empty() {
                        return false;
                    }
                    player::load_context(
                        effective_ctx,
                        start_track,
                        shuffle,
                        repeat_ctx,
                        repeat_trk,
                        pos_ms,
                        paused,
                    );
                }
                true
            }
            "pause" => {
                player::pause();
                true
            }
            "resume" => {
                player::play();
                true
            }
            "seek_to" => {
                let value = command["value"]
                    .as_i64()
                    .or_else(|| command["position"].as_i64())
                    .unwrap_or(0);
                let relative = command["relative"].as_str() == Some("current");
                let target = if relative {
                    (player::heard_position_ms() as i64 + value).max(0)
                } else {
                    value.max(0)
                };
                player::seek_to(target.min(u32::MAX as i64) as u32);
                true
            }
            "skip_next" | "skip_prev" => {
                if let Some(uri) = command["track"]["uri"]
                    .as_str()
                    .filter(|u| super::queue::is_playable_uri(u))
                {
                    player::skip_to(uri);
                } else if endpoint == "skip_next" {
                    player::next();
                } else {
                    player::prev();
                }
                true
            }
            "add_to_queue" => {
                let Some(entry) = parse_queue_item(&command["track"]) else {
                    return false;
                };
                player::add_to_queue(entry.uri, entry.added_by);
                true
            }
            "set_queue" => {
                let tracks: Vec<QueueItem> = command["next_tracks"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(parse_queue_item)
                    .collect();
                player::set_queue(tracks, None);
                true
            }
            "update_context" => true,
            "set_shuffling_context" => {
                if let Some(v) = command["value"].as_bool() {
                    player::set_shuffle(v);
                }
                true
            }
            "set_repeating_context" => {
                if let Some(v) = command["value"].as_bool() {
                    let cur = player::snapshot().queue;
                    player::set_repeat(v, if v { false } else { cur.repeat_track });
                }
                true
            }
            "set_repeating_track" => {
                if let Some(v) = command["value"].as_bool() {
                    let cur = player::snapshot().queue;
                    player::set_repeat(if v { false } else { cur.repeat_context }, v);
                }
                true
            }
            "set_options" => {
                if let Some(s) = command["shuffling_context"].as_bool() {
                    player::set_shuffle(s);
                }
                let rc = command["repeating_context"].as_bool();
                let rt = command["repeating_track"].as_bool();
                if rc.is_some() || rt.is_some() {
                    let cur = player::snapshot().queue;
                    player::set_repeat(
                        rc.unwrap_or(cur.repeat_context),
                        rt.unwrap_or(cur.repeat_track),
                    );
                }
                true
            }
            _ => false,
        }
    }
}

fn encode_provided_track(item: &QueueItem, context: &str) -> Msg {
    let entry = |k: &str, v: &str| Msg::new().string(1, k).string(2, v);
    let mut m = Msg::new()
        .string(1, &item.uri)
        .string(2, &item.uid)
        .msg(3, entry("context_uri", context))
        .msg(3, entry("entity_uri", context));
    if item.is_manual_queue() {
        m = m.msg(3, entry("is_queued", "true"));
    }
    if let Some(by) = item.added_by.as_deref().filter(|s| !s.is_empty()) {
        m = m.msg(3, entry("added_by", by));
    }
    let provider = if item.provider.is_empty() {
        "context"
    } else {
        item.provider.as_str()
    };
    m.string(6, provider)
}

fn parse_queue_item(track: &Value) -> Option<QueueItem> {
    let uri = track["uri"]
        .as_str()
        .filter(|u| super::queue::is_playable_uri(u))?;
    let meta = &track["metadata"];
    let added_by = ["added_by", "added_by_username", "adder", "queued_by"]
        .iter()
        .find_map(|k| meta[*k].as_str().filter(|s| !s.is_empty()))
        .map(str::to_string);
    Some(QueueItem {
        uri: uri.to_string(),
        uid: track["uid"]
            .as_str()
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .unwrap_or_else(super::queue::next_uid),
        provider: track["provider"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or("context")
            .to_string(),
        smart: false,
        added_by,
    })
}

struct TransferPayload {
    track_uri: Option<String>,
    position_ms: u64,
    paused: bool,
    context_uri: Option<String>,
    queue: Vec<String>,
    shuffle: Option<bool>,
    repeat_context: Option<bool>,
    repeat_track: Option<bool>,
}

fn track_uri_from_proto(t: &Fields) -> Option<String> {
    if let Some(uri) = t.string(1).filter(|u| super::queue::is_playable_uri(u)) {
        return Some(uri.to_string());
    }
    let gid = <[u8; 16]>::try_from(t.bytes(3)?).ok()?;
    Some(format!("spotify:track:{}", audio::base62(&gid)))
}

fn parse_transfer(data: &[u8]) -> Option<TransferPayload> {
    let f = Fields::parse(data)?;
    let playback = f.msg(2)?;
    let paused = playback.varint(4).unwrap_or(0) != 0;
    let at = playback.varint(1).unwrap_or(0);
    let mut position = playback.varint(2).unwrap_or(0);
    if !paused && at > 0 {
        position += now_ms().saturating_sub(at);
    }
    let queue = f
        .msg(4)
        .map(|q| {
            q.all_bytes(1)
                .into_iter()
                .filter_map(Fields::parse)
                .filter_map(|t| track_uri_from_proto(&t))
                .collect()
        })
        .unwrap_or_default();
    let opts = f.msg(1);
    Some(TransferPayload {
        track_uri: playback.msg(5).and_then(|t| track_uri_from_proto(&t)),
        position_ms: position,
        paused,
        context_uri: f
            .msg(3)
            .and_then(|s| s.msg(2))
            .and_then(|c| c.string(1))
            .map(str::to_string),
        queue,
        shuffle: opts.as_ref().and_then(|o| o.varint(1)).map(|v| v != 0),
        repeat_context: opts.as_ref().and_then(|o| o.varint(2)).map(|v| v != 0),
        repeat_track: opts.as_ref().and_then(|o| o.varint(3)).map(|v| v != 0),
    })
}

fn header<'a>(v: &'a Value, name: &str) -> Option<&'a str> {
    v["headers"]
        .as_object()?
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(name))
        .and_then(|(_, v)| v.as_str())
}

fn decode_payload(envelope: &Value, raw: &str) -> Option<Vec<u8>> {
    let bytes = base64::engine::general_purpose::STANDARD.decode(raw).ok()?;
    if header(envelope, "Transfer-Encoding")
        .is_some_and(|e| e.eq_ignore_ascii_case("gzip"))
    {
        let mut out = Vec::new();
        flate2::read::MultiGzDecoder::new(bytes.as_slice())
            .take(16 << 20)
            .read_to_end(&mut out)
            .ok()?;
        return Some(out);
    }
    Some(bytes)
}

type WsSocket =
    tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

async fn open_dealer(token: &str) -> Result<(WsSocket, String), String> {
    let endpoints = spclient::endpoints().await.map_err(|e| e.to_string())?;
    let mut last_err = "no dealer hosts".to_string();

    for raw_host in endpoints.dealer.iter().take(3) {
        let host = raw_host.strip_suffix(":443").unwrap_or(raw_host);
        let url = format!("wss://{host}/?access_token={token}");
        let connect_res = tokio::time::timeout(
            Duration::from_secs(10),
            tokio_tungstenite::connect_async(url.as_str()),
        )
        .await;
        let mut socket = match connect_res {
            Ok(Ok((s, _))) => s,
            Ok(Err(e)) => {
                last_err = e.to_string();
                continue;
            }
            Err(_) => {
                last_err = format!("{host} connect timeout");
                continue;
            }
        };

        // Wait for the dealer hello message containing `Spotify-Connection-Id`.
        let hello = tokio::time::timeout(Duration::from_secs(10), async {
            while let Some(frame) = socket.next().await {
                let frame = frame.map_err(|e| e.to_string())?;
                let Message::Text(text) = frame else {
                    continue;
                };
                let Ok(v) = serde_json::from_str::<Value>(&text) else {
                    continue;
                };
                if v["uri"]
                    .as_str()
                    .is_some_and(|u| u.starts_with("hm://pusher/v1/connections/"))
                {
                    if let Some(id) = header(&v, "Spotify-Connection-Id") {
                        return Ok::<String, String>(id.to_string());
                    }
                }
            }
            Err("dealer closed before hello".to_string())
        })
        .await;

        match hello {
            Ok(Ok(conn_id)) => return Ok((socket, conn_id)),
            Ok(Err(e)) => last_err = e,
            Err(_) => last_err = "dealer hello timed out".to_string(),
        }
    }
    Err(last_err)
}

async fn run_loop(poke: Arc<Notify>, reconn: Arc<Notify>) {
    let mut backoff = Duration::from_secs(2);
    loop {
        if !ENABLED.load(Ordering::Relaxed) {
            CONNECTED.store(false, Ordering::SeqCst);
            return;
        }
        let res = run_session(&poke, &reconn).await;
        CONNECTED.store(false, Ordering::SeqCst);
        match res {
            Ok(true) => {
                // Explicit network-change reconnect: reconnect immediately!
                backoff = Duration::from_secs(2);
                continue;
            }
            Ok(false) => {
                backoff = Duration::from_secs(2);
            }
            Err(e) => {
                debug!(
                    "[native connect] dealer ended ({e}); retrying in {}s",
                    backoff.as_secs()
                );
            }
        }
        tokio::select! {
            _ = tokio::time::sleep(backoff) => {}
            _ = reconn.notified() => {
                backoff = Duration::from_secs(2);
                continue;
            }
        }
        backoff = (backoff * 2).min(Duration::from_secs(60));
    }
}

/// Returns `Ok(true)` if interrupted by a network change (immediate reconnect),
/// `Ok(false)` on normal close.
async fn run_session(poke: &Notify, reconn: &Notify) -> Result<bool, String> {
    let bearer = token::bearer().await.map_err(|e| e.to_string())?;
    let (mut socket, connection_id) = match open_dealer(&bearer.token).await {
        Ok(v) => v,
        Err(first_err) => {
            // Try once with a refreshed token in case access_token expired.
            if let Ok(fresh) = token::refresh_bearer().await {
                open_dealer(&fresh.token).await.map_err(|_| first_err)?
            } else {
                return Err(first_err);
            }
        }
    };

    CONN_GEN.fetch_add(1, Ordering::SeqCst);
    CONNECTED.store(true, Ordering::SeqCst);

    let cfg = player::settings();
    let name = if cfg.device_name.trim().is_empty() {
        "Musique".to_string()
    } else {
        cfg.device_name
    };
    let mut device = DeviceState {
        id: token::device_id(),
        name,
        connection_id,
        message_id: 0,
        active: player::is_playing(),
        active_since: Instant::now(),
        last_sender: String::new(),
        last_command: 0,
        started_at: if player::is_playing() { now_ms() } else { 0 },
        session_id: token::random_hex(32),
        playback_id: token::random_hex(32),
        sent: None,
    };

    let initial_snap = player::snapshot();
    device.put_state(&initial_snap, NEW_DEVICE).await;
    info!("[native connect] announced device \"{}\"", device.name);

    let mut ping_interval = tokio::time::interval(PING_EVERY);
    ping_interval.tick().await;
    let mut state_interval = tokio::time::interval(STATE_EVERY);
    let mut awaiting_pong_since: Option<Instant> = None;

    loop {
        if !ENABLED.load(Ordering::Relaxed) {
            let _ = socket.close(None).await;
            return Ok(false);
        }

        // Enforce 15s pong deadline to detect half-open mobile NAT drops!
        if awaiting_pong_since.is_some_and(|t| t.elapsed() >= PONG_TIMEOUT) {
            return Err("dealer pong timeout (half-open mobile socket)".into());
        }

        tokio::select! {
            _ = reconn.notified() => {
                let _ = socket.close(None).await;
                return Ok(true);
            }
            _ = ping_interval.tick() => {
                socket
                    .send(Message::Text(r#"{"type":"ping"}"#.into()))
                    .await
                    .map_err(|e| e.to_string())?;
                if awaiting_pong_since.is_none() {
                    awaiting_pong_since = Some(Instant::now());
                }
            }
            _ = state_interval.tick() => {
                device.publish_if_changed().await;
            }
            _ = poke.notified() => {
                device.publish_if_changed().await;
            }
            frame = socket.next() => {
                let frame = frame.ok_or("dealer closed")?.map_err(|e| e.to_string())?;
                let text = match frame {
                    Message::Text(t) => t.to_string(),
                    Message::Binary(b) => String::from_utf8_lossy(&b).into_owned(),
                    Message::Pong(_) => {
                        awaiting_pong_since = None;
                        continue;
                    }
                    Message::Close(_) => return Ok(false),
                    _ => continue,
                };
                let Ok(v) = serde_json::from_str::<Value>(&text) else {
                    continue;
                };
                match v["type"].as_str() {
                    Some("pong") => {
                        awaiting_pong_since = None;
                    }
                    Some("request") => {
                        let key = v["key"].as_str().unwrap_or_default().to_string();
                        let handled = match v["payload"]["compressed"]
                            .as_str()
                            .and_then(|p| decode_payload(&v, p))
                        {
                            Some(bytes) => match serde_json::from_slice::<Value>(&bytes) {
                                Ok(req) => device.handle_command(&req).await,
                                Err(_) => false,
                            },
                            None => false,
                        };
                        let reply = json!({
                            "type": "reply",
                            "key": key,
                            "payload": { "success": handled },
                        });
                        socket
                            .send(Message::Text(reply.to_string().into()))
                            .await
                            .map_err(|e| e.to_string())?;
                        device.publish_if_changed().await;
                    }
                    Some("message") => {
                        let uri = v["uri"].as_str().unwrap_or_default();
                        let payload = v["payloads"]
                            .as_array()
                            .and_then(|p| p.first())
                            .and_then(|p| p.as_str())
                            .and_then(|p| decode_payload(&v, p));
                        if uri.starts_with("hm://connect-state/v1/cluster") {
                            if let Some(cluster_bytes) = payload
                                .as_deref()
                                .and_then(Fields::parse)
                                .and_then(|u| u.bytes(1))
                            {
                                if let Some(active_id) = remember_cluster(cluster_bytes) {
                                    device.handle_cluster_active(&active_id).await;
                                }
                            }
                        } else if uri.starts_with("hm://connect-state/v1/connect/volume") {
                            if let Some(vol) = payload
                                .as_deref()
                                .and_then(Fields::parse)
                                .and_then(|f| f.varint(1))
                            {
                                player::emit_remote_volume(vol.min(65535) as u16);
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_transfer_state_with_queue_and_options() {
        let gid = audio::gid("4uLU6hMCjMI75M1A2tKUQC").unwrap();
        let data = Msg::new()
            .msg(1, Msg::new().varint(1, 1).varint(2, 0).varint(3, 1))
            .msg(
                2,
                Msg::new()
                    .varint(2, 42_000)
                    .varint(4, 1)
                    .msg(5, Msg::new().bytes(3, &gid)),
            )
            .msg(
                3,
                Msg::new().msg(2, Msg::new().string(1, "spotify:playlist:test")),
            )
            .msg(
                4,
                Msg::new().msg(
                    1,
                    Msg::new().string(1, "spotify:track:0OdUWJ0sBjDrqHygGUXeCF"),
                ),
            )
            .into_vec();
        let parsed = parse_transfer(&data).unwrap();
        assert_eq!(
            parsed.track_uri.as_deref(),
            Some("spotify:track:4uLU6hMCjMI75M1A2tKUQC")
        );
        assert_eq!(parsed.position_ms, 42_000);
        assert!(parsed.paused);
        assert_eq!(parsed.context_uri.as_deref(), Some("spotify:playlist:test"));
        assert_eq!(
            parsed.queue,
            vec!["spotify:track:0OdUWJ0sBjDrqHygGUXeCF".to_string()]
        );
        assert_eq!(parsed.shuffle, Some(true));
        assert_eq!(parsed.repeat_track, Some(true));
    }

    #[test]
    fn encodes_smartphone_put_state_with_queue() {
        let mut dev = DeviceState {
            id: "dev123".into(),
            name: "Musique".into(),
            connection_id: "conn1".into(),
            message_id: 0,
            active: true,
            active_since: Instant::now(),
            last_sender: String::new(),
            last_command: 0,
            started_at: 1000,
            session_id: "sess".into(),
            playback_id: "play".into(),
            sent: None,
        };
        let mut q = super::super::queue::QueueState::new();
        q.load_list(
            "spotify:album:abc".into(),
            vec![
                QueueItem::new("spotify:track:0000000000000000000001", "context"),
                QueueItem::new("spotify:track:0000000000000000000002", "context"),
            ],
            None,
            Some(false),
            Some(false),
            Some(false),
            vec![],
        );
        let snap = LocalPlayerSnapshot {
            track_uri: Some("spotify:track:0000000000000000000001".into()),
            playing: true,
            buffering: false,
            position_ms: 12_345,
            duration_ms: 180_000,
            volume: 65535,
            queue: q.connect_snapshot(),
            is_active: true,
        };
        let raw = dev.encode_put_state(&snap, PLAYER_STATE_CHANGED);
        let f = Fields::parse(&raw).unwrap();
        let dev_msg = f.msg(2).unwrap();
        let info = dev_msg.msg(1).unwrap();
        assert_eq!(info.varint(7), Some(DEVICE_TYPE_SMARTPHONE));
        assert_eq!(info.string(3), Some("Musique"));
        let p = dev_msg.msg(2).unwrap();
        assert_eq!(p.varint(10), Some(12_345));
        assert_eq!(p.varint(11), Some(180_000));
        assert_eq!(p.varint(13), Some(0)); // not paused
        assert_eq!(p.all_bytes(20).len(), 1);
    }

    #[tokio::test]
    async fn current_collection_session_uses_immutable_instance_id() {
        crate::session::init_session_container();
        let session = librespot_core::Session::with_handle(
            Default::default(),
            None,
            tokio::runtime::Handle::current(),
        );
        session.set_username("listener");
        session.set_session_id("transient-playback-id");
        {
            let mut guard = crate::session::SESSION.get().unwrap().write().unwrap();
            *guard = Some(session.clone());
        }

        let got = current_collection_session();
        let expected = crate::collection_session::identity(&session).unwrap();
        assert_eq!(got, expected);
        assert_ne!(got.session_id, "transient-playback-id");

        // Clean up global session slot for other unit tests.
        let mut guard = crate::session::SESSION.get().unwrap().write().unwrap();
        *guard = None;
    }
}
