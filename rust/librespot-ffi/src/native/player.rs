//! Native Spotify playback orchestrator, singleflight preloader, prepared-track
//! cache, gapless/crossfade coordinator, and instant cold-start resume manager.
//!
//! Responsibilities:
//! * Generation-tagged requests (`REQUEST: AtomicU64`): rapid skips, pauses,
//!   or track picks immediately supersede any earlier in-flight load.
//! * Singleflight `IN_FLIGHT` deduplication + 3-track / 10-minute `PREPARED`
//!   cache so skipping to an upcoming track starts instantaneously.
//! * Foreground priority over background preloads.
//! * Zero-network `warm_resume(uri, position_ms)` pre-arming 4 seconds of
//!   decoded PCM into `playout::Ring` while paused so tapping Play outputs sound
//!   in <15 ms.
//! * Accurate `heard_ms` position reporting (never the decoder's 4s-ahead clock).

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use librespot_connect::{UpcomingQueue, UpcomingQueueAction};
use librespot_core::SpotifyUri;
use librespot_playback::player::PlayerEvent;
use tokio::sync::Notify;

use super::audio::{self, OpenedAudio};
use super::playout::{self, PlayoutEngine, PlayoutEvent, QueuedNext};
use super::queue::{self, ConnectQueueSnapshot, QueueItem, QueueState};
use super::remote::RemoteHandle;
use super::spclient::{self, NativeError};
use super::token;
use crate::jni_impl::playback::{
    METHOD_PLAYING_STATUS, METHOD_POSITION_UPDATE, METHOD_REPEAT_CHANGED, METHOD_SHUFFLE_CHANGED,
    METHOD_TRACK_CHANGE, player_cb,
};
use crate::jni_impl::spirc::{
    METHOD_BUFFER_STARTED, METHOD_BUFFER_STOPPED, METHOD_DEVICE_ACTIVE, METHOD_DEVICE_INACTIVE,
    METHOD_DEVICE_VOLUME, buffer_cb, device_cb,
};
use crate::jni_utils::jni_bridge::{BridgeArg, dispatch};

const PREPARED_MAX: usize = 3;
const PREPARED_TTL: Duration = Duration::from_secs(10 * 60);
const PRELOAD_AHEAD: usize = 2;

/// Global request generation bumped on every load/pause/stop/skip/warm_resume.
static REQUEST: AtomicU64 = AtomicU64::new(0);
/// Monotonic tag per decoded track instance inside `playout::Ring`.
static TAG_SEQ: AtomicU64 = AtomicU64::new(1);
/// Number of active foreground loads; background preloads yield while > 0.
static FOREGROUND_LOADS: AtomicUsize = AtomicUsize::new(0);

#[derive(Clone, Debug)]
pub struct PlaybackSettings {
    pub bitrate: u32,
    pub normalisation: bool,
    pub gapless: bool,
    pub crossfade_ms: u32,
    pub device_name: String,
    pub connect_enabled: bool,
}

impl Default for PlaybackSettings {
    fn default() -> Self {
        Self {
            bitrate: 320,
            normalisation: false,
            gapless: true,
            crossfade_ms: 0,
            device_name: "Musique".to_string(),
            connect_enabled: true,
        }
    }
}

struct ActiveTrackInfo {
    tag: u64,
    uri: String,
    handle: Option<RemoteHandle>,
    header_len: u64,
    stream_len: u64,
    duration_ms: u64,
    track_json: Option<String>,
    #[allow(dead_code)]
    from_cache: bool,
}

struct PendingGapless {
    after_tag: u64,
    tag: u64,
    uri: String,
    handle: RemoteHandle,
    header_len: u64,
    stream_len: u64,
    duration_ms: u64,
    track_json: Option<String>,
    from_cache: bool,
}

#[derive(Clone, Debug)]
pub struct LocalPlayerSnapshot {
    pub track_uri: Option<String>,
    pub playing: bool,
    pub buffering: bool,
    pub position_ms: u32,
    pub duration_ms: u64,
    pub volume: u32,
    pub queue: ConnectQueueSnapshot,
    pub is_active: bool,
}

static ENGINE: OnceLock<Arc<PlayoutEngine>> = OnceLock::new();
static QUEUE: OnceLock<Mutex<QueueState>> = OnceLock::new();
static SETTINGS: OnceLock<Mutex<PlaybackSettings>> = OnceLock::new();
static ACTIVE: OnceLock<Mutex<Option<ActiveTrackInfo>>> = OnceLock::new();
static PENDING_GAPLESS: OnceLock<Mutex<Option<PendingGapless>>> = OnceLock::new();
static PREPARED: OnceLock<Mutex<HashMap<String, (Instant, OpenedAudio)>>> = OnceLock::new();
static IN_FLIGHT: OnceLock<Mutex<HashMap<String, Arc<Notify>>>> = OnceLock::new();
static METADATA_CACHE: OnceLock<Mutex<HashMap<String, String>>> = OnceLock::new();

static WANT_PLAYING: AtomicBool = AtomicBool::new(false);
static BUFFERING: AtomicBool = AtomicBool::new(false);
static LOCAL_ACTIVE: AtomicBool = AtomicBool::new(false);
static VOLUME: AtomicU32 = AtomicU32::new(65535);
static POSITION_LOOP_STARTED: AtomicBool = AtomicBool::new(false);
static LAST_RESUME_HIT: AtomicBool = AtomicBool::new(false);

fn queue_lock() -> &'static Mutex<QueueState> {
    QUEUE.get_or_init(|| Mutex::new(QueueState::new()))
}

fn settings_lock() -> &'static Mutex<PlaybackSettings> {
    SETTINGS.get_or_init(|| Mutex::new(PlaybackSettings::default()))
}

fn active_lock() -> &'static Mutex<Option<ActiveTrackInfo>> {
    ACTIVE.get_or_init(|| Mutex::new(None))
}

fn gapless_lock() -> &'static Mutex<Option<PendingGapless>> {
    PENDING_GAPLESS.get_or_init(|| Mutex::new(None))
}

fn prepared_lock() -> &'static Mutex<HashMap<String, (Instant, OpenedAudio)>> {
    PREPARED.get_or_init(|| Mutex::new(HashMap::new()))
}

