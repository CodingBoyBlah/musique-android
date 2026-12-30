use std::{
    sync::{
        Arc, Mutex, OnceLock, RwLock,
        atomic::{AtomicBool, AtomicU8, AtomicU32, AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};

use librespot_connect::{
    ConnectConfig, LoadContextOptions, LoadRequest, LoadRequestOptions, Options, PlayingTrack,
    RemotePlaybackState, Spirc,
};
use librespot_core::{Session, SpotifyUri, authentication::Credentials, spclient::TransferRequest};
use librespot_playback::{
    config::{AudioFormat, Bitrate, PlayerConfig},
    mixer::{self, MixerConfig},
    player::{Player, PlayerEvent},
};
use once_cell::sync::OnceCell;
use thiserror::Error;
use tokio::sync::mpsc;
use tokio::task::JoinHandle;

use crate::session::with_session;

#[derive(Error, Debug)]
pub enum SpircError {
    #[error("Spirc not initialized")]
    NotInitialized,

    #[error("Spirc not created")]
    NotCreated,

    #[error("Librespot error: {0}")]
    Librespot(#[from] librespot_core::Error),

    #[error("{0}")]
    Other(String),
}

/// Lifecycle of the Connect runtime, mirrored into Kotlin so that callers can
/// tell "not ready yet" apart from "broken".
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SpircState {
    Stopped,
    Starting,
    Ready,
    Rebuilding,
    Failed,
}

impl SpircState {
    fn from_u8(value: u8) -> Self {
        match value {
            1 => Self::Starting,
            2 => Self::Ready,
            3 => Self::Rebuilding,
            4 => Self::Failed,
            _ => Self::Stopped,
        }
    }

    fn as_u8(self) -> u8 {
        match self {
            Self::Stopped => 0,
            Self::Starting => 1,
            Self::Ready => 2,
            Self::Rebuilding => 3,
            Self::Failed => 4,
        }
    }
}

/// `SpircState::Stopped.as_u8()`, usable in a `static` initializer.
const STOPPED: u8 = 0;

static SPIRC_RUNTIME: OnceCell<RwLock<Option<SpircRuntime>>> = OnceCell::new();
static CURRENT_TRACK: OnceCell<Mutex<Option<String>>> = OnceCell::new();
pub static BITRATE: OnceCell<Mutex<Bitrate>> = OnceCell::new();
pub static DEVICE_NAME: OnceCell<Mutex<String>> = OnceCell::new();

pub static NORMALISE_AUDIO: AtomicBool = AtomicBool::new(false);
pub static GAPLESS: AtomicBool = AtomicBool::new(false);
pub static CROSSFADE: AtomicU32 = AtomicU32::new(0);
// One atomic snapshot avoids mixing preferences during a concurrent settings update.
const AUTO_TRANSFER: u8 = 1;
const SMART_TRANSFER: u8 = 2;
static TRANSFER_PREFERENCES: AtomicU8 = AtomicU8::new(AUTO_TRANSFER | SMART_TRANSFER);
/// Smart transfer preserves paused remote sessions by default. Set this to true
/// to permit taking playback from an explicitly paused (never buffering) device.
pub static ALLOW_TRANSFER_FROM_PAUSED_REMOTE: AtomicBool = AtomicBool::new(false);
static CURRENT_CONTEXT: OnceCell<Mutex<Option<CurrentContext>>> = OnceCell::new();
static IS_PLAYING: AtomicBool = AtomicBool::new(false);
static PLAYBACK_INTENT: crate::playback_intent::PlaybackIntent =
    crate::playback_intent::PlaybackIntent::new();
static IS_SHUFFLING: AtomicBool = AtomicBool::new(false);
static REPEAT_MODE: AtomicU8 = AtomicU8::new(RepeatMode::Off as u8);
static LAST_POSITION: AtomicU32 = AtomicU32::new(0);
static IS_DEVICE_ACTIVE: AtomicBool = AtomicBool::new(false);

pub fn set_playback_paused(paused: bool) {
    PLAYBACK_INTENT.set_paused(paused);
}

pub fn is_playing() -> bool {
    crate::native::player::is_playing()
}

static STATE: AtomicU8 = AtomicU8::new(STOPPED);

static RESTART_LOCK: OnceLock<tokio::sync::Mutex<()>> = OnceLock::new();

static RESTART_PENDING: AtomicBool = AtomicBool::new(false);

/// Restart telemetry, surfaced through [`diagnostics`].
///
/// `RESTART_REQUESTS` counts what Kotlin asked for, `REBUILDS` counts what the
/// supervisor actually ran. The gap between them is how much coalescing did,
/// which is the only way to tell a working rebuild apart from a restart loop.
static RESTART_REQUESTS: AtomicU32 = AtomicU32::new(0);
static REBUILDS: AtomicU32 = AtomicU32::new(0);
static LAST_REBUILD_ATTEMPTS: AtomicU32 = AtomicU32::new(0);

/// Incremented for every freshly built Connect runtime. 
static RUNTIME_GENERATION: AtomicU64 = AtomicU64::new(0);

/// Generation of the Connect task currently known to be running, written by
/// the per-runtime watchdog; `0` while none is running. Read by diagnostics.
static CONNECT_TASK_ALIVE: AtomicU64 = AtomicU64::new(0);

/// Longest a playback command may go without producing a player event before
/// the watchdog declares the Connect runtime stuck and rebuilds it.
const COMMAND_ACK_TIMEOUT: Duration = Duration::from_secs(30);

/// How often the per-runtime watchdog checks the Connect task and the pending
/// command marker.
const WATCHDOG_TICK: Duration = Duration::from_secs(5);

/// A playback command that has been handed to the Connect task but has not yet
/// produced the player event proving the runtime is responsive.
struct TrackedCommand {
    generation: u64,
    /// What the command was, for diagnostics and restart reasons.
    label: &'static str,
    armed_at: Instant,
    deadline: Instant,
}

static PENDING_COMMAND: OnceCell<Mutex<Option<TrackedCommand>>> = OnceCell::new();

#[derive(Clone)]
struct CurrentContext {
    uri: String, // Context uri
    options: LoadRequestOptions,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
enum RepeatMode {
    Off = 0,
    All = 1,
    Track = 2,
}

impl RepeatMode {
    fn from_u8(value: u8) -> Self {
        match value {
            1 => Self::All,
            2 => Self::Track,
            _ => Self::Off,
        }
    }

    fn from_states(repeat: bool, repeat_track: bool) -> Self {
        match (repeat, repeat_track) {
            (_, true) => Self::Track,
            (true, false) => Self::All,
            (false, false) => Self::Off,
        }
    }
}

pub fn init_spirc_container() {
    SPIRC_RUNTIME.get_or_init(|| RwLock::new(None));
    CURRENT_TRACK.get_or_init(|| Mutex::new(None));
    CURRENT_CONTEXT.get_or_init(|| Mutex::new(None));
    BITRATE.get_or_init(|| Mutex::new(Bitrate::Bitrate320));
    DEVICE_NAME.get_or_init(|| Mutex::new("Outify".to_string()));
    RESTART_LOCK.get_or_init(|| tokio::sync::Mutex::new(()));
    PENDING_COMMAND.get_or_init(|| Mutex::new(None));
}

/// Publishes a lifecycle transition. Kotlin mirrors this in its own state
/// machine; the native value is the authoritative one for internal decisions.
pub fn set_state(state: SpircState) {
    let previous = STATE.swap(state.as_u8(), Ordering::AcqRel);
    if previous != state.as_u8() {
        debug!(
            "spirc state: {:?} -> {:?}",
            SpircState::from_u8(previous),
            state
        );
    }
}

pub fn set_auto_transfer(enabled: bool) {
    if enabled {
        TRANSFER_PREFERENCES.fetch_or(AUTO_TRANSFER, Ordering::Relaxed);
    } else {
        TRANSFER_PREFERENCES.fetch_and(!AUTO_TRANSFER, Ordering::Relaxed);
    }
}

pub fn set_transfer_preferences(auto: bool, smart: bool) {
    let flags = (if auto { AUTO_TRANSFER } else { 0 }) | (if smart { SMART_TRANSFER } else { 0 });
    TRANSFER_PREFERENCES.store(flags, Ordering::Relaxed);
}

pub struct SpircRuntime {
    spirc: Arc<Spirc>,
    event_task: JoinHandle<()>,
    /// Generation of this build, used by the watchdog and the pending-command
    /// tracker to tell this runtime apart from a superseded one.
    generation: u64,
}

impl SpircRuntime {
    pub async fn new(
        session: &Session,
        credentials: Credentials,
        device_name: String,
        gapless: bool,
        normalisation: bool,
        bitrate: Bitrate,
        crossfade: Duration,
        generation: u64,
    ) -> Result<Self, Box<dyn std::error::Error>> {
        let player_config = PlayerConfig {
            // TODO: Make configurable from app
            position_update_interval: Some(std::time::Duration::from_millis(5_000)),
            crossfade,
            bitrate,
            gapless,
            normalisation,
            ..Default::default()
        };
        let audio_format = AudioFormat::S16;
        let mixer_config = MixerConfig {
            volume_ctrl: librespot_playback::config::VolumeCtrl::Linear,
            ..Default::default()
        };

        let sink_builder =
            librespot_playback::audio_backend::find(None).ok_or("no audio backend available")?;
        let mixer_builder = mixer::find(None).ok_or("no mixer builder available")?;

        let mixer_impl = mixer_builder(mixer_config)?;

        let player = Player::new(
            player_config,
            session.clone(),
            mixer_impl.get_soft_volume(),
            move || sink_builder(None, audio_format),
        );

        let connect_config = ConnectConfig {
            name: device_name,
            // Show up as the phone it is, like the official app, not a speaker.
            device_type: librespot_core::config::DeviceType::Smartphone,
            // Context changes from any source (this app, a transfer, another
            // device driving us) keep the restore point and the play reports'
            // context current.
            emit_set_queue_events: true,
            ..Default::default()
        };

        let (event_tx, event_rx) = mpsc::channel::<PlayerEvent>(64);

        let (spirc, spirc_future) = Spirc::new(
            connect_config,
            session.clone(),
            credentials,
            player,
            mixer_impl,
            Some(event_tx.clone()),
        )
        .await?;

        let spirc = Arc::new(spirc);
        if let Some(tracker) = crate::listening::tracker() {
            tracker.set_session(session.clone(), bitrate);
        }
        // Subscribe before the dealer builder is consumed by spirc_future.
        // This restores current membership only; it never creates a new Jam.
        if let Err(error) = crate::jam_runtime::initialize(session) {
            warn!("cannot start Jam listener: {error}");
        }
        let spirc_task = tokio::spawn(spirc_future);

        // The event receiver belongs to this runtime, including during rebuilds.
        let event_task = tokio::spawn(async move {
            let mut rx = event_rx;
            while let Some(ev) = rx.recv().await {
                handle_event(ev);
            }
            info!("spirc runtime event receiver closed");
        });

        // Supervise the Connect task. 
        spawn_watchdog(Arc::clone(&spirc), spirc_task, generation);

        GAPLESS.store(gapless, Ordering::Relaxed);
        NORMALISE_AUDIO.store(normalisation, Ordering::Relaxed);
        CROSSFADE.store(crossfade.as_millis() as u32, Ordering::Relaxed);

        if let Some(bitrate_mutex) = BITRATE.get()
            && let Ok(mut guard) = bitrate_mutex.lock()
        {
            *guard = bitrate;
        }

        info!(
            "spirc runtime initialized with bitrate {}, gapless {}, normalisation {}",
            bitrate as u32, gapless, normalisation
        );

        Ok(Self { spirc, event_task, generation })
    }

    pub fn play(&self) -> Result<(), librespot_core::Error> {
        if !PLAYBACK_INTENT.can_play() {
            return Ok(());
        }
        self.spirc.play()?;
        self.arm("play");
        Ok(())
    }

    pub fn play_pause(&self) -> Result<(), librespot_core::Error> {
        self.spirc.play_pause()?;
        self.arm("play_pause");
        Ok(())
    }

    pub fn pause(&self) -> Result<(), librespot_core::Error> {
        self.spirc.pause()?;
        // Pausing an already paused/loading runtime need not emit an event.
        // Cancel an outstanding play ack instead of causing a false stall/rebuild.
        clear_command_ack();
        Ok(())
    }

    pub fn next(&self) -> Result<(), librespot_core::Error> {
        self.spirc.next()?;
        self.arm("next");
        Ok(())
    }

    pub fn prev(&self) -> Result<(), librespot_core::Error> {
        self.spirc.prev()?;
        self.arm("prev");
        Ok(())
    }

    pub fn load(
        &self,
        uri: String,
        options: LoadRequestOptions,
    ) -> Result<(), librespot_core::Error> {
        let shuffle = IS_SHUFFLING.load(std::sync::atomic::Ordering::Relaxed);
        let repeat_mode =
            RepeatMode::from_u8(REPEAT_MODE.load(std::sync::atomic::Ordering::Relaxed));

        let repeat = repeat_mode.eq(&RepeatMode::All);
        let repeat_track = repeat_mode.eq(&RepeatMode::Track);

        // An explicit shuffle choice (the Shuffle buttons) wins over the current toggle; repeat
        // always follows the user's saved mode.
        let shuffle = match options.context_options {
            Some(LoadContextOptions::Options(ref requested)) => requested.shuffle,
            _ => shuffle,
        };
        let context_options = LoadContextOptions::Options(Options {
            shuffle,
            repeat,
            repeat_track,
        });

        let modified_options = LoadRequestOptions {
            context_options: Some(context_options),
            start_playing: options.start_playing && PLAYBACK_INTENT.can_play(),
            seek_to: options.seek_to,
            playing_track: options.playing_track,
        };

        let req = LoadRequest::from_context_uri(uri.clone(), modified_options.clone());

        let context = CurrentContext {
            uri,
            options: modified_options,
        };

        if let Some(mutex) = CURRENT_CONTEXT.get() {
            let mut guard = mutex.lock().unwrap();
            *guard = Some(context);
        }

        self.spirc.load(req)
    }

    pub fn add_to_queue(&self, uri: SpotifyUri) -> Result<(), librespot_core::error::Error> {
        self.spirc.add_to_queue(uri)
    }

    pub fn set_queue(
        &self,
        tracks: Vec<SpotifyUri>,
        playing_track: Option<PlayingTrack>,
    ) -> Result<(), librespot_core::Error> {
        self.spirc.set_queue(tracks, playing_track)
    }

    pub fn set_volume(&self, volume: u16) -> Result<(), librespot_core::error::Error> {
        self.spirc.set_volume(volume)
    }

    pub fn activate(&self) -> Result<(), librespot_core::Error> {
        self.spirc.activate()
    }

    pub fn transfer(&self) -> Result<(), librespot_core::Error> {
        info!("transferring session to this device");
        // TODO: Make configurable from Java?
        let options = librespot_core::dealer::protocol::TransferOptions {
            ..Default::default()
        };
        let request = TransferRequest {
            transfer_options: options,
        };
        self.spirc.transfer(Some(request))
    }

    pub fn seek_to(&self, position: u32) -> Result<(), librespot_core::Error> {
        self.spirc.set_position_ms(position)?;
        self.arm("seek_to");
        Ok(())
    }

    /// Records that a command was sent to the Connect task, so the watchdog
    /// can restart the runtime if no resulting player event arrives in time.
    fn arm(&self, label: &'static str) {
        arm_command_ack(self.generation, label);
    }

    pub fn shutdown(&self) {
        self.event_task.abort();
        crate::jni_utils::playback::clear_track();
        let _ = self.spirc.shutdown();
    }

    pub fn shuffle(&self, enabled: bool) -> Result<(), librespot_core::Error> {
        IS_SHUFFLING.store(enabled, std::sync::atomic::Ordering::Relaxed);
        self.spirc.shuffle(enabled)
    }

    /// Skipping to the next track disables the repeating.
    pub fn repeat(&self, repeat: bool, repeat_track: bool) -> Result<(), librespot_core::Error> {
        REPEAT_MODE.store(
            RepeatMode::from_states(repeat, repeat_track) as u8,
            std::sync::atomic::Ordering::Relaxed,
        );
        self.spirc
            .repeat(repeat)
            .and_then(|_| self.spirc.repeat_track(repeat_track))
    }

    pub async fn prev_tracks(
        &self,
    ) -> Result<Vec<(librespot_protocol::player::ProvidedTrack, bool)>, librespot_core::Error> {
        match self.spirc.prev_tracks().await {
            Some(tracks) => Ok(tracks),
            None => self.remote_tracks(false),
        }
    }

    pub async fn next_tracks(
        &self,
    ) -> Result<Vec<(librespot_protocol::player::ProvidedTrack, bool)>, librespot_core::Error> {
        match self.spirc.next_tracks().await {
            Some(tracks) => Ok(tracks),
            None => self.remote_tracks(true),
        }
    }

    /// The queue of whichever device plays when it is not this one, from the Connect cluster,
    /// so Up Next shows the laptop's or the Spotify app's queue like Spotify does.
    fn remote_tracks(
        &self,
        next: bool,
    ) -> Result<Vec<(librespot_protocol::player::ProvidedTrack, bool)>, librespot_core::Error> {
        let roster = self.spirc.current_connect_devices()?;
        if roster.active_device_id.is_empty() || roster.active_device_id == self.spirc.session().device_id() {
            return Err(librespot_core::Error::internal("Spirc task not available"));
        }
        let Some(player) = roster.player_state.as_ref() else {
            return Ok(Vec::new());
        };
        let tracks = if next { &player.next_tracks } else { &player.prev_tracks };
        Ok(tracks
            .iter()
            .filter(|t| t.uri.starts_with("spotify:track:") || t.uri.starts_with("spotify:episode:"))
            .map(|t| (t.clone(), t.provider == "queue"))
            .collect())
    }

    // Build the saved context; only the guarded Connect command may load it.
    fn resume_request(&self, was_playing: bool) -> Option<LoadRequest> {
        let context = match CURRENT_CONTEXT.get() {
            Some(c) => match c.lock().unwrap().clone() {
                Some(c) => c,
                None => return None,
            },
            None => return None,
        };

        // Starting from latest recorded track
        let last_uri = match current_track() {
            Some(l) => l,
            None => {
                // Using the context default
                context.uri.clone()
            }
        };

        let start_playing = PLAYBACK_INTENT.should_resume(
            was_playing,
            context.options.start_playing,
        );
        let seek_to = LAST_POSITION.load(std::sync::atomic::Ordering::Relaxed);
        let shuffle = IS_SHUFFLING.load(std::sync::atomic::Ordering::Relaxed);
        let repeat_mode =
            RepeatMode::from_u8(REPEAT_MODE.load(std::sync::atomic::Ordering::Relaxed));

        let repeat = repeat_mode.eq(&RepeatMode::All);
        let repeat_track = repeat_mode.eq(&RepeatMode::Track);

        let context_options = LoadContextOptions::Options(Options {
            shuffle,
            repeat,
            repeat_track,
        });

        let options = LoadRequestOptions {
            context_options: Some(context_options),
            playing_track: Some(librespot_connect::PlayingTrack::Uri(last_uri)),
            start_playing,
            seek_to,
        };

        Some(LoadRequest::from_context_uri(context.uri.to_string(), options))
    }
}

/// Supervises a Connect task for silent failure.
fn spawn_watchdog(spirc: Arc<Spirc>, spirc_task: JoinHandle<()>, generation: u64) {
    tokio::spawn(async move {
        let mut tick = tokio::time::interval(WATCHDOG_TICK);
        loop {
            tick.tick().await;

            let finished = spirc_task.is_finished();
            let stalled = pending_command_expired(generation);

            // Surface liveness for diagnostics even when nothing needs fixing.
            CONNECT_TASK_ALIVE.store(
                if finished { 0 } else { generation },
                Ordering::Relaxed,
            );

            // An unanswered command is not proof of a stall: Play while already
            // playing, a seek to where the decoder is, or a skip into a track
            // that is still loading all legitimately produce no player event.
            // Ask the task itself; one that still answers is alive, and tearing
            // it down would only cut off the song that is playing.
            if !finished && stalled.is_some() && task_answers(&spirc).await {
                debug!("spirc watchdog: {} went unacknowledged but the task answers", stalled.unwrap_or("command"));
                clear_command_ack();
                continue;
            }

            let reason = if finished {
                Some("spirc task exited unexpectedly")
            } else if stalled.is_some() {
                Some("spirc task stalled")
            } else {
                None
            };
            let Some(reason) = reason else { continue };

            if !is_current_runtime(&spirc, generation) {
                debug!("spirc watchdog: {reason}, but runtime is no longer current");
                return;
            }

            warn!("spirc watchdog: {reason}, requesting restart");
            if let Err(e) = request_restart(reason).await {
                error!("spirc watchdog restart failed: {e}");
            }
            return;
        }
    });
}

/// Whether this device owns playback in the latest cluster snapshot. Reads the
/// cached roster, so it answers even when the Connect task is stuck.
pub fn is_local_active() -> bool {
    with_spirc(|runtime| {
        runtime
            .spirc
            .current_connect_devices()
            .map(|roster| roster.active_device_id == runtime.spirc.session().device_id())
            // a lost session has no roster; a player that was playing was ours
            .unwrap_or_else(|_| is_playing())
    })
    .unwrap_or_else(|_| is_playing())
}

/// Keeps the restore point on whatever context the Connect state is playing,
/// however playback got there. Options from the app's own load are kept when
/// the context is the same one.
fn remember_context_uri(context_uri: &str) {
    if context_uri.is_empty() || !context_uri.starts_with("spotify:") {
        return;
    }
    let Some(mutex) = CURRENT_CONTEXT.get() else { return };
    let Ok(mut guard) = mutex.lock() else { return };
    if guard.as_ref().is_some_and(|c| c.uri == context_uri) {
        return;
    }
    *guard = Some(CurrentContext {
        uri: context_uri.to_owned(),
        options: LoadRequestOptions {
            start_playing: true,
            ..Default::default()
        },
    });
}

/// Whether the Connect task still processes commands, by a round trip through
/// its command queue.
async fn task_answers(spirc: &Spirc) -> bool {
    matches!(
        tokio::time::timeout(Duration::from_secs(5), spirc.next_tracks()).await,
        Ok(Some(_))
    )
}

/// Whether `expected` and its generation identify the runtime currently
/// published in the container.
fn is_current_runtime(expected: &Arc<Spirc>, generation: u64) -> bool {
    with_spirc(|rt| Arc::ptr_eq(&rt.spirc, expected) && rt.generation == generation)
        .unwrap_or(false)
}

fn device_runtime(
    expected: Option<&crate::collection_session::CollectionSession>,
) -> Result<(Arc<Spirc>, u64, crate::collection_session::CollectionSession), librespot_core::Error> {
    if SpircState::from_u8(STATE.load(Ordering::Acquire)) != SpircState::Ready {
        return Err(librespot_core::Error::unavailable("Connect runtime is not ready"));
    }
    let (spirc, generation) = with_spirc(|runtime| (runtime.spirc.clone(), runtime.generation))
        .map_err(librespot_core::Error::unavailable)?;
    let identity = crate::collection_session::identity(spirc.session())?;
    crate::collection_session::ensure_current(&identity)?;
    if expected.is_some_and(|expected| expected != &identity) {
        return Err(librespot_core::Error::unavailable("Playback session was replaced before Connect request"));
    }
    Ok((spirc, generation, identity))
}

pub async fn devices() -> Result<crate::types::responses::DevicesResponse, librespot_core::Error> {
    crate::native::connect::devices_response().await
}

/// A read of the existing native Connect/local state, never a second registration or HTTP request.
pub fn playback_snapshot() -> Result<crate::remote_playback::Snapshot, librespot_core::Error> {
    crate::native::connect::playback_snapshot()
}

pub async fn remote_command(command: crate::remote_playback::Command) -> Result<(), librespot_core::Error> {
    crate::native::connect::send_remote_command(command).await
}

/// Explicit selection is bound to the playback account the device picker displayed.
pub async fn transfer_device(
    device_id: String,
    expected: crate::collection_session::CollectionSession,
) -> Result<(), librespot_core::Error> {
    crate::native::connect::transfer_to_device(device_id, expected).await
}

/// Records that a playback command was handed to the Connect task.
fn arm_command_ack(generation: u64, label: &'static str) {
    let now = Instant::now();
    if let Some(mutex) = PENDING_COMMAND.get() {
        if let Ok(mut guard) = mutex.lock() {
            *guard = Some(TrackedCommand {
                generation,
                label,
                armed_at: now,
                deadline: now + COMMAND_ACK_TIMEOUT,
            });
        }
    }
}

/// Clears the pending-command marker once the runtime proves it is responsive.
fn clear_command_ack() {
    if let Some(mutex) = PENDING_COMMAND.get() {
        if let Ok(mut guard) = mutex.lock() {
            *guard = None;
        }
    }
}

/// The label of the command that has gone unanswered past its deadline for
/// `generation`, if any.
fn pending_command_expired(generation: u64) -> Option<&'static str> {
    let mutex = PENDING_COMMAND.get()?;
    let guard = mutex.lock().ok()?;
    let pending = guard.as_ref()?;
    if pending.generation == generation && Instant::now() >= pending.deadline {
        Some(pending.label)
    } else {
        None
    }
}

// Handles each player event accordingly
fn handle_event(event: PlayerEvent) {
    if crate::offline_player::is_active() {
        if matches!(event, PlayerEvent::Stopped { .. } | PlayerEvent::Paused { .. }) {
            IS_PLAYING.store(false, Ordering::Relaxed);
        }
        return;
    }
    if let Some(tracker) = crate::listening::tracker() {
        tracker.on_event(&event);
    }
    match event {
        PlayerEvent::Playing {
            play_request_id: _,
            ref track_id,
            position_ms,
        } => {
            clear_command_ack();
            notify_buffer_state("stopped");
            if !PLAYBACK_INTENT.can_play() {
                // Commands queued before a pause (or a transfer during rebuild) can
                // still emit Playing. Stop the decoder as well as Android output.
                let _ = with_spirc(|runtime| runtime.spirc.pause());
                crate::jni_utils::playback::on_player_status(false);
                return;
            }
            IS_PLAYING.store(true, std::sync::atomic::Ordering::Relaxed);
            LAST_POSITION.store(position_ms, std::sync::atomic::Ordering::Relaxed);

            update_current_track(track_id.clone());

            crate::jni_utils::playback::on_player_position_update(position_ms, track_id.clone());
            crate::jni_utils::playback::on_player_status(true);
        }

        PlayerEvent::TrackChanged { audio_item } => {
            clear_command_ack();
            if current_track().as_deref() != Some(audio_item.track_id.to_uri().as_str()) {
                LAST_POSITION.store(0, Ordering::Relaxed);
                update_current_track(audio_item.track_id.clone());
            }
            crate::jni_utils::playback::on_player_track_update(audio_item.track_id.clone());
        }

        PlayerEvent::Paused {
            play_request_id: _,
            ref track_id,
            position_ms,
        } => {
            clear_command_ack();
            IS_PLAYING.store(false, std::sync::atomic::Ordering::Relaxed);
            LAST_POSITION.store(position_ms, std::sync::atomic::Ordering::Relaxed);
            notify_buffer_state("stopped");

            update_current_track(track_id.clone());

            crate::jni_utils::playback::on_player_position_update(position_ms, track_id.clone());
            crate::jni_utils::playback::on_player_status(false);
        }

        PlayerEvent::Seeked {
            play_request_id: _,
            track_id,
            position_ms,
        } => {
            clear_command_ack();
            LAST_POSITION.store(position_ms, std::sync::atomic::Ordering::Relaxed);

            update_current_track(track_id.clone());
            crate::jni_utils::playback::on_player_position_update(position_ms, track_id.clone());
        }

        PlayerEvent::PositionChanged {
            play_request_id: _,
            track_id,
            position_ms,
        } => {
            clear_command_ack();
            LAST_POSITION.store(position_ms, std::sync::atomic::Ordering::Relaxed);

            update_current_track(track_id.clone());
            crate::jni_utils::playback::on_player_position_update(position_ms, track_id.clone());
        }
        PlayerEvent::Stopped { .. } => {
            clear_command_ack();
            IS_PLAYING.store(false, Ordering::Relaxed);
            notify_buffer_state("stopped");
            crate::jni_utils::playback::on_player_status(false);
            if let Some(uri) = current_track() {
                crate::jni_impl::downloads::offline_event("stream_stopped", &uri, LAST_POSITION.load(Ordering::Relaxed));
            }
        }
        PlayerEvent::EndOfTrack { track_id, .. } => {
            crate::jni_impl::downloads::offline_event("stream_end", &track_id.to_uri(), 0);
        }
        PlayerEvent::Unavailable { track_id, .. } => {
            crate::jni_impl::downloads::offline_event("stream_unavailable", &track_id.to_uri(), 0);
        }
        PlayerEvent::TimeToPreloadNextTrack {
            play_request_id: _,
            track_id,
        } => {
            info!("preloading track {track_id}");
            crate::jni_impl::downloads::offline_event("stream_preload", &track_id.to_uri(), 0);
        }
        PlayerEvent::SetQueue { context_uri, current_track, next_tracks, .. } => {
            remember_context_uri(&context_uri);
            let queue = serde_json::json!({
                "context": context_uri,
                "current": current_track.map(|track| track.uri),
                "next": next_tracks.into_iter().map(|track| track.uri).collect::<Vec<_>>(),
            });
            crate::jni_impl::downloads::offline_event("stream_queue", &queue.to_string(), 0);
        }
        PlayerEvent::AddedToQueue { track_id } => {
            info!("track queued: {track_id}");
        }
        PlayerEvent::BufferStart {} => {
            info!("buffering started");
            notify_buffer_state("started");
        }
        PlayerEvent::BufferStop {} => {
            notify_buffer_state("stopped");
        }
        PlayerEvent::SessionClientChanged {
            client_id,
            client_name,
            client_brand_name,
            client_model_name,
        } => {
            info!(
                "Session client changed: {} ({}) from {} {}",
                client_id, client_name, client_brand_name, client_model_name
            );

            let session = match with_session(|s| s.clone()) {
                Ok(s) => s,
                Err(_) => {
                    error!("session not available for device state check");
                    return;
                }
            };

            let our_device_id = session.device_id();
            let is_now_active = client_id == our_device_id || client_brand_name.is_empty();

            IS_DEVICE_ACTIVE.store(is_now_active, std::sync::atomic::Ordering::Relaxed);
            notify_device_state(is_now_active);
        }

        PlayerEvent::SessionConnected {
            connection_id: _,
            user_name: _,
        } => {
            notify_device_state(true);
        }
        PlayerEvent::SessionDisconnected {
            connection_id: _,
            user_name: _,
        } => {
            notify_device_state(false);
        }
        PlayerEvent::VolumeChanged { volume } => {
            notify_device_volume(volume);
        }
        PlayerEvent::ShuffleChanged { shuffle } => {
            IS_SHUFFLING.store(shuffle, Ordering::Relaxed);
            crate::jni_utils::playback::on_shuffle_changed(shuffle);
        }
        PlayerEvent::RepeatChanged { context, track } => {
            REPEAT_MODE.store(
                RepeatMode::from_states(context, track) as u8,
                Ordering::Relaxed,
            );
            crate::jni_utils::playback::on_repeat_changed(context, track);
        }
        _ => {
            // Not yet implemented
        }
    }
}

fn update_current_track(uri: SpotifyUri) {
    if let Some(mutex) = CURRENT_TRACK.get() {
        let mut guard = mutex.lock().unwrap();
        *guard = Some(uri.to_string());
    }
}

/// Playback-affecting settings currently applied to the runtime.
struct RuntimeSettings {
    device_name: String,
    gapless: bool,
    normalisation: bool,
    bitrate: Bitrate,
    crossfade: Duration,
}

fn current_settings() -> RuntimeSettings {
    let bitrate = BITRATE
        .get()
        .and_then(|m| m.lock().ok())
        .map(|b| *b)
        .unwrap_or(Bitrate::Bitrate320);

    RuntimeSettings {
        device_name: DEVICE_NAME
            .get()
            .and_then(|m| m.lock().ok())
            .map(|n| n.clone())
            .unwrap_or_else(|| "Outify".to_string()),
        gapless: GAPLESS.load(Ordering::Relaxed),
        normalisation: NORMALISE_AUDIO.load(Ordering::Relaxed),
        bitrate,
        crossfade: Duration::from_millis(CROSSFADE.load(Ordering::Relaxed) as u64),
    }
}

/// Records the requested playback settings so [`start_runtime`] can apply them.
pub fn store_settings(
    device_name: String,
    gapless: bool,
    normalisation: bool,
    bitrate: Bitrate,
    crossfade: Duration,
) {
    GAPLESS.store(gapless, Ordering::Relaxed);
    NORMALISE_AUDIO.store(normalisation, Ordering::Relaxed);
    CROSSFADE.store(crossfade.as_millis() as u32, Ordering::Relaxed);

    if let Some(m) = BITRATE.get()
        && let Ok(mut guard) = m.lock()
    {
        *guard = bitrate;
    }
    if let Some(m) = DEVICE_NAME.get()
        && let Ok(mut guard) = m.lock()
    {
        *guard = device_name;
    }
}

fn bitrate_to_kbps(b: Bitrate) -> u32 {
    match b {
        Bitrate::Bitrate96 => 96,
        Bitrate::Bitrate160 => 160,
        Bitrate::Bitrate320 => 320,
    }
}

static CATALOG_CONNECT_LOCK: OnceLock<tokio::sync::Mutex<()>> = OnceLock::new();

/// Connects and authenticates the background catalog `librespot-core::Session`
/// (Home, Search, Library, Collection deltas, Jam, Downloads, listening history)
/// with bounded retries and automatic fallback to `native::token::bearer()` so
/// an expired `auth_type = 3` `credentials.json` or cold mobile wake-up never
/// strands the catalog in an unauthenticated state.
pub async fn connect_catalog_session_with_retries(notify_on_connect: bool) -> Result<(), String> {
    let _guard = CATALOG_CONNECT_LOCK
        .get_or_init(|| tokio::sync::Mutex::new(()))
        .lock()
        .await;

    if crate::session::is_authenticated() {
        return Ok(());
    }

    let settings = current_settings();
    let delays_ms = [0u64, 500, 1_000, 2_000, 4_000, 6_000];
    let mut last_err = "no Spotify credentials available".to_string();

    for (attempt, delay_ms) in delays_ms.iter().enumerate() {
        if *delay_ms > 0 {
            tokio::time::sleep(Duration::from_millis(*delay_ms)).await;
        }

        if crate::session::is_authenticated() {
            return Ok(());
        }

        if !crate::native::token::has_credentials() {
            return Err("no cached credentials".to_string());
        }

        // Ensure we have a valid, non-invalidated Session instance before connecting.
        let need_init = match with_session(|s| s.is_invalid()) {
            Ok(invalid) => invalid,
            Err(_) => true,
        };
        if need_init {
            if let Err(e) = crate::session::initialize_session().await {
                last_err = format!("session init failed: {e}");
                warn!("catalog session init attempt {} failed: {e}", attempt + 1);
                continue;
            }
        }

        let Ok(session) = with_session(|s| s.clone()) else {
            last_err = "session unavailable".to_string();
            continue;
        };

        // On the first attempt try cached credentials.json; if absent or refused
        // (e.g. expired auth_type=3 token), fall back immediately to our native
        // OAuth PKCE bearer (which auto-refreshes via refresh_token!) and cache=true
        // so librespot upgrades credentials.json to reusable auth_type=1.
        let mut connected = false;
        if attempt == 0 {
            if let Some(cred) = session.cache().and_then(|c| c.credentials()) {
                match session.connect(cred, true).await {
                    Ok(()) => connected = true,
                    Err(e) => {
                        warn!("catalog session cached credentials connect failed: {e}");
                        last_err = e.to_string();
                    }
                }
            }
        }

        if !connected {
            let bearer_res = if attempt == 0 {
                crate::native::token::bearer().await
            } else {
                match crate::native::token::refresh_bearer().await {
                    Ok(b) => Ok(b),
                    Err(_) => crate::native::token::bearer().await,
                }
            };
            let bearer = match bearer_res {
                Ok(b) => b,
                Err(e) => {
                    last_err = format!("native bearer unavailable: {e}");
                    warn!("catalog session bearer fetch attempt {} failed: {e}", attempt + 1);
                    continue;
                }
            };

            // If the earlier cached-credential connect invalidated `session`, mint a fresh one.
            let fresh_session = if session.is_invalid() {
                if let Err(e) = crate::session::initialize_session().await {
                    last_err = format!("session re-init failed: {e}");
                    continue;
                }
                match with_session(|s| s.clone()) {
                    Ok(s) => s,
                    Err(e) => {
                        last_err = e.to_string();
                        continue;
                    }
                }
            } else {
                session
            };

            let cred = Credentials::with_access_token(&bearer.token);
            match fresh_session.connect(cred, true).await {
                Ok(()) => {
                    finalize_catalog_session(&fresh_session, settings.bitrate, notify_on_connect).await;
                    return Ok(());
                }
                Err(e) => {
                    last_err = e.to_string();
                    warn!(
                        "catalog session bearer connect attempt {} failed: {e}",
                        attempt + 1
                    );
                    continue;
                }
            }
        } else {
            finalize_catalog_session(&session, settings.bitrate, notify_on_connect).await;
            return Ok(());
        }
    }

    error!("catalog session connect exhausted retries: {last_err}");
    Err(last_err)
}

async fn finalize_catalog_session(session: &Session, bitrate: Bitrate, notify_on_connect: bool) {
    if let Some(tracker) = crate::listening::tracker() {
        tracker.set_session(session.clone(), bitrate);
    }
    if let Err(e) = crate::jam_runtime::initialize(session) {
        warn!("cannot start Jam listener: {e}");
    }
    // Start passive dealer ONLY for collection deltas & Jam updates (no Spirc!).
    if let Err(e) = session.dealer().start().await {
        warn!("catalog dealer start failed: {e}");
    }
    let username = session.username();
    if !username.is_empty() && username != "UNKNOWN" {
        crate::native::token::note_username(&username).await;
        let _ = crate::downloads::set_account(Some(&username));
    }
    info!("catalog session connected and authenticated (user={username})");
    if notify_on_connect {
        // Wake CollectionSyncCoordinator, UserProfileCache, and ConnectPlaybackMonitor immediately!
        crate::session::notify_restarted();
    }
}

/// Connects the non-playback catalog `librespot-core::Session` in the background
/// for Home, Search, Library, Collection deltas, Jam, Downloads, and listening
/// history — WITHOUT launching `librespot-connect::Spirc` or `librespot-playback::Player`.
pub fn connect_catalog_session_background() {
    let Some(rt) = crate::TOKIO_RUNTIME.get() else {
        return;
    };
    rt.spawn(async {
        if !crate::native::token::has_credentials() {
            debug!("catalog session: no cached credentials yet");
            return;
        }
        if let Err(e) = connect_catalog_session_with_retries(true).await {
            warn!("catalog session background connect deferred (native playback unaffected): {e}");
        }
    });
}

/// Called immediately after OAuth PKCE code exchange succeeds so the catalog
/// session, native AP, and Spotify Connect dealer come online right away.
pub fn on_oauth_login_succeeded() {
    let Some(rt) = crate::TOKIO_RUNTIME.get() else {
        return;
    };
    rt.spawn(async {
        crate::native::ap::reset().await;
        crate::native::connect::apply_enabled(crate::native::connect::is_enabled());
        crate::native::connect::reconnect_on_network_change();
        let _ = crate::session::rebuild_all("login").await;
        crate::native::player::warmup().await;
    });
}

/// Starts the dedicated native Spotify playback engine immediately and connects
/// the catalog `Session` asynchronously in the background.
pub async fn start_runtime() -> Result<(), SpircError> {
    let settings = current_settings();
    let _ = RUNTIME_GENERATION.fetch_add(1, Ordering::Relaxed);

    let connect_enabled = crate::native::connect::is_enabled();
    crate::native::start(crate::native::player::PlaybackSettings {
        bitrate: bitrate_to_kbps(settings.bitrate),
        normalisation: settings.normalisation,
        gapless: settings.gapless,
        crossfade_ms: settings.crossfade.as_millis().min(u32::MAX as u128) as u32,
        device_name: settings.device_name,
        connect_enabled,
    });

    connect_catalog_session_background();
    set_state(SpircState::Ready);
    info!("native Spotify playback engine initialized");
    Ok(())
}

/// Tears the Connect runtime down without touching the core session.
pub fn teardown_runtime(reason: &str) {
    crate::jam_runtime::stop();
    let lock = SPIRC_RUNTIME.get_or_init(|| RwLock::new(None));

    let taken = match lock.write() {
        Ok(mut guard) => guard.take(),
        Err(_) => {
            error!("spirc lock poisoned, cannot tear down runtime");
            return;
        }
    };

    if let Some(runtime) = taken {
        info!("tearing down spirc runtime ({reason})");
        clear_command_ack();
        runtime.shutdown();
    }
}

/// Applies updated playback settings live to the native engine without
/// interrupting local playback; refreshes network pools and reconnects the
/// catalog `Session` on login/retry/recovery or whenever unauthenticated.
pub async fn request_restart(reason: &str) -> Result<(), String> {
    RESTART_REQUESTS.fetch_add(1, Ordering::Relaxed);
    let settings = current_settings();
    let connect_enabled = crate::native::connect::is_enabled();
    crate::native::player::update_settings(crate::native::player::PlaybackSettings {
        bitrate: bitrate_to_kbps(settings.bitrate),
        normalisation: settings.normalisation,
        gapless: settings.gapless,
        crossfade_ms: settings.crossfade.as_millis().min(u32::MAX as u128) as u32,
        device_name: settings.device_name,
        connect_enabled,
    });

    let is_login_or_manual = reason.contains("login")
        || reason.contains("requested")
        || reason.contains("retry")
        || reason.contains("recovery");
    let is_network_or_session =
        reason.contains("network") || reason.contains("reconnect") || reason.contains("session");

    if is_network_or_session {
        crate::native::on_network_changed();
    } else if is_login_or_manual {
        crate::native::ap::reset().await;
        crate::native::connect::apply_enabled(connect_enabled);
        crate::native::connect::reconnect_on_network_change();
    }

    if crate::native::token::has_credentials()
        && (!crate::session::is_authenticated() || reason.contains("login") || is_network_or_session)
    {
        REBUILDS.fetch_add(1, Ordering::Relaxed);
        let _ = crate::session::rebuild_all(reason).await;
    }

    if is_login_or_manual {
        crate::native::player::warmup().await;
    }

    set_state(SpircState::Ready);
    Ok(())
}

/// Snapshot of the native playback engine diagnostics, for the debug screen.
pub fn diagnostics() -> Vec<(&'static str, String)> {
    let state = SpircState::from_u8(STATE.load(Ordering::Acquire));
    let requests = RESTART_REQUESTS.load(Ordering::Relaxed);
    let rebuilds = REBUILDS.load(Ordering::Relaxed);
    let coalesced = requests.saturating_sub(rebuilds);
    let cfg = crate::native::player::settings();

    let mut rows = vec![
        ("state", format!("{state:?}")),
        ("session", presence(crate::session::session_present())),
        ("runtime", presence(runtime_present())),
        ("task alive", task_alive().to_string()),
        ("command ack", command_ack_diagnostics()),
        (
            "username",
            crate::native::token::cached_username().unwrap_or_else(|| "unavailable".to_string()),
        ),
        (
            "restart pending",
            RESTART_PENDING.load(Ordering::Relaxed).to_string(),
        ),
        ("restart requests", requests.to_string()),
        ("rebuilds", rebuilds.to_string()),
        ("coalesced requests", coalesced.to_string()),
        (
            "last rebuild attempts",
            LAST_REBUILD_ATTEMPTS.load(Ordering::Relaxed).to_string(),
        ),
        ("applied gapless", cfg.gapless.to_string()),
        ("applied bitrate", cfg.bitrate.to_string()),
    ];
    rows.extend(crate::native::diagnostics());
    rows
}

fn presence(present: bool) -> String {
    if present {
        "present".to_string()
    } else {
        "absent".to_string()
    }
}

fn runtime_present() -> bool {
    SPIRC_RUNTIME
        .get()
        .and_then(|c| c.read().ok())
        .map(|guard| guard.is_some())
        .unwrap_or(false)
}

/// Whether the Connect task of the current build is still running.
fn task_alive() -> bool {
    let generation = RUNTIME_GENERATION.load(Ordering::Relaxed);
    generation != 0 && CONNECT_TASK_ALIVE.load(Ordering::Relaxed) == generation
}

/// Human-readable state of the pending-command tracker, for the debug screen.
fn command_ack_diagnostics() -> String {
    match PENDING_COMMAND.get().and_then(|m| m.lock().ok()) {
        Some(guard) => match guard.as_ref() {
            Some(p) => format!("{} pending for {}s", p.label, p.armed_at.elapsed().as_secs()),
            None => "none".to_string(),
        },
        None => "unavailable".to_string(),
    }
}

/// Shared decision for native reconnects. Futures stay lazy when checks are disabled.
async fn automatic_transfer_allowed(
    auto: bool,
    smart: bool,
    resuming_own: bool,
    in_jam: impl Future<Output = Result<bool, String>>,
    remote_active: impl Future<Output = Result<bool, String>>,
) -> Result<bool, String> {
    if !auto {
        return Ok(false);
    }
    if !smart {
        return Ok(true);
    }
    if in_jam.await? {
        return Ok(false);
    }
    // Registration may still be in flight during a rebuild. The queued
    // transfer checks live ownership once the device has registered.
    Ok(resuming_own || !remote_active.await?)
}

/// Shared native path for cold startup, reconnects, and explicit smart transfer.
/// Manual device selection continues to use the unconditional transfer command.
pub async fn automatic_transfer(force_smart: bool, restore: Option<bool>) -> Result<bool, String> {
    if crate::offline_player::is_active() {
        return Ok(false);
    }
    transfer_with_policy(force_smart, false, restore).await
}

/// `resuming_own`: this device owned playback before a rebuild, so taking it
/// back is a resume, not an automatic takeover, and the auto-transfer setting
/// does not apply. The smart check still does: if another device started
/// playing meanwhile, it keeps it.
async fn transfer_with_policy(force_smart: bool, resuming_own: bool, restore: Option<bool>) -> Result<bool, String> {
    tokio::time::timeout(Duration::from_secs(30), async {
        let flags = TRANSFER_PREFERENCES.load(Ordering::Relaxed);
        let smart = force_smart || resuming_own || flags & SMART_TRANSFER != 0;
        let (spirc, generation, resume) = with_spirc(|runtime| {
            (
                runtime.spirc.clone(),
                runtime.generation,
                restore.and_then(|playing| runtime.resume_request(playing)),
            )
        })
        .map_err(|error| error.to_string())?;
        let allowed = automatic_transfer_allowed(
            force_smart || resuming_own || flags & AUTO_TRANSFER != 0,
            smart,
            resuming_own,
            async {
                crate::jam_runtime::request(crate::jam_runtime::Operation::Current)
                    .await
                    .map(|jam| jam.is_some())
            },
            async {
                let state = spirc
                    .remote_playback_state()
                    .await
                    .map_err(|error| error.to_string())?;
                Ok(!state.allows_transfer(ALLOW_TRANSFER_FROM_PAUSED_REMOTE.load(Ordering::Relaxed)))
            },
        )
        .await?;
        if !allowed {
            return Ok(false);
        }

        let expected = spirc.clone();
        spirc
            .transfer_if(resume, false, move |state| {
                if resuming_own {
                    info!(target: "PlaybackTrace", "reconnect transfer remote_state={state:?}");
                }
                // Recheck at command execution, not just before awaiting HTTP/Connect.
                // An old decision cannot affect a rebuilt runtime or newer settings.
                TRANSFER_PREFERENCES.load(Ordering::Relaxed) == flags
                    && is_current_runtime(&expected, generation)
                    && (!smart
                        || (!crate::jam_runtime::has_jam()
                            && state.allows_transfer(
                                ALLOW_TRANSFER_FROM_PAUSED_REMOTE.load(Ordering::Relaxed),
                            )))
            })
            .await
            .map_err(|error| error.to_string())
    })
    .await
    .map_err(|_| "Automatic transfer timed out".to_string())?
}

/// Re-establishes playback using exactly the same safety policy as cold startup.
pub async fn reestablish_after_restart(was_playing: bool, was_active: bool) {
    // Only take back what was ours. A rebuild while another device plays
    // must never pull playback over to the phone.
    if !was_active || crate::offline_player::is_active() {
        info!("not resuming after restart: this device was not the active one");
        return;
    }
    match transfer_with_policy(false, true, Some(was_playing)).await {
        Ok(true) => info!("restored playback after restart"),
        Ok(false) => info!(
            "skipping automatic transfer: disabled, in a Jam, or remote playback is protected"
        ),
        Err(error) => warn!("skipping automatic transfer: {error}"),
    }
}

/// Prepare a paused Connect decoder while the offline decoder still owns audio output.
pub async fn prepare_offline_return(context: String, uri: String, position: u32) -> Result<bool, librespot_core::Error> {
    let (spirc, generation, _) = device_runtime(None)?;
    let mut events = spirc.events.subscribe();
    let repeat = RepeatMode::from_u8(REPEAT_MODE.load(Ordering::Relaxed));
    let options = LoadRequestOptions {
        context_options: Some(LoadContextOptions::Options(Options {
            shuffle: IS_SHUFFLING.load(Ordering::Relaxed),
            repeat: repeat == RepeatMode::All,
            repeat_track: repeat == RepeatMode::Track,
        })),
        playing_track: Some(PlayingTrack::Uri(uri.clone())),
        start_playing: false,
        seek_to: position,
    };
    let request = LoadRequest::from_context_uri(context.clone(), options);
    let expected = spirc.clone();
    tokio::time::timeout(Duration::from_secs(15), async {
        if !spirc.transfer_if(Some(request), true, move |state| {
            crate::offline_player::is_active()
                && is_current_runtime(&expected, generation)
                && !crate::jam_runtime::has_jam()
                && matches!(state, RemotePlaybackState::Local | RemotePlaybackState::Inactive)
        }).await? {
            return Ok(false);
        }
        let mut decoder_loaded = false;
        while let Ok(event) = events.recv().await {
            match event {
                PlayerEvent::PlayRequestIdChanged { .. } => decoder_loaded = true,
                PlayerEvent::Paused { track_id, .. } if decoder_loaded && track_id.to_uri() == uri => {
                    remember_context_uri(&context);
                    return Ok(true);
                }
                PlayerEvent::Unavailable { track_id, .. } if track_id.to_uri() == uri => return Ok(false),
                _ => (),
            }
        }
        Ok(false)
    }).await.map_err(|_| librespot_core::Error::deadline_exceeded("offline handoff is still buffering"))?
}

// Notifies UI of buffer state with given method
fn notify_buffer_state(method: &str) {
    let cb = match crate::jni_impl::spirc::buffer_cb() {
        Some(c) => c,
        None => return,
    };

    let idx = match method {
        "started" => crate::jni_impl::spirc::METHOD_BUFFER_STARTED,
        "stopped" => crate::jni_impl::spirc::METHOD_BUFFER_STOPPED,
        _ => return,
    };

    crate::jni_utils::jni_bridge::dispatch(cb, idx, vec![]);
}

pub fn notify_device_state(is_active: bool) {
    let cb = match crate::jni_impl::spirc::device_cb() {
        Some(c) => c,
        None => return,
    };

    let idx = if is_active {
        crate::jni_impl::spirc::METHOD_DEVICE_ACTIVE
    } else {
        crate::jni_impl::spirc::METHOD_DEVICE_INACTIVE
    };

    crate::jni_utils::jni_bridge::dispatch(cb, idx, vec![]);
}

pub fn notify_device_volume(volume: u16) {
    let cb = match crate::jni_impl::spirc::device_cb() {
        Some(c) => c,
        None => return,
    };

    crate::jni_utils::jni_bridge::dispatch(
        cb,
        crate::jni_impl::spirc::METHOD_DEVICE_VOLUME,
        vec![crate::jni_utils::jni_bridge::BridgeArg::Int(volume as i32)],
    );
}

pub fn current_track() -> Option<String> {
    if let Some(uri) = CURRENT_TRACK.get() {
        return uri.lock().unwrap().clone();
    }
    None
}

pub fn shutdown() {
    crate::native::player::stop();
    crate::native::connect::stop();
    teardown_runtime("shutdown");
    info!("native playback engine shut down");
}

pub fn with_spirc<F, R>(f: F) -> Result<R, SpircError>
where
    F: FnOnce(&SpircRuntime) -> R,
{
    let container = SPIRC_RUNTIME.get().ok_or(SpircError::NotInitialized)?;

    let guard = container.read().unwrap();
    let runtime = guard.as_ref().ok_or(SpircError::NotCreated)?;

    Ok(f(runtime))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn smart_transfer_preserves_paused_remote_sessions_by_default() {
        assert!(!ALLOW_TRANSFER_FROM_PAUSED_REMOTE.load(Ordering::Relaxed));
    }

    #[test]
    fn playback_mode_events_update_cached_load_and_reconnect_settings() {
        for shuffle in [true, false] {
            handle_event(PlayerEvent::ShuffleChanged { shuffle });
            assert_eq!(IS_SHUFFLING.load(Ordering::Relaxed), shuffle);
        }

        for (context, track, expected) in [
            (true, false, RepeatMode::All),
            (true, true, RepeatMode::Track),
            (false, true, RepeatMode::Track),
            (true, false, RepeatMode::All),
            (false, false, RepeatMode::Off),
        ] {
            handle_event(PlayerEvent::RepeatChanged { context, track });
            assert_eq!(
                RepeatMode::from_u8(REPEAT_MODE.load(Ordering::Relaxed)),
                expected,
            );
        }
    }

    #[tokio::test]
    async fn smart_reconnect_does_not_steal_ordinary_remote_playback() {
        assert!(
            !automatic_transfer_allowed(true, true, false, async { Ok(false) }, async { Ok(true) })
                .await
                .unwrap()
        );
    }

    #[tokio::test]
    async fn smart_reconnect_preserves_a_jam_before_checking_devices() {
        assert!(
            !automatic_transfer_allowed(true, true, false, async { Ok(true) }, async {
                panic!("Jam already prevents takeover")
            })
            .await
            .unwrap()
        );
    }

    #[tokio::test]
    async fn smart_reconnect_can_restore_when_no_jam_or_remote_device_is_active() {
        assert!(
            automatic_transfer_allowed(true, true, false, async { Ok(false) }, async { Ok(false) })
                .await
                .unwrap()
        );
    }

    #[tokio::test]
    async fn own_reconnect_can_queue_restore_before_the_first_cluster_snapshot() {
        assert!(
            automatic_transfer_allowed(true, true, true, async { Ok(false) }, async {
                panic!("the guarded Connect command checks the live snapshot")
            })
            .await
            .unwrap()
        );
    }

    #[tokio::test]
    async fn reconnect_does_not_assume_failed_lookups_mean_no_playback() {
        assert!(
            automatic_transfer_allowed(
                true,
                true,
                false,
                async { Err("Jam unavailable".into()) },
                async { panic!("Jam lookup failed") },
            )
            .await
            .is_err()
        );
        assert!(
            automatic_transfer_allowed(true, true, false, async { Ok(false) }, async {
                Err("devices unavailable".into())
            })
            .await
            .is_err()
        );
    }

    #[tokio::test]
    async fn disabled_transfer_preferences_skip_unnecessary_reconnect_lookups() {
        assert!(
            !automatic_transfer_allowed(
                false,
                true,
                false,
                async { panic!("auto off") },
                async { panic!("auto off") },
            )
            .await
            .unwrap()
        );
        assert!(
            automatic_transfer_allowed(
                true,
                false,
                false,
                async { panic!("smart off") },
                async { panic!("smart off") },
            )
            .await
            .unwrap()
        );
    }
    use librespot_core::SpotifyId;

    #[test]
    fn every_state_round_trips_through_its_encoding() {
        let states = [
            SpircState::Stopped,
            SpircState::Starting,
            SpircState::Ready,
            SpircState::Rebuilding,
            SpircState::Failed,
        ];

        for state in states {
            assert_eq!(SpircState::from_u8(state.as_u8()), state);
        }
    }

    #[test]
    fn unknown_state_decodes_to_stopped() {
        assert_eq!(SpircState::from_u8(200), SpircState::Stopped);
    }

    #[test]
    fn diagnostics_are_readable_without_a_session() {
        // The debug screen must render rather than crash before login, so every
        // lookup has to degrade instead of asserting.
        let entries = diagnostics();
        let keys: Vec<&str> = entries.iter().map(|(k, _)| *k).collect();

        for expected in [
            "state",
            "session",
            "runtime",
            "task alive",
            "command ack",
            "username",
            "restart pending",
            "restart requests",
            "rebuilds",
            "coalesced requests",
            "last rebuild attempts",
            "applied gapless",
            "applied bitrate",
        ] {
            assert!(
                keys.contains(&expected),
                "missing diagnostics key: {expected}"
            );
        }
    }

    #[test]
    fn diagnostics_report_state_and_missing_runtime() {
        let entries = diagnostics();
        let get = |key: &str| {
            entries
                .iter()
                .find(|(k, _)| *k == key)
                .map(|(_, v)| v.clone())
                .unwrap_or_else(|| panic!("missing key: {key}"))
        };

        assert_eq!(get("state"), format!("{:?}", SpircState::from_u8(0)));
        // No runtime is published in a unit test.
        assert_eq!(get("runtime"), "absent");
    }

    #[test]
    fn coalescing_gap_is_never_negative() {
        // A test that somehow rebuilt more than it requested must not report a
        // nonsensical negative gap.
        let entries = diagnostics();
        let coalesced = entries
            .iter()
            .find(|(k, _)| *k == "coalesced requests")
            .map(|(_, v)| v.clone())
            .expect("missing coalesced requests");
        let coalesced: u32 = coalesced.parse().expect("coalesced is numeric");
        assert!(coalesced <= RESTART_REQUESTS.load(Ordering::Relaxed));
    }

    #[test]
    fn pending_command_ack_is_cleared_by_a_responsive_player_event() {
        PENDING_COMMAND.get_or_init(|| Mutex::new(None));

        arm_command_ack(1, "play");
        assert!(
            PENDING_COMMAND.get().unwrap().lock().unwrap().is_some(),
            "arming a command must register a pending ack"
        );

        let track_id = SpotifyUri::Track {
            id: SpotifyId::from_base62("4iV5W9uYEdYUVa79Axb7Rh")
                .expect("test track id must be valid base62"),
        };
        handle_event(PlayerEvent::Paused {
            play_request_id: 1,
            track_id,
            position_ms: 1_000,
        });

        assert!(
            PENDING_COMMAND.get().unwrap().lock().unwrap().is_none(),
            "a player event must clear the pending ack"
        );
        // The watchdog must not report the runtime as stalled either.
        assert_eq!(pending_command_expired(1), None);
    }

    #[test]
    fn pending_command_ack_expires_after_its_timeout() {
        PENDING_COMMAND.get_or_init(|| Mutex::new(None));

        arm_command_ack(1, "play");
        assert_eq!(
            pending_command_expired(1),
            None,
            "a freshly armed command must not be expired"
        );

        // Simulate a command that never got acknowledged.
        if let Some(mutex) = PENDING_COMMAND.get()
            && let Ok(mut guard) = mutex.lock()
            && let Some(pending) = guard.as_mut()
        {
            pending.deadline = Instant::now() - Duration::from_secs(1);
        }

        assert_eq!(pending_command_expired(1), Some("play"));

        // A pending command from an older generation must never affect the
        // current runtime.
        assert_eq!(pending_command_expired(2), None);
    }

    #[test]
    fn watchdog_reports_no_liveness_without_a_runtime() {
        // No watchdog runs in a unit test, so nothing is alive.
        assert!(!task_alive(), "no task can be alive without a runtime");
        // No pending command may be reported as armed: either the tracker was
        // never initialized, or it holds no marker.
        assert!(
            matches!(command_ack_diagnostics().as_str(), "none" | "unavailable"),
            "unexpected command ack diagnostics: {}",
            command_ack_diagnostics()
        );
    }
}

impl SpircRuntime {
    pub(crate) fn queue_spirc(&self) -> &Spirc {
        &self.spirc
    }
}