fn in_flight_lock() -> &'static Mutex<HashMap<String, Arc<Notify>>> {
    IN_FLIGHT.get_or_init(|| Mutex::new(HashMap::new()))
}

fn meta_cache_lock() -> &'static Mutex<HashMap<String, String>> {
    METADATA_CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Ensure the playout engine and periodic position emitter are initialized.
pub fn engine() -> Arc<PlayoutEngine> {
    let eng = ENGINE
        .get_or_init(|| {
            let sink: playout::PcmSink = Arc::new(|pcm, rate, ch| {
                crate::playback::push_pcm_s16(pcm, rate, ch);
            });
            let events: playout::EventCallback = Arc::new(handle_playout_event);
            PlayoutEngine::start(sink, events)
        })
        .clone();

    if !POSITION_LOOP_STARTED.swap(true, Ordering::SeqCst) {
        if let Some(rt) = crate::TOKIO_RUNTIME.get() {
            rt.spawn(position_reporter_loop());
        }
    }
    eng
}

pub fn init() {
    let _ = engine();
}

pub fn claim() -> u64 {
    REQUEST.fetch_add(1, Ordering::SeqCst) + 1
}

pub fn is_current(ticket: u64) -> bool {
    REQUEST.load(Ordering::SeqCst) == ticket
}

fn next_tag() -> u64 {
    TAG_SEQ.fetch_add(1, Ordering::SeqCst)
}

pub fn settings() -> PlaybackSettings {
    settings_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()
}

pub fn update_settings(next: PlaybackSettings) {
    let bitrate_changed = {
        let mut guard = settings_lock().lock().unwrap_or_else(|e| e.into_inner());
        let changed = guard.bitrate != next.bitrate;
        *guard = next.clone();
        changed
    };
    if bitrate_changed {
        clear_prepared();
    }
    super::connect::apply_enabled(next.connect_enabled);
}

pub fn set_connect_enabled(enabled: bool) {
    {
        let mut guard = settings_lock().lock().unwrap_or_else(|e| e.into_inner());
        guard.connect_enabled = enabled;
    }
    super::connect::apply_enabled(enabled);
}

pub fn set_volume(volume: u16) {
    VOLUME.store(volume as u32, Ordering::Relaxed);
    super::connect::poke();
}

pub fn emit_remote_volume(volume: u16) {
    VOLUME.store(volume as u32, Ordering::Relaxed);
    if let Some(cb) = device_cb() {
        dispatch(cb, METHOD_DEVICE_VOLUME, vec![BridgeArg::Int(volume as i32)]);
    }
}

pub fn set_local_active(active: bool) {
    let prev = LOCAL_ACTIVE.swap(active, Ordering::SeqCst);
    if prev != active {
        if let Some(cb) = device_cb() {
            dispatch(
                cb,
                if active {
                    METHOD_DEVICE_ACTIVE
                } else {
                    METHOD_DEVICE_INACTIVE
                },
                vec![],
            );
        }
    }
}

/// Marks this device locally active and unconditionally emits `METHOD_DEVICE_ACTIVE`
/// so late-registered Kotlin listeners or explicit `Spirc.activate()` calls never miss it.
pub fn force_local_active() {
    LOCAL_ACTIVE.store(true, Ordering::SeqCst);
    if let Some(cb) = device_cb() {
        dispatch(cb, METHOD_DEVICE_ACTIVE, vec![]);
    }
}

pub fn is_playing() -> bool {
    WANT_PLAYING.load(Ordering::Relaxed)
}

pub fn is_buffering() -> bool {
    BUFFERING.load(Ordering::Relaxed)
}

pub fn heard_position_ms() -> u64 {
    engine().ring.heard_ms()
}

pub fn is_audio_prepared() -> bool {
    engine().ring.buffered_ms() >= 80
}

pub fn prepared_cache_count() -> usize {
    let mut map = prepared_lock().lock().unwrap_or_else(|e| e.into_inner());
    map.retain(|_, (at, _)| at.elapsed() < PREPARED_TTL);
    map.len()
}

pub fn last_resume_was_cache_hit() -> bool {
    LAST_RESUME_HIT.load(Ordering::Relaxed)
}

pub fn clear_prepared() {
    prepared_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clear();
}

/// Complete local playback snapshot for Connect publishing and `getConnectPlayback`.
pub fn snapshot() -> LocalPlayerSnapshot {
    let eng = engine();
    let active = active_lock().lock().unwrap_or_else(|e| e.into_inner());
    let (track_uri, duration_ms) = match active.as_ref() {
        Some(a) => (Some(a.uri.clone()), a.duration_ms),
        None => (None, 0),
    };
    drop(active);
    let q = queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .connect_snapshot();
    let uri = track_uri.or_else(|| q.current.as_ref().map(|c| c.uri.clone()));
    let pos = eng.ring.heard_ms().min(u32::MAX as u64) as u32;
    let clamped_pos = if duration_ms > 0 {
        pos.min(duration_ms.min(u32::MAX as u64) as u32)
    } else {
        pos
    };
    LocalPlayerSnapshot {
        track_uri: uri,
        playing: WANT_PLAYING.load(Ordering::Relaxed),
        buffering: BUFFERING.load(Ordering::Relaxed),
        position_ms: clamped_pos,
        duration_ms,
        volume: VOLUME.load(Ordering::Relaxed),
        queue: q,
        is_active: LOCAL_ACTIVE.load(Ordering::Relaxed),
    }
}

/// Warm up token, service discovery, and Access Point TCP handshake ahead of time.
pub async fn warmup() {
    let Ok(bearer) = token::bearer().await else {
        return;
    };
    let Ok(endpoints) = spclient::endpoints().await else {
        return;
    };
    super::ap::warm(
        &endpoints.accesspoint,
        &bearer.token,
        &bearer.username,
        &bearer.device_id,
    )
    .await;
}

/// Instant cold-start pre-arming: loads `uri` from offline downloads or on-disk
/// `resume_cache` (zero network wait!), seeks to `position_ms`, and decodes 4
/// full seconds of PCM into `playout::Ring` while paused (`held = true`).
///
/// When the user taps Play, `resume()` wakes the output thread in <1 ms!
pub fn warm_resume(uri: String, position_ms: u32) {
    let uri = audio::canonical_uri(&uri);
    if !queue::is_playable_uri(&uri) {
        return;
    }
    let ticket = claim();
    WANT_PLAYING.store(false, Ordering::SeqCst);
    set_buffering(false);
    set_local_active(true);

    let eng = engine();
    let tag = next_tag();
    eng.ring.set_held(true);
    eng.ring.set_heard(tag, &uri, position_ms as u64);

    // Ensure QueueState knows the current URI even if restore_queue wasn't called yet.
    {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        if q.current.as_ref().is_none_or(|c| c.uri != uri) {
            q.current = Some(QueueItem::new(uri.clone(), "context"));
            q.refresh_revision();
        }
    }

    let Some(rt) = crate::TOKIO_RUNTIME.get() else {
        return;
    };
    rt.spawn(async move {
        let started = Instant::now();
        // Fast path: offline download or rolling resume_cache (ZERO network!)
        let local_opened = tokio::task::spawn_blocking({
            let u = uri.clone();
            move || audio::try_open_downloaded(&u).or_else(|| audio::try_open_resume_cache(&u))
        })
        .await
        .ok()
        .flatten();

        let opened = match local_opened {
            Some(o) => {
                LAST_RESUME_HIT.store(true, Ordering::Relaxed);
                info!(
                    "[native] warm_resume cache HIT for {uri} at {position_ms}ms in {}ms",
                    started.elapsed().as_millis()
                );
                o
            }
            None => {
                LAST_RESUME_HIT.store(false, Ordering::Relaxed);
                // Not on disk yet: quietly open online in the background while paused
                let kbps = settings().bitrate;
                match open_with_retries(&uri, kbps, false, true).await {
                    Ok(o) => {
                        info!(
                            "[native] warm_resume online armed {uri} at {position_ms}ms in {}ms",
                            started.elapsed().as_millis()
                        );
                        o
                    }
                    Err(e) => {
                        debug!("[native] warm_resume deferred for {uri}: {e}");
                        return;
                    }
                }
            }
        };

        if !is_current(ticket) {
            return;
        }
        let still_paused = !WANT_PLAYING.load(Ordering::SeqCst);
        install_opened(ticket, tag, opened, position_ms, still_paused).await;
    });
}

/// Restore full queue from `PlaybackPersistence.kt` on cold startup.
pub fn restore_queue(
    context_uri: String,
    current_uri: String,
    prev_uris: Vec<(String, bool)>,
    next_uris: Vec<(String, bool)>,
    shuffle: bool,
    repeat_context: bool,
    repeat_track: bool,
) {
    {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        q.restore(
            context_uri,
            current_uri,
            prev_uris,
            next_uris,
            shuffle,
            repeat_context,
            repeat_track,
        );
    }
    emit_shuffle(shuffle);
    emit_repeat(repeat_context, repeat_track);
    schedule_preloads();
    super::connect::poke();
}

/// Load a Spotify context URI (playlist, album, artist, show, liked, track)
/// and start playback immediately.
pub fn load_context(
    context_uri: String,
    start_track_uri: Option<String>,
    shuffle: Option<bool>,
    repeat_context: Option<bool>,
    repeat_track: Option<bool>,
    position_ms: u32,
    start_paused: bool,
) {
    let ticket = claim();
    set_local_active(true);
    WANT_PLAYING.store(!start_paused, Ordering::SeqCst);
    set_buffering(!start_paused);
    emit_playing_status(!start_paused);

    let Some(rt) = crate::TOKIO_RUNTIME.get() else {
        return;
    };
    rt.spawn(async move {
        // Optimistic fast start: if caller already told us the exact track URI
        // to play inside a playlist/album, start loading THAT track in parallel
        // with resolving the rest of the context so TTFA doesn't wait for a huge
        // playlist resolution!
        if let Some(ref direct_uri) = start_track_uri.as_deref().filter(|u| queue::is_playable_uri(u)) {
            let direct = audio::canonical_uri(direct_uri);
            let ctx_clone = context_uri.clone();
            let direct_clone = direct.clone();
            // Spawn context resolution in background while we immediately play `direct`!
            tokio::spawn(async move {
                if let Ok(resolved) = queue::resolve_context(&ctx_clone).await {
                    let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
                    // Only merge if this context is still the active context
                    if q.context_uri == ctx_clone {
                        let keep_cur = q.current.as_ref().map(|c| c.uri.clone());
                        if keep_cur.as_deref() == Some(direct_clone.as_str()) {
                            let cur_shuffle = q.shuffle;
                            let cur_rc = q.repeat_context;
                            let cur_rt = q.repeat_track;
                            q.load_list(
                                ctx_clone,
                                resolved.tracks,
                                Some(&direct_clone),
                                Some(cur_shuffle),
                                Some(cur_rc),
                                Some(cur_rt),
                                resolved.next_pages,
                            );
                        }
                    }
                    drop(q);
                    schedule_preloads();
                    super::connect::poke();
                }
            });

            {
                let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
                let cur_s = shuffle.unwrap_or(q.shuffle);
                let cur_rc = repeat_context.unwrap_or(q.repeat_context);
                let cur_rt = repeat_track.unwrap_or(q.repeat_track);
                q.load_list(
                    context_uri.clone(),
                    vec![QueueItem::new(direct.clone(), "context")],
                    Some(&direct),
                    Some(cur_s),
                    Some(cur_rc),
                    Some(cur_rt),
                    vec![],
                );
                emit_shuffle(q.shuffle);
                emit_repeat(q.repeat_context, q.repeat_track);
            }

            play_uri_with_ticket(ticket, direct, position_ms, start_paused).await;
            return;
        }

        // Context without explicit start track (e.g. Shuffle Play on playlist, or single track URI)
        let resolved = match queue::resolve_context(&context_uri).await {
            Ok(r) => r,
            Err(e) => {
                warn!("[native] context resolve failed for {context_uri}: {e}");
                if is_current(ticket) {
                    set_buffering(false);
                    WANT_PLAYING.store(false, Ordering::SeqCst);
                    emit_playing_status(false);
                }
                return;
            }
        };
        if !is_current(ticket) {
            return;
        }

        let first = {
            let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
            let item = q.load_list(
                context_uri,
                resolved.tracks,
                start_track_uri.as_deref(),
                shuffle,
                repeat_context,
                repeat_track,
                resolved.next_pages,
            );
            emit_shuffle(q.shuffle);
            emit_repeat(q.repeat_context, q.repeat_track);
            item
        };

        let Some(first) = first else {
            if is_current(ticket) {
                set_buffering(false);
                WANT_PLAYING.store(false, Ordering::SeqCst);
                emit_playing_status(false);
            }
            return;
        };
        play_uri_with_ticket(ticket, first.uri, position_ms, start_paused).await;
    });
}

/// Play an explicit ordered list of track/episode URIs (used for offline
/// downloads, saved queues, and ordered lists) with zero context network lookup.
pub fn load_in_order(
    context_uri: String,
    uris: Vec<String>,
    start_uri: Option<String>,
    shuffle: bool,
    position_ms: u32,
    start_paused: bool,
) {
    let ticket = claim();
    set_local_active(true);
    let items: Vec<QueueItem> = uris
        .into_iter()
        .filter(|u| queue::is_playable_uri(u))
        .map(|u| QueueItem::new(u, "context"))
        .collect();
    let chosen = {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        let first = q.load_list(
            context_uri,
            items,
            start_uri.as_deref(),
            Some(shuffle),
            None,
            None,
            vec![],
        );
        emit_shuffle(q.shuffle);
        emit_repeat(q.repeat_context, q.repeat_track);
        first
    };
    let Some(first) = chosen else {
        WANT_PLAYING.store(false, Ordering::SeqCst);
        set_buffering(false);
        emit_playing_status(false);
        return;
    };
    WANT_PLAYING.store(!start_paused, Ordering::SeqCst);
    set_buffering(!start_paused);
    emit_playing_status(!start_paused);

    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        rt.spawn(async move {
            play_uri_with_ticket(ticket, first.uri, position_ms, start_paused).await;
        });
    }
}

pub fn add_to_queue(uri: String, added_by: Option<String>) {
    {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        q.add_to_queue(uri, added_by);
    }
    invalidate_pending_gapless();
    schedule_preloads();
    super::connect::poke();
}

pub fn set_queue(tracks: Vec<QueueItem>, playing_uri: Option<String>) {
    let target = {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        q.set_tracks(tracks, playing_uri.as_deref())
    };
    invalidate_pending_gapless();
    if let (Some(_), Some(item)) = (playing_uri, target) {
        let ticket = claim();
        set_local_active(true);
        WANT_PLAYING.store(true, Ordering::SeqCst);
        set_buffering(true);
        emit_playing_status(true);
        if let Some(rt) = crate::TOKIO_RUNTIME.get() {
            rt.spawn(async move {
                play_uri_with_ticket(ticket, item.uri, 0, false).await;
            });
        }
    } else {
        schedule_preloads();
        super::connect::poke();
    }
}

pub fn play() {
    set_local_active(true);
    let eng = engine();

    // Fast path 1: audio is already armed/decoded in Ring (including after warm_resume!).
    let active_uri = active_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .map(|a| a.uri.clone());

    if active_uri.is_some() {
        WANT_PLAYING.store(true, Ordering::SeqCst);
        eng.set_paused(false);
        set_buffering(false);
        emit_playing_status(true);
        super::connect::poke();
        return;
    }

    // Fast path 2: `warm_resume` is still finishing decoding -> flip WANT_PLAYING
    // so `install_opened` starts audio immediately without restarting!
    let cur_uri = queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .current
        .as_ref()
        .map(|c| c.uri.clone());

    if let Some(uri) = cur_uri {
        let pos = eng.ring.heard_ms().min(u32::MAX as u64) as u32;
        WANT_PLAYING.store(true, Ordering::SeqCst);
        emit_playing_status(true);
        if FOREGROUND_LOADS.load(Ordering::Relaxed) == 0 && !is_audio_prepared() {
            let ticket = claim();
            set_buffering(true);
            if let Some(rt) = crate::TOKIO_RUNTIME.get() {
                rt.spawn(async move {
                    play_uri_with_ticket(ticket, uri, pos, false).await;
                });
            }
        } else {
            eng.set_paused(false);
        }
        super::connect::poke();
    }
}

pub fn pause() {
    WANT_PLAYING.store(false, Ordering::SeqCst);
    set_buffering(false);
    engine().set_paused(true);
    emit_playing_status(false);
    super::connect::poke();
}

pub fn play_pause() {
    if is_playing() {
        pause();
    } else {
        play();
    }
}

pub fn stop() {
    claim();
    WANT_PLAYING.store(false, Ordering::SeqCst);
    set_buffering(false);
    engine().stop();
    let prev = active_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .take();
    if let Some(a) = prev {
        report_listen_stopped(a.tag);
    }
    invalidate_pending_gapless();
    emit_playing_status(false);
    super::connect::poke();
}

pub fn seek_to(position_ms: u32) {
    let eng = engine();
    let info = {
        let guard = active_lock().lock().unwrap_or_else(|e| e.into_inner());
        guard.as_ref().map(|a| {
            (
                a.tag,
                a.uri.clone(),
                a.handle.clone(),
                a.header_len,
                a.stream_len,
                a.duration_ms,
                a.track_json.clone(),
            )
        })
    };

    let Some((tag, uri, handle, header_len, stream_len, duration_ms, track_json)) = info else {
        // Seek requested before audio finished opening: update heard_ms so warm_resume/play lands there!
        let cur_uri = queue_lock()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .current
            .as_ref()
            .map(|c| c.uri.clone())
            .unwrap_or_default();
        eng.ring.set_heard(eng.ring.heard_tag(), &cur_uri, position_ms as u64);
        if !cur_uri.is_empty() {
            emit_position(&cur_uri, position_ms as i64, "");
        }
        return;
    };

    let clamped = if duration_ms > 0 {
        (position_ms as u64).min(duration_ms) as u32
    } else {
        position_ms
    };
    invalidate_pending_gapless();
    emit_position(&uri, clamped as i64, track_json.as_deref().unwrap_or(""));

    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        let target_byte = audio::byte_for(header_len, stream_len, duration_ms, clamped);
        rt.spawn(async move {
            if let (Some(h), Some(byte)) = (handle, target_byte) {
                h.prefetch(byte, Duration::from_secs(3)).await;
            }
            engine().seek(tag, &uri, clamped);
            super::connect::poke();
        });
    } else {
        eng.seek(tag, &uri, clamped);
        super::connect::poke();
    }
}

pub fn next() {
    next_inner(false);
}

fn next_inner(auto_advance: bool) {
    let eng = engine();

    // Instant gapless skip fast-path: if the next track is ALREADY decoded into
    // `Ring` right behind the current track, jump straight to its tag with ZERO
    // re-decode!
    if !auto_advance {
        let pending = gapless_lock()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();
        if let Some(p) = pending {
            let expected_next = queue_lock()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .peek_upcoming(1)
                .into_iter()
                .next();
            if expected_next.as_deref() == Some(p.uri.as_str())
                && eng.ring.skip_to_tag(p.tag)
            {
                promote_gapless_to_active(p);
                return;
            }
        }
    }

    let next_item = {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        q.advance_next(auto_advance)
    };
    invalidate_pending_gapless();

    let Some(item) = next_item else {
        if auto_advance {
            // Reached end of queue naturally
            WANT_PLAYING.store(false, Ordering::SeqCst);
            set_buffering(false);
            eng.set_paused(true);
            emit_playing_status(false);
            super::connect::poke();
        }
        return;
    };

    let ticket = claim();
    set_local_active(true);
    let want_play = if auto_advance {
        true
    } else {
        true
    };
    WANT_PLAYING.store(want_play, Ordering::SeqCst);
    set_buffering(true);
    emit_playing_status(want_play);

    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        rt.spawn(async move {
            play_uri_with_ticket(ticket, item.uri, 0, !want_play).await;
        });
    }
}

pub fn prev() {
    // Standard Spotify behavior: >3s into a track restarts it; <=3s steps to previous.
    if heard_position_ms() > 3_000 {
        seek_to(0);
        return;
    }
    let prev_item = {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        q.step_prev()
    };
    let Some(item) = prev_item else {
        seek_to(0);
        return;
    };
    invalidate_pending_gapless();
    let ticket = claim();
    set_local_active(true);
    WANT_PLAYING.store(true, Ordering::SeqCst);
    set_buffering(true);
    emit_playing_status(true);
    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        rt.spawn(async move {
            play_uri_with_ticket(ticket, item.uri, 0, false).await;
        });
    }
}

pub fn skip_to(uri: &str) {
    let target = {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        q.skip_to(uri)
    };
    let uri_to_play = target
        .map(|t| t.uri)
        .unwrap_or_else(|| audio::canonical_uri(uri));
    invalidate_pending_gapless();
    let ticket = claim();
    set_local_active(true);
    WANT_PLAYING.store(true, Ordering::SeqCst);
    set_buffering(true);
    emit_playing_status(true);
    if let Some(rt) = crate::TOKIO_RUNTIME.get() {
        rt.spawn(async move {
            play_uri_with_ticket(ticket, uri_to_play, 0, false).await;
        });
    }
}

pub fn set_shuffle(enabled: bool) {
    {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        q.set_shuffle(enabled);
    }
    invalidate_pending_gapless();
    emit_shuffle(enabled);
    schedule_preloads();
    super::connect::poke();
}

pub fn set_repeat(repeat_context: bool, repeat_track: bool) {
    {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        q.set_repeat(repeat_context, repeat_track);
    }
    invalidate_pending_gapless();
    emit_repeat(repeat_context, repeat_track);
    schedule_preloads();
    super::connect::poke();
}

pub fn prev_tracks_dto() -> Vec<(String, bool)> {
    queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .prev_tracks_dto()
}

pub fn next_tracks_dto() -> Vec<(String, bool)> {
    queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .next_tracks_dto()
}

pub fn upcoming_snapshot() -> UpcomingQueue {
    queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .upcoming_snapshot()
}

pub fn apply_upcoming_action(action: UpcomingQueueAction) -> bool {
    let ok = queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .apply_upcoming_action(action);
    if ok {
        invalidate_pending_gapless();
        schedule_preloads();
        super::connect::poke();
    }
    ok
}

// ---------------------------------------------------------------------------
// Core Loading, Singleflight Preloading & Gapless Handoff
// ---------------------------------------------------------------------------

struct ForegroundGuard;
impl ForegroundGuard {
    fn acquire() -> Self {
        FOREGROUND_LOADS.fetch_add(1, Ordering::SeqCst);
        Self
    }
}
impl Drop for ForegroundGuard {
    fn drop(&mut self) {
        FOREGROUND_LOADS.fetch_sub(1, Ordering::SeqCst);
    }
}

async fn play_uri_with_ticket(ticket: u64, uri: String, position_ms: u32, start_paused: bool) {
    let _fg = ForegroundGuard::acquire();
    let started = Instant::now();
    let uri = audio::canonical_uri(&uri);

    // Pause current sound immediately while we resolve the new track so old
    // audio doesn't keep playing past a skip tap.
    engine().set_paused(true);

    // Emit cached metadata immediately if available so UI updates instantaneously!
    if let Some(cached_json) = get_cached_meta(&uri) {
        emit_track_change(&uri, &cached_json);
    }

    let opened = match acquire_foreground(&uri).await {
        Ok(o) => o,
        Err(e) if e.is_unavailable() => {
            warn!("[native] {uri} unavailable ({e}), auto-skipping");
            if !is_current(ticket) {
                return;
            }
            next_inner(true);
            return;
        }
        Err(e) => {
            error!("[native] failed to load {uri}: {e}");
            if is_current(ticket) {
                set_buffering(false);
                WANT_PLAYING.store(false, Ordering::SeqCst);
                emit_playing_status(false);
            }
            return;
        }
    };

    if !is_current(ticket) {
        debug!("[native] dropping superseded load of {uri}");
        return;
    }

    let tag = next_tag();
    let kbps = opened.kbps;
    let from_cache = opened.from_cache;
    install_opened(ticket, tag, opened, position_ms, start_paused).await;
    if is_current(ticket) {
        info!(
            "[native] {uri} ready in {}ms ({} kbps, cache={from_cache})",
            started.elapsed().as_millis(),
            kbps
        );
    }
}

async fn install_opened(
    ticket: u64,
    tag: u64,
    opened: OpenedAudio,
    position_ms: u32,
    start_paused: bool,
) {
    if !is_current(ticket) {
        return;
    }

    let uri = opened.uri.clone();
    let duration_ms = opened.duration_ms;
    let header_len = opened.header_len;
    let stream_len = opened.input.len();
    let handle = opened.handle.clone();
    let from_cache = opened.from_cache;
    let replay_gain = opened.replay_gain;
    let track_json = opened.track_json.clone().or_else(|| get_cached_meta(&uri));
    if let Some(ref json) = track_json {
        put_cached_meta(&uri, json);
    }

    // Ensure preloaded tracks start mirroring into `resume_cache` once active!
    audio::activate_resume_cache(&opened);

    // Prefetch seek target range before handing to Symphonia.
    if position_ms > 0 {
        if let Some(byte) = audio::byte_for(header_len, stream_len, duration_ms, position_ms) {
            handle.prefetch(byte, Duration::from_secs(4)).await;
        }
    }
    if !is_current(ticket) {
        return;
    }

    let cfg = settings();
    let gain = if cfg.normalisation {
        audio::normalisation_gain(replay_gain)
    } else {
        1.0
    };

    // Report stop of previous active listen and start of new listen.
    let prev = {
        let mut active = active_lock().lock().unwrap_or_else(|e| e.into_inner());
        active.replace(ActiveTrackInfo {
            tag,
            uri: uri.clone(),
            handle: Some(handle),
            header_len,
            stream_len,
            duration_ms,
            track_json: track_json.clone(),
            from_cache,
        })
    };
    if let Some(old) = prev {
        report_listen_stopped(old.tag);
    }
    report_listen_started(tag, &uri, !start_paused);

    let effective_paused = start_paused || !WANT_PLAYING.load(Ordering::SeqCst);
    engine().load(tag, uri.clone(), opened, position_ms, gain, effective_paused);

    // Emit track metadata + position immediately to Kotlin & Connect.
    if let Some(ref json) = track_json {
        emit_track_change(&uri, json);
        emit_position(&uri, position_ms as i64, json);
    } else {
        emit_position(&uri, position_ms as i64, "");
        // Fetch metadata asynchronously if missing (e.g. cold resume without TrackJson)
        let uri_bg = uri.clone();
        tokio::spawn(async move {
            if let Ok(bearer) = token::bearer().await {
                if let Some(json) = audio::fetch_metadata_json(&bearer, &uri_bg).await {
                    put_cached_meta(&uri_bg, &json);
                    let mut active = active_lock().lock().unwrap_or_else(|e| e.into_inner());
                    if let Some(a) = active.as_mut().filter(|a| a.uri == uri_bg) {
                        a.track_json = Some(json.clone());
                        drop(active);
                        emit_track_change(&uri_bg, &json);
                    }
                }
            }
        });
    }

    set_buffering(false);
    emit_playing_status(!effective_paused);
    super::connect::poke();
    schedule_preloads();
    maybe_refill_context_and_autoplay();
}

/// Acquire `OpenedAudio` for foreground playback:
/// 1. `PREPARED` cache hit (instant!).
/// 2. Share an `IN_FLIGHT` background preload if one is already running!
/// 3. Offline downloads -> `resume_cache`.
/// 4. Online resolution with bounded retries + backoff.
async fn acquire_foreground(uri: &str) -> Result<OpenedAudio, NativeError> {
    if let Some(prepared) = take_prepared(uri) {
        debug!("[native] PREPARED cache hit for {uri}");
        return Ok(prepared);
    }

    // Singleflight: if a background preload is already fetching `uri`, wait briefly for it!
    let wait_notify = in_flight_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(uri)
        .cloned();
    if let Some(notify) = wait_notify {
        let _ = tokio::time::timeout(Duration::from_secs(6), notify.notified()).await;
        if let Some(prepared) = take_prepared(uri) {
            debug!("[native] shared in-flight preload for {uri}");
            return Ok(prepared);
        }
    }

    // Offline download or on-disk resume cache
    let local = tokio::task::spawn_blocking({
        let u = uri.to_string();
        move || audio::try_open_downloaded(&u).or_else(|| audio::try_open_resume_cache(&u))
    })
    .await
    .ok()
    .flatten();
    if let Some(o) = local {
        return Ok(o);
    }

    let kbps = settings().bitrate;
    open_with_retries(uri, kbps, true, true).await
}

async fn open_with_retries(
    uri: &str,
    kbps: u32,
    high_priority: bool,
    save_to_resume_cache: bool,
) -> Result<OpenedAudio, NativeError> {
    let mut last_err = NativeError::Network("open failed".into());
    for attempt in 0..3u32 {
        match audio::open_online(uri, kbps, high_priority, save_to_resume_cache).await {
            Ok(opened) => return Ok(opened),
            Err(e) if e.is_unavailable() => return Err(e),
            Err(e) if e.is_transient() && attempt < 2 => {
                warn!(
                    "[native] transient error opening {uri} (attempt {}): {e}",
                    attempt + 1
                );
                last_err = e;
                tokio::time::sleep(Duration::from_millis(300 * (1u64 << attempt))).await;
            }
            Err(e) => return Err(e),
        }
    }
    Err(last_err)
}

fn take_prepared(uri: &str) -> Option<OpenedAudio> {
    let mut map = prepared_lock().lock().unwrap_or_else(|e| e.into_inner());
    map.retain(|_, (at, _)| at.elapsed() < PREPARED_TTL);
    map.remove(uri).map(|(_, o)| o)
}

fn put_prepared(uri: String, opened: OpenedAudio) {
    let mut map = prepared_lock().lock().unwrap_or_else(|e| e.into_inner());
    map.retain(|_, (at, _)| at.elapsed() < PREPARED_TTL);
    if map.len() >= PREPARED_MAX {
        if let Some(oldest) = map
            .iter()
            .min_by_key(|(_, (at, _))| *at)
            .map(|(k, _)| k.clone())
        {
            map.remove(&oldest);
        }
    }
    map.insert(uri, (Instant::now(), opened));
}

/// Schedule speculative background preloading for the next 2 tracks in queue.
pub fn schedule_preloads() {
    let Some(rt) = crate::TOKIO_RUNTIME.get() else {
        return;
    };
    let upcoming = queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .peek_upcoming(PRELOAD_AHEAD);

    for uri in upcoming {
        if audio::is_episode_uri(&uri) {
            continue;
        }
        rt.spawn(preload_one(uri));
    }
}

async fn preload_one(uri: String) {
    let uri = audio::canonical_uri(&uri);
    if audio::gid(&uri).is_none() {
        return;
    }
    // Already prepared?
    {
        let mut map = prepared_lock().lock().unwrap_or_else(|e| e.into_inner());
        map.retain(|_, (at, _)| at.elapsed() < PREPARED_TTL);
        if map.contains_key(&uri) {
            return;
        }
    }
    // Yield to active foreground loads so user skips get 100% bandwidth & AP priority.
    for _ in 0..10 {
        if FOREGROUND_LOADS.load(Ordering::Relaxed) == 0 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(120)).await;
    }

    // Singleflight claim
    let notify = {
        let mut inflight = in_flight_lock().lock().unwrap_or_else(|e| e.into_inner());
        if inflight.contains_key(&uri) {
            return;
        }
        let n = Arc::new(Notify::new());
        inflight.insert(uri.clone(), Arc::clone(&n));
        n
    };

    let kbps = settings().bitrate;
    // Check offline downloads first, else online (low priority)
    let result = match tokio::task::spawn_blocking({
        let u = uri.clone();
        move || audio::try_open_downloaded(&u)
    })
    .await
    .ok()
    .flatten()
    {
        Some(o) => Ok(o),
        None => audio::open_online(&uri, kbps, false, false).await,
    };

    match result {
        Ok(opened) => {
            if let Some(ref json) = opened.track_json {
                put_cached_meta(&uri, json);
            }
            put_prepared(uri.clone(), opened);
            debug!("[native] preloaded {uri}");
        }
        Err(e) => {
            debug!("[native] preload {uri} failed: {e}");
        }
    }

    in_flight_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .remove(&uri);
    notify.notify_waiters();
}

fn invalidate_pending_gapless() {
    *gapless_lock().lock().unwrap_or_else(|e| e.into_inner()) = None;
    engine().clear_next();
}

/// Handle playout events emitted from the decoder / output threads.
fn handle_playout_event(event: PlayoutEvent) {
    match event {
        PlayoutEvent::DecoderNearEnd { tag, .. } => {
            let cfg = settings();
            if !cfg.gapless && cfg.crossfade_ms == 0 {
                return;
            }
            let Some(rt) = crate::TOKIO_RUNTIME.get() else {
                return;
            };
            rt.spawn(prepare_gapless_handoff(tag, cfg));
        }
        PlayoutEvent::HeardTrack {
            tag,
            uri,
            position_ms,
        } => {
            // Did the output thread just cross seamlessly into a gapless successor?
            let promoted = {
                let mut guard = gapless_lock().lock().unwrap_or_else(|e| e.into_inner());
                if guard.as_ref().is_some_and(|p| p.tag == tag) {
                    guard.take()
                } else {
                    None
                }
            };
            if let Some(p) = promoted {
                promote_gapless_to_active(p);
            } else {
                let json = get_cached_meta(&uri).unwrap_or_default();
                emit_position(&uri, position_ms as i64, &json);
            }
        }
        PlayoutEvent::TrackFinished { tag, .. } => {
            let is_active = active_lock()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .as_ref()
                .is_some_and(|a| a.tag == tag);
            if is_active {
                report_listen_finished(tag);
                next_inner(true);
            }
        }
        PlayoutEvent::DecodeError { tag, uri, message } => {
            let is_active = active_lock()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .as_ref()
                .is_some_and(|a| a.tag == tag);
            if is_active {
                warn!("[native] decode error for {uri} ({message}), advancing");
                report_listen_stopped(tag);
                next_inner(true);
            }
        }
    }
}

async fn prepare_gapless_handoff(after_tag: u64, cfg: PlaybackSettings) {
    let next_uri = queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .peek_upcoming(1)
        .into_iter()
        .next();
    let Some(next_uri) = next_uri else {
        return;
    };

    // Already prepared for this exact `after_tag`?
    if gapless_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .is_some_and(|p| p.after_tag == after_tag && p.uri == next_uri)
    {
        return;
    }

    let opened = match acquire_foreground(&next_uri).await {
        Ok(o) => o,
        Err(e) => {
            debug!("[native] gapless handoff open failed for {next_uri}: {e}");
            return;
        }
    };

    // Confirm `after_tag` is still the active track.
    let still_active = active_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .is_some_and(|a| a.tag == after_tag);
    if !still_active {
        put_prepared(next_uri, opened);
        return;
    }

    let tag = next_tag();
    let gain = if cfg.normalisation {
        audio::normalisation_gain(opened.replay_gain)
    } else {
        1.0
    };
    audio::activate_resume_cache(&opened);
    let pending = PendingGapless {
        after_tag,
        tag,
        uri: opened.uri.clone(),
        handle: opened.handle.clone(),
        header_len: opened.header_len,
        stream_len: opened.input.len(),
        duration_ms: opened.duration_ms,
        track_json: opened.track_json.clone(),
        from_cache: opened.from_cache,
    };
    *gapless_lock().lock().unwrap_or_else(|e| e.into_inner()) = Some(pending);
    engine().enqueue_next(QueuedNext {
        after_tag,
        tag,
        uri: next_uri,
        opened,
        gain,
        crossfade_ms: cfg.crossfade_ms,
    });
}

fn promote_gapless_to_active(p: PendingGapless) {
    let old = {
        let mut active = active_lock().lock().unwrap_or_else(|e| e.into_inner());
        active.replace(ActiveTrackInfo {
            tag: p.tag,
            uri: p.uri.clone(),
            handle: Some(p.handle),
            header_len: p.header_len,
            stream_len: p.stream_len,
            duration_ms: p.duration_ms,
            track_json: p.track_json.clone(),
            from_cache: p.from_cache,
        })
    };
    if let Some(old) = old {
        report_listen_finished(old.tag);
    }
    // Advance QueueState in lockstep with the gapless transition.
    {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        if q.peek_upcoming(1).first().map(String::as_str) == Some(p.uri.as_str()) {
            let _ = q.advance_next(true);
        }
    }
    report_listen_started(p.tag, &p.uri, true);
    let json = p
        .track_json
        .or_else(|| get_cached_meta(&p.uri))
        .unwrap_or_default();
    if !json.is_empty() {
        put_cached_meta(&p.uri, &json);
        emit_track_change(&p.uri, &json);
    }
    emit_position(&p.uri, 0, &json);
    schedule_preloads();
    maybe_refill_context_and_autoplay();
    super::connect::poke();
}

fn maybe_refill_context_and_autoplay() {
    let Some(rt) = crate::TOKIO_RUNTIME.get() else {
        return;
    };
    let next_page = {
        let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        if q.needs_next_page() {
            q.pop_next_page_url()
        } else {
            None
        }
    };
    if let Some(page_url) = next_page {
        rt.spawn(async move {
            if let Ok(page) = queue::fetch_context_page(&page_url).await {
                let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
                q.append_page(page.tracks);
                for url in page.next_pages {
                    q.next_page_urls.push_back(url);
                }
            }
        });
        return;
    }

    let autoplay_args = {
        let q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
        if q.needs_autoplay() {
            let ctx = if q.context_uri.is_empty() {
                q.current.as_ref().map(|c| c.uri.clone()).unwrap_or_default()
            } else {
                q.context_uri.clone()
            };
            let recent: Vec<String> = q
                .prev
                .iter()
                .rev()
                .take(4)
                .chain(q.current.iter())
                .map(|t| t.uri.clone())
                .collect();
            Some((ctx, recent))
        } else {
            None
        }
    };
    if let Some((ctx, recent)) = autoplay_args {
        rt.spawn(async move {
            let uris = queue::fetch_autoplay(&ctx, recent).await;
            if !uris.is_empty() {
                let mut q = queue_lock().lock().unwrap_or_else(|e| e.into_inner());
                if q.autoplay_next.is_empty() {
                    q.set_autoplay(uris);
                }
                drop(q);
                schedule_preloads();
                super::connect::poke();
            }
        });
    }
}

/// Emits accurate `heard_ms` position sync ticks every 5 seconds while playing.
/// UI scrubbers and Media3 extrapolate smoothly from AudioTrack's clock in between.
async fn position_reporter_loop() {
    let mut tick = tokio::time::interval(Duration::from_secs(5));
    loop {
        tick.tick().await;
        if !WANT_PLAYING.load(Ordering::Relaxed) {
            continue;
        }
        let eng = engine();
        let pos = eng.ring.heard_ms();
        let uri = eng.ring.heard_uri();
        if uri.is_empty() {
            continue;
        }
        emit_position(&uri, pos as i64, "");
    }
}

// ---------------------------------------------------------------------------
// Metadata Cache, Listening Reports & JNI Callback Helpers
// ---------------------------------------------------------------------------

fn get_cached_meta(uri: &str) -> Option<String> {
    meta_cache_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(uri)
        .cloned()
}

fn put_cached_meta(uri: &str, json: &str) {
    if json.is_empty() {
        return;
    }
    let mut map = meta_cache_lock().lock().unwrap_or_else(|e| e.into_inner());
    if map.len() > 128 {
        map.clear();
    }
    map.insert(uri.to_string(), json.to_string());
}

fn set_buffering(buffering: bool) {
    let prev = BUFFERING.swap(buffering, Ordering::SeqCst);
    if prev != buffering {
        if let Some(cb) = buffer_cb() {
            dispatch(
                cb,
                if buffering {
                    METHOD_BUFFER_STARTED
                } else {
                    METHOD_BUFFER_STOPPED
                },
                vec![],
            );
        }
    }
}

fn emit_track_change(uri: &str, json: &str) {
    if let Some(cb) = player_cb() {
        dispatch(
            cb,
            METHOD_TRACK_CHANGE,
            vec![BridgeArg::Str(uri.to_string()), BridgeArg::Str(json.to_string())],
        );
    }
}

fn emit_position(uri: &str, position_ms: i64, json: &str) {
    if let Some(cb) = player_cb() {
        dispatch(
            cb,
            METHOD_POSITION_UPDATE,
            vec![
                BridgeArg::Str(uri.to_string()),
                BridgeArg::Long(position_ms),
                BridgeArg::Str(json.to_string()),
            ],
        );
    }
}

fn emit_playing_status(playing: bool) {
    if let Some(cb) = player_cb() {
        dispatch(cb, METHOD_PLAYING_STATUS, vec![BridgeArg::Bool(playing)]);
    }
}

fn emit_shuffle(shuffle: bool) {
    if let Some(cb) = player_cb() {
        dispatch(cb, METHOD_SHUFFLE_CHANGED, vec![BridgeArg::Bool(shuffle)]);
    }
}

fn emit_repeat(repeat_context: bool, repeat_track: bool) {
    if let Some(cb) = player_cb() {
        dispatch(
            cb,
            METHOD_REPEAT_CHANGED,
            vec![BridgeArg::Bool(repeat_context), BridgeArg::Bool(repeat_track)],
        );
    }
}

fn report_listen_started(tag: u64, uri: &str, playing: bool) {
    let (Some(tracker), Ok(track_id)) = (crate::listening::tracker(), SpotifyUri::from_uri(uri))
    else {
        return;
    };
    let ctx = queue_lock()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .context_uri
        .clone();
    if !ctx.is_empty() {
        tracker.on_event(&PlayerEvent::SetQueue {
            context_uri: ctx,
            current_track: Some(librespot_playback::player::QueueTrack {
                uri: uri.to_string(),
                provider: String::new(),
            }),
            next_tracks: Vec::new(),
            prev_tracks: Vec::new(),
        });
    }
    if playing {
        tracker.on_event(&PlayerEvent::Playing {
            play_request_id: tag,
            track_id,
            position_ms: 0,
        });
    } else {
        tracker.on_event(&PlayerEvent::Loading {
            play_request_id: tag,
            track_id,
            position_ms: 0,
        });
    }
}

fn report_listen_finished(tag: u64) {
    if let Some(tracker) = crate::listening::tracker() {
        let track_id = SpotifyUri::Track {
            id: librespot_core::SpotifyId::from_raw(&[0u8; 16]).unwrap(),
        };
        tracker.on_event(&PlayerEvent::EndOfTrack {
            play_request_id: tag,
            track_id,
        });
    }
}

fn report_listen_stopped(tag: u64) {
    if let Some(tracker) = crate::listening::tracker() {
        let track_id = SpotifyUri::Track {
            id: librespot_core::SpotifyId::from_raw(&[0u8; 16]).unwrap(),
        };
        tracker.on_event(&PlayerEvent::Stopped {
            play_request_id: tag,
            track_id,
        });
    }
}
