use crate::{
    LoadContextOptions, LoadRequestOptions, PlayContext,
    context_resolver::{ContextAction, ContextResolver, ResolveContext},
    core::{
        Error, Session, SpotifyUri,
        authentication::Credentials,
        dealer::{
            manager::{BoxedStream, BoxedStreamResult, Reply, RequestReply},
            protocol::{Command, Message, PayloadValue, Request, TransferOptions},
        },
        session::UserAttributes,
        spclient::TransferRequest,
    },
    model::{LoadRequest, PlayingTrack, SpircPlayStatus},
    playback::{
        mixer::Mixer,
        player::{Player, PlayerEvent, PlayerEventChannel, QueueTrack},
    },
    protocol::{
        connect::{Cluster, ClusterUpdate, DeviceInfo, LogoutCommand, SetVolumeCommand},
        context::Context,
        devices::DeviceType,
        explicit_content_pubsub::UserAttributesUpdate,
        player::{PlayerState, ProvidedTrack},
        playlist4_external::PlaylistModificationInfo,
        transfer_state::TransferState,
        user_attributes::UserAttributesMutation,
    },
    state::{
        context::{ContextType, ResetContext},
        provider::IsProvider,
        {ConnectConfig, ConnectState},
    },
};
use futures_util::{FutureExt, StreamExt};
use librespot_protocol::context_page::ContextPage;
use protobuf::{Message as _, MessageField};
use std::{
    collections::HashMap,
    future::Future,
    sync::Arc,
    sync::atomic::{AtomicUsize, Ordering},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use thiserror::Error;
use tokio::{
    sync::{broadcast, mpsc, oneshot, watch},
    time::sleep,
};

#[derive(Debug, Error)]
enum SpircError {
    #[error("response payload empty")]
    NoData,
    #[error("{0} had no uri")]
    NoUri(&'static str),
    #[error("message pushed for another URI")]
    InvalidUri(String),
    #[error("failed to put connect state for new device")]
    FailedDealerSetup,
    #[error("unknown endpoint: {0:#?}")]
    UnknownEndpoint(serde_json::Value),
}

impl From<SpircError> for Error {
    fn from(err: SpircError) -> Self {
        use SpircError::*;
        match err {
            NoData | NoUri(_) => Error::unavailable(err),
            InvalidUri(_) | FailedDealerSetup => Error::aborted(err),
            UnknownEndpoint(_) => Error::unimplemented(err),
        }
    }
}

fn parse_session_update(message: Message) -> Result<serde_json::Value, Error> {
    let PayloadValue::Json(json) = message.payload else {
        return Err(Error::failed_precondition(
            "session update payload is not JSON",
        ));
    };
    Ok(serde_json::from_str(&json)?)
}

/// A newly joined Jam hosted on this device needs its playback transferred here.
/// Repeated snapshots for the same session must not restart playback.
fn session_transfer_id<'a>(
    update: &'a serde_json::Value,
    device_id: &str,
    current_session_id: &str,
) -> Option<&'a str> {
    if device_id.is_empty()
        || matches!(
            update.get("reason").and_then(serde_json::Value::as_str),
            Some("SESSION_DELETED" | "YOU_LEFT" | "YOU_WERE_KICKED")
        )
    {
        return None;
    }
    let session = update.get("session")?;
    let host = session
        .get("host_active_device_id")
        .or_else(|| session.get("hostActiveDeviceId"))?
        .as_str()?;
    if host != device_id {
        return None;
    }
    session
        .get("session_id")
        .or_else(|| session.get("sessionId"))?
        .as_str()
        .filter(|id| !id.is_empty() && *id != current_session_id)
}

fn session_pause_state(update: &serde_json::Value, device_id: &str) -> Option<bool> {
    if update.get("reason")?.as_str()? != "SESSION_MEMBER_PAUSE_CHANGED" {
        return None;
    }
    let session = update.get("session")?;
    let host = session
        .get("host_active_device_id")
        .or_else(|| session.get("hostActiveDeviceId"))?
        .as_str()?;
    if host != device_id {
        return None;
    }
    session
        .get("is_jam_paused")
        .or_else(|| session.get("isJamPaused"))?
        .as_bool()
}

/// Playback ownership reported by Spotify Connect, not the local decoder.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RemotePlaybackState {
    /// The server has not supplied enough information to make a safe decision.
    Unknown,
    /// No device owns playback.
    Inactive,
    /// This device owns playback.
    Local,
    /// Another device is playing or buffering.
    Playing,
    /// Another device explicitly reports paused playback.
    Paused,
    /// Another device owns playback but reports neither playing nor paused.
    Stopped,
}

impl RemotePlaybackState {
    fn from_cluster(cluster: &Cluster, device_id: &str) -> Self {
        if cluster.active_device_id.is_empty() {
            Self::Inactive
        } else if cluster.active_device_id == device_id {
            Self::Local
        } else if let Some(player) = cluster.player_state.as_ref() {
            if player.is_buffering {
                Self::Playing
            } else if player.is_paused {
                Self::Paused
            } else if player.is_playing {
                Self::Playing
            } else {
                Self::Stopped
            }
        } else {
            Self::Unknown
        }
    }

    /// Whether taking playback here would respect the remote playback policy.
    pub fn allows_transfer(self, allow_paused: bool) -> bool {
        matches!(self, Self::Inactive | Self::Local) || (allow_paused && self == Self::Paused)
    }
}

/// Cached Spotify Connect device roster and active playback state.
#[derive(Clone, Debug, Default)]
pub struct ConnectDevices {
    /// Device ID that currently owns Connect playback, or empty when inactive.
    pub active_device_id: String,
    /// Whether the active Connect device is actively playing.
    pub is_playing: bool,
    /// Connect devices reported in the cluster, keyed by device ID.
    pub devices: HashMap<String, DeviceInfo>,
    /// Dealer connection generation when this snapshot was recorded.
    pub connection_generation: u64,
    /// Monotonic counter incremented whenever active device ownership changes.
    pub ownership_generation: u64,
    /// Latest cluster player state, if present.
    pub player_state: Option<PlayerState>,
}

impl ConnectDevices {
    /// Returns whether `info` represents a playable, online, non-hidden Connect device.
    pub fn is_visible(info: &DeviceInfo) -> bool {
        info.can_play
            && !info.is_offline
            && !info.capabilities.hidden
            && info.device_type.enum_value_or_default() != DeviceType::OBSERVER
    }

    /// Returns whether transferring playback to `id` is restricted from `local_device_id`.
    pub fn is_restricted(id: &str, info: &DeviceInfo, local_device_id: &str) -> bool {
        !info.disallow_transfer_reasons.is_empty()
            || info.capabilities.connect_disabled
            || (info.capabilities.restrict_to_local && id != local_device_id)
    }
}

struct ClusterRoster {
    ownership_generation: u64,
    last_active_device_id: Option<String>,
    tx: watch::Sender<Option<ConnectDevices>>,
}

impl ClusterRoster {
    fn new() -> (Self, watch::Receiver<Option<ConnectDevices>>) {
        let (tx, rx) = watch::channel(None);
        (
            Self {
                ownership_generation: 0,
                last_active_device_id: None,
                tx,
            },
            rx,
        )
    }

    fn record(&mut self, connection_generation: u64, cluster: Option<&Cluster>) {
        let next = cluster.map(|cluster| {
            let active = cluster.active_device_id.as_str();
            if self.last_active_device_id.as_deref() != Some(active) {
                self.ownership_generation = self.ownership_generation.wrapping_add(1);
                self.last_active_device_id = Some(cluster.active_device_id.clone());
            }
            let player_state = cluster.player_state.as_ref().cloned();
            let is_playing = !cluster.active_device_id.is_empty()
                && player_state
                    .as_ref()
                    .is_some_and(|p| p.is_playing && !p.is_paused && !p.is_buffering);
            ConnectDevices {
                active_device_id: cluster.active_device_id.clone(),
                is_playing,
                devices: cluster.device.clone(),
                connection_generation,
                ownership_generation: self.ownership_generation,
                player_state,
            }
        });

        if cluster.is_none() && self.last_active_device_id.take().is_some() {
            self.ownership_generation = self.ownership_generation.wrapping_add(1);
        }

        self.tx.send_replace(next);
    }

    fn borrow(&self) -> Option<ConnectDevices> {
        self.tx.borrow().clone()
    }
}

fn read_connect_devices(
    rx: &watch::Receiver<Option<ConnectDevices>>,
    session: &Session,
) -> Result<ConnectDevices, Error> {
    if session.is_invalid() {
        return Err(Error::unavailable("Session is invalid"));
    }
    let Some(connection_generation) = session.dealer().connection_generation() else {
        return Err(Error::unavailable("Connect connection is disconnected"));
    };
    rx.has_changed()
        .map_err(|_| Error::unavailable("Connect task stopped"))?;
    let guard = rx.borrow();
    let Some(devices) = guard.as_ref() else {
        return Err(Error::unavailable("Connect devices are not ready"));
    };
    if devices.connection_generation != connection_generation {
        return Err(Error::unavailable("Connect devices snapshot is stale"));
    }
    Ok(devices.clone())
}

struct TransferGuard(Box<dyn FnOnce(RemotePlaybackState) -> bool + Send>);

impl std::fmt::Debug for TransferGuard {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("TransferGuard")
    }
}

struct TransferToGuard(Box<dyn FnOnce() -> bool + Send>);

impl std::fmt::Debug for TransferToGuard {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("TransferToGuard")
    }
}

enum TransferAction {
    AlreadyActive,
    Transfer,
}

async fn execute_transfer_once(
    session: &Session,
    connection_generation: u64,
    target_device_id: &str,
    guard: TransferToGuard,
    reply: &oneshot::Sender<Result<(), Error>>,
) -> Result<(), Error> {
    let mut shutdown = session.subscribe_shutdown();
    if session.is_invalid() {
        return Err(Error::unavailable("Session is invalid"));
    }
    let request = TransferRequest {
        transfer_options: TransferOptions::default(),
    };
    let transfer = session.spclient().transfer_once(
        session.device_id(),
        target_device_id,
        Some(&request),
        || {
            let current_connection =
                session.dealer().connection_generation() == Some(connection_generation);
            if reply.is_closed()
                || session.is_invalid()
                || !current_connection
                || !(guard.0)()
            {
                return Err(Error::unavailable("Connect runtime was replaced"));
            }
            Ok(())
        },
    );
    tokio::select! {
        biased;
        _ = shutdown.changed() => Err(Error::unavailable("Session is invalid")),
        result = transfer => result.map(|_| ()),
    }
}

async fn finish_guarded_transfer(
    state: RemotePlaybackState,
    guard: TransferGuard,
    reply: oneshot::Sender<Result<bool, Error>>,
    transfer: impl Future<Output = Result<bool, Error>>,
) {
    // Futures are lazy: declining/cancelling must never poll an action that can
    // activate this device, transfer playback, or reload the saved queue.
    let result = if reply.is_closed() || !(guard.0)(state) {
        Ok(false)
    } else {
        transfer.await
    };
    let _ = reply.send(result);
}

#[derive(Clone, Copy)]
struct RemotePlaybackSnapshot {
    connection_generation: u64,
    state: RemotePlaybackState,
}

impl RemotePlaybackSnapshot {
    fn state_at(self, connection_generation: Option<u64>) -> RemotePlaybackState {
        if connection_generation == Some(self.connection_generation) {
            self.state
        } else {
            RemotePlaybackState::Unknown
        }
    }
}

struct SpircTask {
    player: Arc<Player>,
    mixer: Arc<dyn Mixer>,

    pub runtime_event_tx: Option<mpsc::Sender<PlayerEvent>>, // Added for Outify
    events: broadcast::Sender<PlayerEvent>,

    /// the state management object
    connect_state: ConnectState,
    connect_established: bool,
    connection_generation: u64,
    remote_playback: watch::Sender<Option<RemotePlaybackSnapshot>>,
    connect_devices: ClusterRoster,

    play_request_id: Option<u64>,
    play_status: SpircPlayStatus,

    connection_id_update: BoxedStreamResult<String>,
    connect_state_update: BoxedStreamResult<ClusterUpdate>,
    connect_state_volume_update: BoxedStreamResult<SetVolumeCommand>,
    connect_state_logout_request: BoxedStreamResult<LogoutCommand>,
    playlist_update: BoxedStreamResult<PlaylistModificationInfo>,
    session_update: BoxedStreamResult<serde_json::Value>,
    connect_state_command: BoxedStream<RequestReply>,
    user_attributes_update: BoxedStreamResult<UserAttributesUpdate>,
    user_attributes_mutation: BoxedStreamResult<UserAttributesMutation>,

    commands: Option<mpsc::UnboundedReceiver<SpircCommand>>,
    pub player_events: Option<PlayerEventChannel>,

    context_resolver: ContextResolver,

    emit_set_queue_events: bool,

    shutdown: bool,
    session: Session,

    /// is set when transferring, and used after resolving the contexts to finish the transfer
    pub transfer_state: Option<TransferState>,

    /// when set to true, it will update the volume after [VOLUME_UPDATE_DELAY],
    /// when no other future resolves, otherwise resets the delay
    update_volume: bool,

    /// when set to true, it will update the volume after [UPDATE_STATE_DELAY],
    /// when no other future resolves, otherwise resets the delay
    update_state: bool,

    spirc_id: usize,
}

static SPIRC_COUNTER: AtomicUsize = AtomicUsize::new(0);

#[derive(Debug)]
enum SpircCommand {
    Play,
    PlayPause,
    Pause,
    Prev,
    Next,
    VolumeUp,
    VolumeDown,
    Shutdown,
    Shuffle(bool),
    Repeat(bool),
    RepeatTrack(bool),
    Disconnect { pause: bool },
    SetPosition(u32),
    SetVolume(u16),
    Activate,
    Transfer(Option<TransferRequest>),
    TransferIf {
        guard: TransferGuard,
        resume: Option<LoadRequest>,
        replace_playing: bool,
        reply: oneshot::Sender<Result<bool, Error>>,
    },
    TransferTo {
        device_id: String,
        guard: TransferToGuard,
        reply: oneshot::Sender<Result<(), Error>>,
    },
    Load(LoadRequest),
    AddToQueue(SpotifyUri),
    ClearQueue,

    // Added for Outify

    /// Provided Track : Is Queued
    GetPreviousTracks(oneshot::Sender<Option<Vec<(ProvidedTrack, bool)>>>),
    /// Provided Track : Is Queued
    GetNextTracks(oneshot::Sender<Option<Vec<(ProvidedTrack, bool)>>>),
    SetQueue(Vec<SpotifyUri>, Option<PlayingTrack>),
    GetUpcomingQueue(oneshot::Sender<Option<crate::UpcomingQueue>>),
    UpdateUpcomingQueue(crate::UpcomingQueueAction, oneshot::Sender<bool>),
}

const CONTEXT_FETCH_THRESHOLD: usize = 2;
// how many of the tracks after the current one the player prepares, so that skipping to
// them starts without a round trip
const PREFETCH_UPCOMING_TRACKS: usize = 2;

// delay to update volume after a certain amount of time, instead on each update request
const VOLUME_UPDATE_DELAY: Duration = Duration::from_millis(500);
// to reduce updates to remote, we group some request by waiting for a set amount of time
const UPDATE_STATE_DELAY: Duration = Duration::from_millis(200);

/// The spotify connect handle
pub struct Spirc {
    commands: mpsc::UnboundedSender<SpircCommand>,
    remote_playback: watch::Receiver<Option<RemotePlaybackSnapshot>>,
    connect_devices: watch::Receiver<Option<ConnectDevices>>,
    session: Session,

    // Added for Outify
    pub events: broadcast::Sender<PlayerEvent>,
    pub runtime_event_tx: Option<mpsc::Sender<PlayerEvent>>,
}

impl Spirc {
    /// Initializes a new spotify connect device
    ///
    /// The returned tuple consists out of a handle to the [`Spirc`] that
    /// can control the local connect device when active. And a [`Future`]
    /// which represents the [`Spirc`] event loop that processes the whole
    /// connect device logic.
    pub async fn new(
        config: ConnectConfig,
        session: Session,
        credentials: Credentials,
        player: Arc<Player>,
        mixer: Arc<dyn Mixer>,
        runtime_event_tx: Option<mpsc::Sender<PlayerEvent>>,
    ) -> Result<(Spirc, impl Future<Output = ()>), Error> {
        fn extract_connection_id(msg: Message) -> Result<String, Error> {
            let connection_id = msg
                .headers
                .get("Spotify-Connection-Id")
                .ok_or_else(|| SpircError::InvalidUri(msg.uri.clone()))?;
            Ok(connection_id.to_owned())
        }

        let spirc_id = SPIRC_COUNTER.fetch_add(1, Ordering::AcqRel);
        debug!("new Spirc[{spirc_id}]");

        let emit_set_queue_events = config.emit_set_queue_events;
        let connect_state = ConnectState::new(config, &session);

        let connection_id_update = session
            .dealer()
            .listen_for("hm://pusher/v1/connections/", extract_connection_id)?;

        let connect_state_update = session
            .dealer()
            .listen_for("hm://connect-state/v1/cluster", Message::from_raw)?;

        let connect_state_volume_update = session
            .dealer()
            .listen_for("hm://connect-state/v1/connect/volume", Message::from_raw)?;

        let connect_state_logout_request = session
            .dealer()
            .listen_for("hm://connect-state/v1/connect/logout", Message::from_raw)?;

        let playlist_update = session
            .dealer()
            .listen_for("hm://playlist/v2/playlist/", Message::from_raw)?;

        let session_update = session
            .dealer()
            .listen_for("social-connect/v2/session_update", parse_session_update)?;

        let user_attributes_update = session
            .dealer()
            .listen_for("spotify:user:attributes:update", Message::from_raw)?;

        // can be trigger by toggling autoplay in a desktop client
        let user_attributes_mutation = session
            .dealer()
            .listen_for("spotify:user:attributes:mutated", Message::from_raw)?;

        let connect_state_command = session
            .dealer()
            .handle_for("hm://connect-state/v1/player/command")?;

        // pre-acquire client_token, preventing multiple request while running
        let _ = session.spclient().client_token().await?;

        // Connect *after* all message listeners are registered
        session.connect(credentials, true).await?;

        // pre-acquire access_token (we need to be authenticated to retrieve a token)
        let _ = session.login5().auth_token().await?;

        let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
        let (remote_playback_tx, remote_playback_rx) = watch::channel(None);
        let (connect_devices_roster, connect_devices_rx) = ClusterRoster::new();

        let player_events = player.get_player_event_channel();

        // Added for Outify
        let (events_tx, _events_rx) = broadcast::channel::<PlayerEvent>(32); // Added
        let mut task = SpircTask {
            player,
            mixer,

            runtime_event_tx: runtime_event_tx.clone(),
            events: events_tx.clone(),

            connect_state,
            connect_established: false,
            connection_generation: 0,
            remote_playback: remote_playback_tx,
            connect_devices: connect_devices_roster,

            play_request_id: None,
            play_status: SpircPlayStatus::Stopped,

            connection_id_update,
            connect_state_update,
            connect_state_volume_update,
            connect_state_logout_request,
            playlist_update,
            session_update,
            connect_state_command,
            user_attributes_update,
            user_attributes_mutation,
            commands: Some(cmd_rx),
            player_events: Some(player_events),

            context_resolver: ContextResolver::new(session.clone()),

            emit_set_queue_events,

            shutdown: false,
            session,

            transfer_state: None,
            update_volume: false,
            update_state: false,

            spirc_id,
        };

        let spirc = Spirc {
            commands: cmd_tx,
            remote_playback: remote_playback_rx,
            connect_devices: connect_devices_rx,
            session: task.session.clone(),
            events: events_tx,
            runtime_event_tx,
        };

        let initial_volume = task.connect_state.device_info().volume;
        task.connect_state.set_volume(0);

        match initial_volume.try_into() {
            Ok(volume) => {
                task.set_volume(volume);
                // we don't want to update the volume initially,
                // we just want to set the mixer to the correct volume
                task.update_volume = false;
            }
            Err(why) => error!("failed to update initial volume: {why}"),
        };

        Ok((spirc, task.run()))
    }

    /// Safely shutdowns the spirc.
    ///
    /// This pauses the playback, disconnects the connect device and
    /// bring the future initially returned to an end.
    pub fn shutdown(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Shutdown)?)
    }

    /// Resumes the playback
    ///
    /// Does nothing if we are not the active device, or it isn't paused.
    pub fn play(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Play)?)
    }

    /// Resumes or pauses the playback
    ///
    /// Does nothing if we are not the active device.
    pub fn play_pause(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::PlayPause)?)
    }

    /// Pauses the playback
    ///
    /// Does nothing if we are not the active device, or if it isn't playing.
    pub fn pause(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Pause)?)
    }

    /// Seeks to the beginning or skips to the previous track.
    ///
    /// Seeks to the beginning when the current track position
    /// is greater than 3 seconds.
    ///
    /// Does nothing if we are not the active device.
    pub fn prev(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Prev)?)
    }

    /// Skips to the next track.
    ///
    /// Does nothing if we are not the active device.
    pub fn next(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Next)?)
    }

    /// Increases the volume by configured steps of [ConnectConfig].
    ///
    /// Does nothing if we are not the active device.
    pub fn volume_up(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::VolumeUp)?)
    }

    /// Decreases the volume by configured steps of [ConnectConfig].
    ///
    /// Does nothing if we are not the active device.
    pub fn volume_down(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::VolumeDown)?)
    }

    /// Shuffles the playback according to the value.
    ///
    /// If true shuffles/reshuffles the playback. Otherwise, does
    /// nothing (if not shuffled) or unshuffles the playback while
    /// resuming at the position of the current track.
    ///
    /// Does nothing if we are not the active device.
    pub fn shuffle(&self, shuffle: bool) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Shuffle(shuffle))?)
    }

    /// Repeats the playback context according to the value.
    ///
    /// Does nothing if we are not the active device.
    pub fn repeat(&self, repeat: bool) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Repeat(repeat))?)
    }

    /// Repeats the current track if true.
    ///
    /// Does nothing if we are not the active device.
    ///
    /// Skipping to the next track disables the repeating.
    pub fn repeat_track(&self, repeat: bool) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::RepeatTrack(repeat))?)
    }

    /// Update the volume to the given value.
    ///
    /// Does nothing if we are not the active device.
    pub fn set_volume(&self, volume: u16) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::SetVolume(volume))?)
    }

    /// Updates the position to the given value.
    ///
    /// Does nothing if we are not the active device.
    ///
    /// If value is greater than the track duration,
    /// the update is ignored.
    pub fn set_position_ms(&self, position_ms: u32) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::SetPosition(position_ms))?)
    }

    /// Load a new context and replace the current.
    ///
    /// Does nothing if we are not the active device.
    ///
    /// Does not overwrite the queue.
    pub fn load(&self, command: LoadRequest) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Load(command))?)
    }

    /// Adds a track, episode, album or playlist to the queue.
    ///
    /// Does nothing if we are not the active device.
    ///
    /// For albums and playlists, all tracks/episodes are resolved and added to the queue.
    pub fn add_to_queue(&self, uri: SpotifyUri) -> Result<(), Error> {
        if !matches!(
            uri,
            SpotifyUri::Track { .. }
                | SpotifyUri::Episode { .. }
                | SpotifyUri::Album { .. }
                | SpotifyUri::Playlist { .. }
        ) {
            return Err(Error::invalid_argument("uri"));
        }
        Ok(self.commands.send(SpircCommand::AddToQueue(uri))?)
    }

    /// Removes all queued tracks from the next tracks.
    ///
    /// Does nothing if we are not the active device.
    ///
    /// Only tracks added to the queue (via [Spirc::add_to_queue] or a connect client)
    /// are removed. The current track, even if it was queued, and the tracks of the
    /// context are kept; the next tracks are filled up from the context again.
    pub fn clear_queue(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::ClearQueue)?)
    }

    /// Disconnects the current device and pauses the playback according the value.
    ///
    /// Does nothing if we are not the active device.
    pub fn disconnect(&self, pause: bool) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Disconnect { pause })?)
    }

    /// Acquires the control as active connect device.
    ///
    /// Does not [Spirc::transfer] the playback. Does nothing if we are not the active device.
    pub fn activate(&self) -> Result<(), Error> {
        Ok(self.commands.send(SpircCommand::Activate)?)
    }

    /// Acquires the control as active connect device over the transfer flow.
    ///
    /// Does nothing if we are not the active device.
    pub fn transfer(&self, transfer_request: Option<TransferRequest>) -> Result<(), Error> {
        Ok(self
            .commands
            .send(SpircCommand::Transfer(transfer_request))?)
    }

    /// Returns the [`Session`] bound to this Connect handle.
    pub fn session(&self) -> &Session {
        &self.session
    }

    /// Returns the latest cached Connect device roster without performing network requests.
    pub fn current_connect_devices(&self) -> Result<ConnectDevices, Error> {
        read_connect_devices(&self.connect_devices, &self.session)
    }

    /// Waits for and returns the current Spotify Connect device roster.
    pub async fn connect_devices(&self) -> Result<ConnectDevices, Error> {
        let mut shutdown = self.session.subscribe_shutdown();
        if self.session.is_invalid() {
            return Err(Error::unavailable("Session is invalid"));
        }
        let mut state = self.connect_devices.clone();
        state
            .has_changed()
            .map_err(|_| Error::unavailable("Connect task stopped"))?;

        let dealer = self.session.dealer();
        let wait = state.wait_for(|snapshot| {
            let Some(live_generation) = dealer.connection_generation() else {
                return false;
            };
            snapshot
                .as_ref()
                .is_some_and(|devices| devices.connection_generation == live_generation)
        });

        tokio::select! {
            biased;
            _ = shutdown.changed() => Err(Error::unavailable("Session is invalid")),
            result = wait => {
                if self.session.is_invalid() {
                    return Err(Error::unavailable("Session is invalid"));
                }
                let guard = result.map_err(|_| Error::unavailable("Connect task stopped"))?;
                guard
                    .clone()
                    .ok_or_else(|| Error::unavailable("Connect devices are not ready"))
            }
        }
    }

    /// Transfers Connect playback to `device_id` if `guard` still holds before the request is sent.
    pub async fn transfer_to(
        &self,
        device_id: impl Into<String>,
        guard: impl FnOnce() -> bool + Send + 'static,
    ) -> Result<(), Error> {
        let device_id = device_id.into();
        if device_id.is_empty() {
            return Err(Error::invalid_argument("Missing target Connect device ID"));
        }
        let mut shutdown = self.session.subscribe_shutdown();
        if self.session.is_invalid() {
            return Err(Error::unavailable("Session is invalid"));
        }

        let (reply, result) = oneshot::channel();
        self.commands
            .send(SpircCommand::TransferTo {
                device_id,
                guard: TransferToGuard(Box::new(guard)),
                reply,
            })
            .map_err(|_| Error::unavailable("Connect task stopped"))?;

        tokio::select! {
            biased;
            _ = shutdown.changed() => Err(Error::unavailable("Session is invalid")),
            res = result => res.map_err(|_| Error::unavailable("Connect task stopped"))?,
        }
    }

    /// Waits for the first Connect snapshot. A closed runtime is not idle playback.
    pub async fn remote_playback_state(&self) -> Result<RemotePlaybackState, Error> {
        let mut state = self.remote_playback.clone();
        state
            .has_changed()
            .map_err(|_| Error::unavailable("Connect task stopped"))?;
        let snapshot = state
            .wait_for(Option::is_some)
            .await
            .map_err(|_| Error::unavailable("Connect task stopped"))?;
        Ok(snapshot.map_or(RemotePlaybackState::Unknown, |snapshot| {
            snapshot.state_at(self.session.dealer().connection_generation())
        }))
    }

    /// Checks the latest Connect state inside the command loop before taking
    /// playback. An optional saved context is restored only after that same check.
    /// Returns false when the guard declines, without activating this device.
    pub async fn transfer_if(
        &self,
        resume: Option<LoadRequest>,
        replace_playing: bool,
        guard: impl FnOnce(RemotePlaybackState) -> bool + Send + 'static,
    ) -> Result<bool, Error> {
        let (reply, result) = oneshot::channel();
        self.commands.send(SpircCommand::TransferIf {
            guard: TransferGuard(Box::new(guard)),
            resume,
            replace_playing,
            reply,
        })?;
        result
            .await
            .map_err(|_| Error::unavailable("Connect task stopped"))?
    }

    /// Added for Outify
    ///
    /// Retrieves Vec of ProvidedTrack
    pub async fn next_tracks(&self) -> Option<Vec<(ProvidedTrack, bool)>> {
        let (tx, rx) = tokio::sync::oneshot::channel();
        self.commands.send(SpircCommand::GetNextTracks((tx)));
        rx.await.ok().flatten()
    }

    /// Added for Outify
    ///
    /// Retrieves Vec of ProvidedTrack
    pub async fn prev_tracks(&self) -> Option<Vec<(ProvidedTrack, bool)>> {
        let (tx, rx) = tokio::sync::oneshot::channel();
        self.commands.send(SpircCommand::GetPreviousTracks((tx)));
        rx.await.ok().flatten()
    }

    /// Added for Outify
    ///
    /// Sets the queue without triggering a full context reload
    pub fn set_queue(
        &self,
        tracks: Vec<SpotifyUri>,
        playing_track: Option<PlayingTrack>,
    ) -> Result<(), Error> {
        Ok(self
            .commands
            .send(SpircCommand::SetQueue(tracks, playing_track))?)
    }

    pub async fn upcoming_queue(&self) -> Option<crate::UpcomingQueue> {
        let (reply, result) = oneshot::channel();
        self.commands.send(SpircCommand::GetUpcomingQueue(reply)).ok()?;
        result.await.ok().flatten()
    }

    pub async fn update_upcoming_queue(&self, action: crate::UpcomingQueueAction) -> bool {
        let (reply, result) = oneshot::channel();
        if self.commands.send(SpircCommand::UpdateUpcomingQueue(action, reply)).is_err() {
            return false;
        }
        result.await.unwrap_or(false)
    }
}

/// musique: the Connect device id of the official Spotify app on this phone,
/// set by the app once it finds it in the device list.
pub static LOCAL_PEER: std::sync::Mutex<Option<String>> = std::sync::Mutex::new(None);
/// musique: when that app last showed up in a cluster update (unix ms).
pub static LOCAL_PEER_ACTIVITY_MS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// musique: what identifies this phone in Connect - its names ("Redmi 15 5G",
/// the Bluetooth name "Anshuman's Redmi 15") and its hardware model - which the
/// official Spotify app on it registers under. Set by the app at startup.
pub static LOCAL_PHONE_NAME: std::sync::Mutex<Vec<String>> = std::sync::Mutex::new(Vec::new());

/// Spots the Spotify app on this phone in a cluster update - by its name, the
/// moment it comes online, before any device list is fetched - and notes when
/// it last stirred.
fn note_local_peer(update: &librespot_protocol::connect::ClusterUpdate) {
    let marks = LOCAL_PHONE_NAME.lock().map(|m| m.clone()).unwrap_or_default();
    for id in &update.devices_that_changed {
        let info = update.cluster.device.get(id);
        if let Some(d) = info {
            debug!("cluster device {id}: name {:?} brand {:?} model {:?}", d.name, d.brand, d.model);
        }
        let named_like_phone = !marks.is_empty() && info.is_some_and(|d| {
            marks.iter().any(|m| d.name.eq_ignore_ascii_case(m) || (!d.model.is_empty() && d.model.eq_ignore_ascii_case(m)))
        });
        if named_like_phone {
            if let Ok(mut peer) = LOCAL_PEER.lock() {
                if peer.as_deref() != Some(id.as_str()) {
                    info!("the Spotify app on this phone is device {id}");
                    *peer = Some(id.clone());
                }
            }
        }
        if local_peer_in(std::slice::from_ref(id)) {
            LOCAL_PEER_ACTIVITY_MS.store(unix_ms(), std::sync::atomic::Ordering::Relaxed);
        }
    }
}

fn local_peer_in(ids: &[String]) -> bool {
    LOCAL_PEER
        .lock()
        .ok()
        .and_then(|peer| peer.clone())
        .is_some_and(|peer| ids.iter().any(|id| *id == peer))
}

fn unix_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or_default()
}

impl SpircTask {
    async fn run(mut self) {
        // simplify unwrapping of received item or parsed result
        macro_rules! unwrap {
            ( $next:expr, |$some:ident| $use_some:expr ) => {
                match $next {
                    Some($some) => $use_some,
                    None => {
                        error!("{} selected, but none received", stringify!($next));
                        break;
                    }
                }
            };
            ( $next:expr, match |$ok:ident| $use_ok:expr ) => {
                unwrap!($next, |$ok| match $ok {
                    Ok($ok) => $use_ok,
                    Err(why) => error!("could not parse {}: {}", stringify!($ok), why),
                })
            };
        }

        if let Err(why) = self.session.dealer().start().await {
            error!("starting dealer failed: {why}");
            return;
        }

        while !self.session.is_invalid() && !self.shutdown {
            let commands = self.commands.as_mut();
            let player_events = self.player_events.as_mut();

            // when state and volume update have a higher priority than context resolving
            // because of that the context resolving has to wait, so that the other tasks can finish
            let allow_context_resolving = !self.update_state && !self.update_volume;

            tokio::select! {
                // startup of the dealer requires a connection_id, which is retrieved at the very beginning
                connection_id_update = self.connection_id_update.next() => unwrap! {
                    connection_id_update,
                    match |connection_id| if let Err(why) = self.handle_connection_id_update(connection_id).await {
                        error!("failed handling connection id update: {why}");
                        break;
                    }
                },
                // main dealer update of any remote device updates
                cluster_update = self.connect_state_update.next() => unwrap! {
                    cluster_update,
                    match |cluster_update| if let Err(e) = self.handle_cluster_update(cluster_update).await {
                        error!("could not dispatch connect state update: {e}");
                    }
                },
                // main dealer request handling (dealer expects an answer)
                request = self.connect_state_command.next() => unwrap! {
                    request,
                    |request| if let Err(e) = self.handle_connect_state_request(request).await {
                        error!("couldn't handle connect state command: {e}");
                    }
                },
                // volume request handling is send separately (it's more like a fire forget)
                volume_update = self.connect_state_volume_update.next() => unwrap! {
                    volume_update,
                    match |volume_update| match volume_update.volume.try_into() {
                        Ok(volume) => self.set_volume(volume),
                        Err(why) => error!("can't update volume, failed to parse i32 to u16: {why}")
                    }
                },
                logout_request = self.connect_state_logout_request.next() => unwrap! {
                    logout_request,
                    |logout_request| {
                        error!("received logout request, currently not supported: {logout_request:#?}");
                        // todo: call logout handling
                    }
                },
                playlist_update = self.playlist_update.next() => unwrap! {
                    playlist_update,
                    match |playlist_update| if let Err(why) = self.handle_playlist_modification(playlist_update) {
                        error!("failed to handle playlist modification: {why}")
                    }
                },
                user_attributes_update = self.user_attributes_update.next() => unwrap! {
                    user_attributes_update,
                    match |attributes| self.handle_user_attributes_update(attributes)
                },
                user_attributes_mutation = self.user_attributes_mutation.next() => unwrap! {
                    user_attributes_mutation,
                    match |attributes| self.handle_user_attributes_mutation(attributes)
                },
                session_update = self.session_update.next() => unwrap! {
                    session_update,
                    match |session_update| self.handle_session_update(session_update).await
                },
                cmd = async { commands?.recv().await }, if commands.is_some() && self.connect_established => if let Some(cmd) = cmd {
                    if let Err(e) = self.handle_command(cmd).await {
                        debug!("could not dispatch command: {e}");
                    }
                },
                event = async { player_events?.recv().await }, if player_events.is_some() => if let Some(event) = event {
                    if let Err(e) = self.handle_player_event(event) {
                        error!("could not dispatch player event: {e}");
                    }
                },
                _ = async { sleep(UPDATE_STATE_DELAY).await }, if self.update_state => {
                    self.update_state = false;

                    if let Err(why) = self.notify().await {
                        error!("state update: {why}")
                    }
                },
                _ = async { sleep(VOLUME_UPDATE_DELAY).await }, if self.update_volume => {
                    self.update_volume = false;

                    info!("delayed volume update for all devices: volume is now {}", self.connect_state.device_info().volume);
                    if let Err(why) = self.connect_state.notify_volume_changed(&self.session).await {
                        error!("error updating connect state for volume update: {why}")
                    }

                    // for some reason the web-player does need two separate updates, so that the
                    // position of the current track is retained, other clients also send a state
                    // update before they send the volume update
                    if let Err(why) = self.notify().await {
                        error!("error updating connect state for volume update: {why}")
                    }
                },
                // context resolver handling, the idea/reason behind it the following:
                //
                // when we request a context that has multiple pages (for example an artist)
                // resolving all pages at once can take around ~1-30sec, when we resolve
                // everything at once that would block our main loop for that time
                //
                // to circumvent this behavior, we request each context separately here and
                // finish after we received our last item of a type
                next_context = async {
                    self.context_resolver.get_next_context(|| {
                        // Sending local file URIs to this endpoint results in a Bad Request status.
                        // It's likely appropriate to filter them out anyway; Spotify's backend
                        // has no knowledge about these tracks and so can't do anything with them.
                        self.connect_state.recent_track_uris()
                            .into_iter()
                            .filter(|t| !t.starts_with("spotify:local"))
                            .collect::<Vec<_>>()
                    }).await
                }, if allow_context_resolving && self.context_resolver.has_next() => {
                    let update_state = self.handle_next_context(next_context);
                    if update_state {
                        if let Err(why) = self.notify().await {
                            error!("update after context resolving failed: {why}")
                        }
                    }
                },
                else => break
            }
        }

        self.record_cluster(None);
        if !self.shutdown && self.connect_state.is_active() {
            warn!("unexpected shutdown");
            if let Err(why) = self.handle_disconnect().await {
                error!("error during disconnecting: {why}")
            }
            self.record_cluster(None);
        }

        // this should clear the active session id, leaving an empty state
        if let Err(why) = self.session.spclient().delete_connect_state_request().await {
            error!("error during connect state deletion: {why}")
        };

        self.session.dealer().close().await;
    }

    fn handle_next_context(&mut self, next_context: Result<Context, Error>) -> bool {
        let next_context = match next_context {
            Err(why) => {
                self.context_resolver.mark_next_unavailable();
                self.context_resolver.remove_used_and_invalid();
                error!("{why}");
                return false;
            }
            Ok(ctx) => ctx,
        };

        debug!("handling next context {:?}", next_context.uri);

        match self
            .context_resolver
            .apply_next_context(&mut self.connect_state, next_context)
        {
            Ok(remaining) => {
                if let Some(remaining) = remaining {
                    self.context_resolver.add_list(remaining)
                }
            }
            Err(why) => {
                error!("{why}")
            }
        }

        let update_state = if self
            .context_resolver
            .try_finish(&mut self.connect_state, &mut self.transfer_state)
        {
            self.add_autoplay_resolving_when_required();
            true
        } else {
            false
        };

        // Fire set queue event if context was successfully loaded
        if update_state {
            self.emit_set_queue_event();
        }

        self.context_resolver.remove_used_and_invalid();
        update_state
    }

    /// Emit set queue event via PlayerEvent
    fn emit_set_queue_event(&self) {
        if !self.emit_set_queue_events {
            return;
        }

        let state_player = self.connect_state.player();

        let current_track = state_player.track.as_ref().map(|t| QueueTrack {
            uri: t.uri.clone(),
            provider: t.provider.clone(),
        });

        let next_tracks: Vec<_> = state_player
            .next_tracks
            .iter()
            .map(|t| QueueTrack {
                uri: t.uri.clone(),
                provider: t.provider.clone(),
            })
            .collect();

        let prev_tracks: Vec<_> = state_player
            .prev_tracks
            .iter()
            .map(|t| QueueTrack {
                uri: t.uri.clone(),
                provider: t.provider.clone(),
            })
            .collect();

        let context_uri = self.connect_state.context_uri().clone();

        self.player
            .emit_set_queue_event(context_uri, current_track, next_tracks, prev_tracks);
    }

    // todo: is the time_delta still necessary?
    fn now_ms(&self) -> i64 {
        let dur = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_else(|err| err.duration());

        dur.as_millis() as i64 + 1000 * self.session.time_delta()
    }

    async fn drain_cluster_updates(&mut self) -> Result<bool, Error> {
        while let Some(update) = self.connect_state_update.next().now_or_never() {
            match update {
                Some(Ok(update)) => self.handle_cluster_update(update).await?,
                Some(Err(error)) => {
                    self.record_cluster(None);
                    return Err(error);
                }
                None => {
                    self.record_cluster(None);
                    return Ok(false);
                }
            }
        }
        Ok(true)
    }

    fn validate_transfer_target(
        &self,
        device_id: &str,
        connection_generation: u64,
    ) -> Result<TransferAction, Error> {
        if device_id.is_empty() {
            return Err(Error::invalid_argument("Missing target Connect device ID"));
        }
        let Some(roster) = self.connect_devices.borrow() else {
            return Err(Error::unavailable("Connect devices are not ready"));
        };
        if roster.connection_generation != connection_generation {
            return Err(Error::unavailable("Connect devices snapshot is stale"));
        }
        let Some(info) = roster.devices.get(device_id) else {
            return Err(Error::not_found("Target Connect device not found"));
        };
        if !ConnectDevices::is_visible(info) {
            return Err(Error::failed_precondition(
                "Target Connect device is unavailable",
            ));
        }
        let local_device_id = self.session.device_id();
        if roster.active_device_id == device_id
            && (device_id != local_device_id || self.connect_state.is_active())
        {
            return Ok(TransferAction::AlreadyActive);
        }
        if ConnectDevices::is_restricted(device_id, info, local_device_id) {
            return Err(Error::permission_denied(
                "Target Connect device is restricted",
            ));
        }
        Ok(TransferAction::Transfer)
    }

    async fn handle_command(&mut self, cmd: SpircCommand) -> Result<(), Error> {
        trace!("Received SpircCommand::{cmd:?}");
        match cmd {
            SpircCommand::TransferIf {
                guard,
                resume,
                replace_playing,
                reply,
            } => {
                // Prefer already-received cluster updates over an older snapshot,
                // even if select! happened to choose this command first.
                match self.drain_cluster_updates().await {
                    Ok(true) => {}
                    Ok(false) => {
                        let _ = reply.send(Ok(false));
                        return Ok(());
                    }
                    Err(error) => {
                        let _ = reply.send(Err(error));
                        return Ok(());
                    }
                }
                let connection = self.session.dealer().connection_generation();
                let remote = self
                    .remote_playback
                    .borrow()
                    .map_or(RemotePlaybackState::Unknown, |snapshot| {
                        snapshot.state_at(connection)
                    });
                if reply.is_closed() || self.session.is_invalid() || connection.is_none() {
                    let _ = reply.send(Ok(false));
                    return Ok(());
                }
                finish_guarded_transfer(remote, guard, reply, async {
                    if let Some(request) = resume {
                        if !replace_playing && self.connect_state.is_active()
                            && matches!(self.play_status, SpircPlayStatus::Playing { .. } | SpircPlayStatus::LoadingPlay { .. })
                        {
                            // The current decoder already owns the restore point.
                            return Ok(true);
                        }
                        // Keep restoring the old queue in the guarded command: a
                        // separate Load could activate us after a declined transfer.
                        self.handle_activate();
                        self.handle_load(request, None, None).await.map(|()| true)
                    } else if self.connect_state.is_active() {
                        Ok(true)
                    } else {
                        let device_id = self.session.device_id();
                        self.session
                            .spclient()
                            .transfer(device_id, device_id, None)
                            .await
                            .map(|_| true)
                    }
                })
                .await;
                return Ok(());
            }
            SpircCommand::TransferTo {
                device_id,
                guard,
                reply,
            } => {
                match self.drain_cluster_updates().await {
                    Ok(true) => {}
                    Ok(false) => {
                        let _ = reply.send(Err(Error::unavailable("Connect update stream closed")));
                        return Ok(());
                    }
                    Err(error) => {
                        let _ = reply.send(Err(error));
                        return Ok(());
                    }
                }
                let Some(connection_generation) = self.session.dealer().connection_generation()
                else {
                    let _ = reply.send(Err(Error::unavailable(
                        "Connect connection is disconnected",
                    )));
                    return Ok(());
                };
                if reply.is_closed() || self.session.is_invalid() {
                    let _ = reply.send(Err(Error::unavailable("Connect runtime was replaced")));
                    return Ok(());
                }
                match self.validate_transfer_target(&device_id, connection_generation) {
                    Err(error) => {
                        let _ = reply.send(Err(error));
                    }
                    Ok(TransferAction::AlreadyActive) => {
                        let result = if (guard.0)() {
                            Ok(())
                        } else {
                            Err(Error::unavailable("Connect runtime was replaced"))
                        };
                        let _ = reply.send(result);
                    }
                    Ok(TransferAction::Transfer) => {
                        let session = self.session.clone();
                        tokio::spawn(async move {
                            let result = execute_transfer_once(
                                &session,
                                connection_generation,
                                &device_id,
                                guard,
                                &reply,
                            )
                            .await;
                            let _ = reply.send(result);
                        });
                    }
                }
                return Ok(());
            }
            SpircCommand::Shutdown => {
                trace!("Received SpircCommand::Shutdown");
                self.handle_pause();
                self.handle_disconnect().await?;
                self.shutdown = true;
                if let Some(rx) = self.commands.as_mut() {
                    rx.close()
                }
            }
            SpircCommand::Transfer(request) if !self.connect_state.is_active() => {
                let device_id = self.session.device_id();
                self.session
                    .spclient()
                    .transfer(device_id, device_id, request.as_ref())
                    .await?;
                return Ok(());
            }
            SpircCommand::Activate if !self.connect_state.is_active() => {
                trace!("Received SpircCommand::{cmd:?}");
                self.handle_activate();
                return self.notify().await;
            }
            SpircCommand::Transfer(..) | SpircCommand::Activate => {
                warn!("SpircCommand::{cmd:?} will be ignored while already active")
            }
            _ if !self.connect_state.is_active() => {
                warn!("SpircCommand::{cmd:?} will be ignored while Not Active")
            }
            SpircCommand::Disconnect { pause } => {
                if pause {
                    self.handle_pause()
                }
                return self.handle_disconnect().await;
            }
            SpircCommand::Play => self.handle_play(),
            SpircCommand::PlayPause => self.handle_play_pause(),
            SpircCommand::Pause => self.handle_pause(),
            SpircCommand::Prev => self.handle_prev()?,
            SpircCommand::Next => self.handle_next(None)?,
            SpircCommand::VolumeUp => self.handle_volume_up(),
            SpircCommand::VolumeDown => self.handle_volume_down(),
            SpircCommand::Shuffle(shuffle) => self.handle_shuffle(shuffle)?,
            SpircCommand::Repeat(repeat) => self.handle_repeat_context(repeat)?,
            SpircCommand::RepeatTrack(repeat) => self.handle_repeat_track(repeat),
            SpircCommand::SetPosition(position) => self.handle_seek(position),
            SpircCommand::SetVolume(volume) => self.set_volume(volume),
            SpircCommand::Load(command) => self.handle_load(command, None, None).await?,
            SpircCommand::AddToQueue(uri) => self.handle_add_to_queue(uri).await,
            SpircCommand::ClearQueue => {
                self.connect_state.clear_queue()?;
                self.emit_set_queue_event();
            }

            // Added for Outify
            SpircCommand::GetNextTracks(sender) => {
                let tracks = self.connect_state.player().next_tracks.clone();

                let tracks_with_status : Vec<_> = tracks
                    .into_iter()
                    .map(|t| {
                        let is_queued = t.is_queue();
                        (t, is_queued)
                    })
                .collect();

                let _ = sender.send(Some(tracks_with_status));
            }
            SpircCommand::GetPreviousTracks(sender) => {
                let tracks = self.connect_state.player().prev_tracks.clone();

                let tracks_with_status : Vec<_> = tracks
                    .into_iter()
                    .map(|t| {
                        let is_queued = t.is_queue();
                        (t, is_queued)
                    })
                .collect();

                let _ = sender.send(Some(tracks_with_status));
            }
            SpircCommand::SetQueue(tracks, playing_track) => {
                self.handle_set_queue(tracks, playing_track).await?
            }
            SpircCommand::GetUpcomingQueue(reply) => {
                let snapshot = self.connect_state.is_active()
                    .then(|| crate::UpcomingQueue::from_player(self.connect_state.player()));
                let _ = reply.send(snapshot);
                return Ok(());
            }
            SpircCommand::UpdateUpcomingQueue(action, reply) => {
                if reply.is_closed() {
                    return Ok(());
                }
                let updated = self.connect_state.update_upcoming(action);
                let _ = reply.send(updated);
                if !updated {
                    return Ok(());
                }
                self.add_autoplay_resolving_when_required();
                self.emit_set_queue_event();
            }
        };

        self.notify().await
    }

    // Added for Outify
    // Sends the received player event using mpsc to the FFI
    fn forward_event(&mut self, event: &PlayerEvent) {
        if self.events.receiver_count() != 0 {
            let _ = self.events.send(event.clone());
        }
        if let Some(tx) = &self.runtime_event_tx {
            if let Err(e) = tx.try_send(event.clone()) {
                match e {
                    tokio::sync::mpsc::error::TrySendError::Full(_) => {
                        warn!("runtime event receiver full; dropping player event");
                    }
                    tokio::sync::mpsc::error::TrySendError::Closed(_) => {
                        warn!("runtime receiver closed; disabling runtime_tx");
                        self.runtime_event_tx = None;
                    }
                }
            }
        }
    }

    fn handle_player_event(&mut self, event: PlayerEvent) -> Result<(), Error> {
        self.forward_event(&event);
        if let PlayerEvent::TrackChanged { audio_item } = event {
            self.connect_state.update_duration(audio_item.duration_ms);
            self.emit_set_queue_event();
            self.update_state = true;
            return Ok(());
        }

        // update play_request_id
        if let PlayerEvent::PlayRequestIdChanged { play_request_id } = event {
            self.play_request_id = Some(play_request_id);
            return Ok(());
        }

        let is_current_track = matches!(
            (event.get_play_request_id(), self.play_request_id),
            (Some(event_id), Some(current_id)) if event_id == current_id
        );

        // we only process events if the play_request_id matches. If it doesn't, it is
        // an event that belongs to a previous track and only arrives now due to a race
        // condition. In this case we have updated the state already and don't want to
        // mess with it.
        if !is_current_track {
            return Ok(());
        }

        match event {
            PlayerEvent::EndOfTrack { .. } => {
                let next_track = self
                    .connect_state
                    .repeat_track()
                    .then(|| self.connect_state.current_track(|t| t.uri.clone()));

                self.handle_next(next_track)?
            }
            PlayerEvent::Loading { .. } => match self.play_status {
                SpircPlayStatus::LoadingPlay { position_ms } => {
                    self.connect_state
                        .update_position(position_ms, self.now_ms());
                    trace!("==> LoadingPlay");
                    self.forward_event(&PlayerEvent::BufferStart {});
                }
                SpircPlayStatus::LoadingPause { position_ms } => {
                    self.connect_state
                        .update_position(position_ms, self.now_ms());
                    trace!("==> LoadingPause");
                    self.forward_event(&PlayerEvent::BufferStart {});
                }
                _ => {
                    self.connect_state.update_position(0, self.now_ms());
                    trace!("==> Loading");
                    self.forward_event(&PlayerEvent::BufferStart {});
                }
            },
            PlayerEvent::Seeked { position_ms, .. } => {
                trace!("==> Seeked");
                self.connect_state
                    .update_position(position_ms, self.now_ms())
            }
            PlayerEvent::Playing { position_ms, .. }
            | PlayerEvent::PositionCorrection { position_ms, .. } => {
                self.forward_event(&PlayerEvent::BufferStop {});
                trace!("==> Playing");
                let new_nominal_start_time = self.now_ms() - position_ms as i64;
                match self.play_status {
                    SpircPlayStatus::Playing {
                        ref mut nominal_start_time,
                        ..
                    } => {
                        if (*nominal_start_time - new_nominal_start_time).abs() > 100 {
                            *nominal_start_time = new_nominal_start_time;
                            self.connect_state
                                .update_position(position_ms, self.now_ms());
                        } else {
                            return Ok(());
                        }
                    }
                    SpircPlayStatus::LoadingPlay { .. } | SpircPlayStatus::LoadingPause { .. } => {
                        self.connect_state
                            .update_position(position_ms, self.now_ms());
                        self.play_status = SpircPlayStatus::Playing {
                            nominal_start_time: new_nominal_start_time,
                            preloading_of_next_track_triggered: false,
                        };
                        self.forward_event(&PlayerEvent::BufferStop {});
                    }
                    _ => return Ok(()),
                }
            }
            PlayerEvent::Paused {
                position_ms: new_position_ms,
                ..
            } => {
                trace!("==> Paused");
                self.forward_event(&PlayerEvent::BufferStop {});
                match self.play_status {
                    SpircPlayStatus::Paused { .. } | SpircPlayStatus::Playing { .. } => {
                        self.connect_state
                            .update_position(new_position_ms, self.now_ms());
                    }
                    SpircPlayStatus::LoadingPlay { .. } | SpircPlayStatus::LoadingPause { .. } => {
                        self.connect_state
                            .update_position(new_position_ms, self.now_ms());
                    }
                    _ => return Ok(()),
                }

                self.play_status = SpircPlayStatus::Paused {
                    position_ms: new_position_ms,
                    preloading_of_next_track_triggered: false,
                };
            }
            PlayerEvent::Stopped { .. } => {
                trace!("==> Stopped");
                self.forward_event(&PlayerEvent::BufferStop {});
                match self.play_status {
                    SpircPlayStatus::Stopped => return Ok(()),
                    _ => self.play_status = SpircPlayStatus::Stopped,
                }
            }
            PlayerEvent::TimeToPreloadNextTrack { .. } => {
                self.handle_preload_next_track();
                return Ok(());
            }
            PlayerEvent::Unavailable { track_id, .. } => {
                self.handle_unavailable(&track_id)?;
                if self.connect_state.current_track(|t| &t.uri) == &track_id.to_uri() {
                    self.handle_next(None)?
                }
            }
            _ => return Ok(()),
        }

        self.update_state = true;
        Ok(())
    }

    async fn register_connection(&mut self, mut connection_id: String) -> Result<Option<Cluster>, Error> {
        while let Some(Some(Ok(newest))) = self.connection_id_update.next().now_or_never() {
            connection_id = newest;
        }
        let Some(generation) = self.session.dealer().connection_generation() else {
            return Ok(None);
        };
        self.record_cluster(None);
        self.connection_generation = generation;
        // Registration supplies the authoritative snapshot for the new socket.
        while self.connect_state_update.next().now_or_never().flatten().is_some() {}
        self.session.set_connection_id(&connection_id);
        self.update_state_for_publish();
        let started = tokio::time::Instant::now();
        info!(target: "PlaybackTrace", "connect_registration_started generation={generation}");

        let registration = self.connect_state.notify_new_device_appeared(&self.session).await;
        if self.session.dealer().connection_generation() != Some(generation) {
            return Ok(None);
        }
        let cluster = Cluster::parse_from_bytes(&registration?)
            .map_err(|_| SpircError::FailedDealerSetup)?;
        info!(target: "PlaybackTrace", "connect_registration_complete generation={generation} elapsed_ms={}",
            started.elapsed().as_millis());
        Ok(Some(cluster))
    }

    async fn handle_connection_id_update(&mut self, connection_id: String) -> Result<(), Error> {
        let reconnecting_local = self.connect_established && self.connect_state.is_active();
        let Some(cluster) = self.register_connection(connection_id).await? else {
            return Ok(());
        };
        self.record_cluster(Some(&cluster));
        self.connect_established = true;

        if reconnecting_local {
            if !cluster.active_device_id.is_empty() && cluster.active_device_id != self.session.device_id() {
                self.handle_stop();
                self.handle_lost_playback().await?;
            }
            // Re-register the same player without replaying the cluster's saved transfer data.
            return Ok(());
        }

        let same_session = cluster.player_state.session_id == self.session.session_id()
            || cluster.player_state.session_id.is_empty();
        if !cluster.active_device_id.is_empty() || !same_session {
            info!(
                "active device is <{}> with session <{}>",
                cluster.active_device_id, cluster.player_state.session_id
            );
            return Ok(());
        } else if cluster.transfer_data.is_empty() {
            debug!("got empty transfer state, do nothing");
            return Ok(());
        } else {
            info!(
                "trying to take over control automatically, session_id: {}",
                cluster.player_state.session_id
            )
        }

        match TransferState::parse_from_bytes(&cluster.transfer_data) {
            Ok(transfer_state) => self.handle_transfer(transfer_state)?,
            Err(why) => error!("failed to take over control: {why}"),
        }

        Ok(())
    }

    fn handle_user_attributes_update(&mut self, update: UserAttributesUpdate) {
        trace!("Received attributes update: {update:#?}");
        let attributes: UserAttributes = update
            .pairs
            .iter()
            .map(|(key, value)| (key.to_owned(), value.to_owned()))
            .collect();
        self.session.set_user_attributes(attributes)
    }

    fn handle_user_attributes_mutation(&mut self, mutation: UserAttributesMutation) {
        for attribute in mutation.fields.iter() {
            let key = &attribute.name;

            if key == "autoplay" && self.session.config().autoplay.is_some() {
                trace!("Autoplay override active. Ignoring mutation.");
                continue;
            }

            if let Some(old_value) = self.session.user_data().attributes.get(key) {
                let new_value = match old_value.as_ref() {
                    "0" => "1",
                    "1" => "0",
                    _ => old_value,
                };
                self.session.set_user_attribute(key, new_value);

                trace!("Received attribute mutation, {key} was {old_value} is now {new_value}");

                if key == "filter-explicit-content" && new_value == "1" {
                    self.player
                        .emit_filter_explicit_content_changed_event(matches!(new_value, "1"));
                }

                if key == "autoplay" && old_value != new_value {
                    self.player
                        .emit_auto_play_changed_event(matches!(new_value, "1"));

                    self.add_autoplay_resolving_when_required()
                }
            } else {
                trace!("Received attribute mutation for {key} but key was not found!");
            }
        }
    }

    fn record_cluster(&mut self, cluster: Option<&Cluster>) {
        self.record_remote_playback(cluster);
        self.connect_devices
            .record(self.connection_generation, cluster);
    }

    fn record_remote_playback(&self, cluster: Option<&Cluster>) {
        self.remote_playback.send_replace(Some(RemotePlaybackSnapshot {
            connection_generation: self.connection_generation,
            state: cluster.map_or(RemotePlaybackState::Unknown, |cluster| {
                RemotePlaybackState::from_cluster(cluster, self.session.device_id())
            }),
        }));
    }

    async fn handle_cluster_update(
        &mut self,
        mut cluster_update: ClusterUpdate,
    ) -> Result<(), Error> {
        if self.session.dealer().connection_generation() != Some(self.connection_generation) {
            return Ok(());
        }
        let reason = cluster_update.update_reason.enum_value();

        let device_ids = cluster_update.devices_that_changed.join(", ");
        note_local_peer(&cluster_update);
        debug!(
            "cluster update: {reason:?} from {device_ids}, active device: {}",
            cluster_update.cluster.active_device_id
        );

        if let Some(cluster) = cluster_update.cluster.take() {
            self.record_cluster(Some(&cluster));
            let became_inactive = self.connect_state.is_active()
                && !cluster.active_device_id.is_empty()
                && cluster.active_device_id != self.session.device_id();
            if became_inactive {
                info!("device became inactive");
                // musique: another device took playback over. Announcing this
                // device's (still active) state on the way out reached Spotify
                // after the takeover and handed playback straight back here.
                self.handle_lost_playback().await?;
                self.handle_stop();
            } else if self.connect_state.is_active() {
                // fixme: workaround fix, because of missing information why it behaves like it does
                //  background: when another device sends a connect-state update, some player's position de-syncs
                //  tried: providing session_id, playback_id, track-metadata "track_player"
                self.update_state = true;
            }
        } else {
            self.record_cluster(None);
        }

        Ok(())
    }

    async fn handle_connect_state_request(
        &mut self,
        (request, sender): RequestReply,
    ) -> Result<(), Error> {
        self.connect_state.set_last_command(request.clone());

        debug!(
            "handling: '{}' from {}",
            request.command, request.sent_by_device_id
        );

        // musique: the official Spotify app on this same phone mirrors whatever
        // plays here, and when the system pauses its mirror (one playing media
        // session at a time) it answers by pausing the active device - us,
        // mid-song. It never means it while we play.
        if matches!(request.command, Command::Pause(_))
            && self.connect_state.is_active()
            && local_peer_in(std::slice::from_ref(&request.sent_by_device_id))
        {
            info!("ignoring a pause from the Spotify app on this phone");
            // it is still trading places with us: keep its next moves covered too
            LOCAL_PEER_ACTIVITY_MS.store(unix_ms(), std::sync::atomic::Ordering::Relaxed);
            return sender.send(Reply::Success).map_err(Into::into);
        }

        let response = match self.handle_request(request).await {
            Ok(_) => Reply::Success,
            Err(why) => {
                error!("failed to handle request: {why}");
                Reply::Failure
            }
        };

        sender.send(response).map_err(Into::into)
    }

    async fn handle_request(&mut self, request: Request) -> Result<(), Error> {
        use Command::*;

        match request.command {
            // errors and unknown commands
            Transfer(transfer) if transfer.data.is_none() => {
                warn!("transfer endpoint didn't contain any data to transfer");
                Err(SpircError::NoData)?
            }
            Unknown(unknown) => Err(SpircError::UnknownEndpoint(unknown))?,
            // implicit update of the connect_state
            UpdateContext(update_context) => {
                if matches!(update_context.context.uri, Some(ref uri) if uri != self.connect_state.context_uri())
                {
                    debug!(
                        "ignoring context update for <{:?}>, because it isn't the current context <{}>",
                        update_context.context.uri,
                        self.connect_state.context_uri()
                    )
                } else {
                    self.context_resolver.add(ResolveContext::from_context(
                        update_context.context,
                        ContextType::Default,
                        ContextAction::Replace,
                    ))
                }
                return Ok(());
            }
            // modification and update of the connect_state
            Transfer(transfer) => {
                self.handle_transfer(transfer.data.expect("by condition checked"))?;
                return self.notify().await;
            }
            Play(mut play) => {
                if !self.connect_state.is_active() {
                    self.handle_activate()
                }

                let context = match play.context.uri {
                    Some(s) => PlayContext::Uri(s),
                    None if !play.context.pages.is_empty() => PlayContext::Tracks(
                        play.context
                            .pages
                            .iter()
                            .cloned()
                            .flat_map(|p| p.tracks)
                            .flat_map(|t| t.uri)
                            .collect(),
                    ),
                    None => Err(SpircError::NoUri("context"))?,
                };

                let context_options = play
                    .options
                    .player_options_override
                    .map(Into::into)
                    .map(LoadContextOptions::Options);

                let fallback_index = play
                    .options
                    .skip_to
                    .as_ref()
                    .and_then(|s| s.track_index)
                    .map(|i| i as usize);

                self.handle_load(
                    LoadRequest {
                        context,
                        options: LoadRequestOptions {
                            start_playing: true,
                            seek_to: play.options.seek_to.unwrap_or_default(),
                            playing_track: play.options.skip_to.and_then(|s| s.try_into().ok()),
                            context_options,
                        },
                    },
                    play.context.pages.pop(),
                    fallback_index,
                )
                .await?;

                self.connect_state.set_origin(play.play_origin)
            }
            Pause(_) => self.handle_pause(),
            SeekTo(seek_to) => {
                // for some reason the position is stored in value, not in position
                trace!("seek to {seek_to:?}");
                self.handle_seek(seek_to.value)
            }
            SetShufflingContext(shuffle) => self.handle_shuffle(shuffle.value)?,
            SetRepeatingContext(repeat_context) => {
                self.handle_repeat_context(repeat_context.value)?
            }
            SetRepeatingTrack(repeat_track) => self.handle_repeat_track(repeat_track.value),
            AddToQueue(add_to_queue) => {
                self.connect_state.add_to_queue(add_to_queue.track, true);
                self.emit_set_queue_event();
            }
            SetQueue(set_queue) => {
                self.connect_state.handle_set_queue(set_queue);
                self.emit_set_queue_event();
            }
            SetOptions(set_options) => {
                if let Some(repeat_context) = set_options.repeating_context {
                    self.handle_repeat_context(repeat_context)?
                }

                if let Some(repeat_track) = set_options.repeating_track {
                    self.handle_repeat_track(repeat_track)
                }

                let shuffle = set_options.shuffling_context;
                if let Some(shuffle) = shuffle {
                    self.handle_shuffle(shuffle)?;
                }
            }
            SkipNext(skip_next) => self.handle_next(skip_next.track.map(|t| t.uri))?,
            SkipPrev(_) => self.handle_prev()?,
            Resume(_) if matches!(self.play_status, SpircPlayStatus::Stopped) => {
                self.load_track(true, 0)?
            }
            Resume(_) => self.handle_play(),
        }

        self.update_state = true;
        Ok(())
    }

    fn handle_transfer(&mut self, mut transfer: TransferState) -> Result<(), Error> {
        let mut ctx_uri = match transfer.current_session.context.uri {
            None => Err(SpircError::NoUri("transfer context"))?,
            // can apparently happen when a state is transferred and was started with "uris" via the api
            Some(ref uri) if uri == "-" || uri.is_empty() => None,
            Some(ref uri) => Some(uri.clone()),
        };

        self.connect_state.reset_context(
            ctx_uri
                .as_deref()
                .map(ResetContext::WhenDifferent)
                .unwrap_or(ResetContext::Completely),
        );

        match self.connect_state.current_track_from_transfer(&transfer) {
            Err(why) => warn!("didn't find initial track: {why}"),
            Ok(track) => {
                debug!("found initial track <{}>", track.uri);
                self.connect_state.set_track(track)
            }
        };

        let autoplay = self.connect_state.current_track(|t| t.is_autoplay());
        if autoplay {
            ctx_uri = ctx_uri.map(|c| c.replace("station:", ""));
        }

        let fallback = self.connect_state.current_track(|t| &t.uri).clone();
        let load_from_context_uri = ctx_uri.is_some();

        match ctx_uri {
            Some(ref uri) => {
                self.context_resolver.add(ResolveContext::from_uri(
                    uri.clone(),
                    &fallback,
                    ContextType::Default,
                    ContextAction::Replace,
                ));
            }
            None => {
                let all_tracks = transfer
                    .current_session
                    .context
                    .pages
                    .iter()
                    .cloned()
                    .flat_map(|p| p.tracks)
                    .collect::<Vec<_>>();

                if !all_tracks.is_empty() {
                    self.load_context_from_tracks(all_tracks)?;
                } else {
                    warn!(
                        "tried to transfer with an invalid state, using fallback as ctx_uri ({fallback})"
                    );
                    ctx_uri = Some(fallback.clone())
                }
            }
        };

        self.handle_activate();

        let timestamp = self.now_ms();
        let state = &mut self.connect_state;
        state.handle_initial_transfer(&mut transfer, ctx_uri.clone());

        // adjust active context, so resolve knows for which context it should set up the state
        state.active_context = if autoplay {
            ContextType::Autoplay
        } else {
            ContextType::Default
        };

        // update position if the track continued playing
        let transfer_timestamp = transfer.playback.timestamp.unwrap_or_default();
        let position = match transfer.playback.position_as_of_timestamp {
            Some(position) if transfer.playback.is_paused.unwrap_or_default() => position.into(),
            // update position if the track continued playing
            Some(position) if position > 0 => {
                let time_since_position_update = timestamp - transfer_timestamp;
                i64::from(position) + time_since_position_update
            }
            _ => 0,
        };

        let is_playing = !transfer.playback.is_paused();

        if self.connect_state.current_track(|t| t.is_autoplay()) || autoplay {
            if let Some(ctx_uri) = ctx_uri {
                debug!("currently in autoplay context, async resolving autoplay for {ctx_uri}");
                self.context_resolver.add(ResolveContext::from_uri(
                    ctx_uri,
                    fallback,
                    ContextType::Autoplay,
                    ContextAction::Replace,
                ))
            } else {
                warn!("couldn't resolve autoplay context without a context uri");
            }
        }

        if load_from_context_uri {
            self.transfer_state = Some(transfer);
        } else {
            match self.connect_state.get_context(ContextType::Default) {
                Err(why) => {
                    warn!("continuing transfer in an unknown state. {why}");
                    self.transfer_state = Some(transfer);
                }
                Ok(ctx) => {
                    let idx = ConnectState::find_index_in_context(ctx, |pt| {
                        self.connect_state.current_track(|t| pt.uri == t.uri)
                    })?;
                    self.connect_state.reset_playback_to_position(Some(idx))?;
                }
            }
        }

        self.load_track(is_playing, position.try_into()?)
    }

    async fn handle_disconnect(&mut self) -> Result<(), Error> {
        self.context_resolver.clear();

        self.play_status = SpircPlayStatus::Stopped {};
        self.connect_state
            .update_position_in_relation(self.now_ms());
        self.prefetch_upcoming_tracks();
        self.update_state_for_publish();
        self.connect_state.send_state(&self.session).await?;

        let bytes = self.connect_state.became_inactive(&self.session).await?;
        if !bytes.is_empty()
            && let Ok(cluster) = Cluster::parse_from_bytes(&bytes)
            && (!cluster.device.is_empty() || !cluster.active_device_id.is_empty())
        {
            self.record_cluster(Some(&cluster));
        }

        self.player
            .emit_session_disconnected_event(self.session.connection_id(), self.session.username());

        Ok(())
    }

    /// Goes inactive because another device became the active one: unlike
    /// [Self::handle_disconnect] it never publishes this device as playing.
    async fn handle_lost_playback(&mut self) -> Result<(), Error> {
        self.context_resolver.clear();
        self.play_status = SpircPlayStatus::Stopped {};
        let bytes = self.connect_state.became_inactive(&self.session).await?;
        if !bytes.is_empty()
            && let Ok(cluster) = Cluster::parse_from_bytes(&bytes)
            && (!cluster.device.is_empty() || !cluster.active_device_id.is_empty())
        {
            self.record_cluster(Some(&cluster));
        }
        self.player
            .emit_session_disconnected_event(self.session.connection_id(), self.session.username());
        Ok(())
    }

    fn handle_stop(&mut self) {
        self.player.stop();
        self.connect_state.update_position(0, self.now_ms());
        self.connect_state.clear_next_tracks();

        if let Err(why) = self.connect_state.reset_playback_to_position(None) {
            warn!("failed filling up next_track during stopping: {why}")
        }
    }

    fn handle_activate(&mut self) {
        self.connect_state.set_active(true);
        self.player
            .emit_session_connected_event(self.session.connection_id(), self.session.username());
        self.player.emit_session_client_changed_event(
            self.session.client_id(),
            self.session.client_name(),
            self.session.client_brand_name(),
            self.session.client_model_name(),
        );

        self.player
            .emit_volume_changed_event(self.connect_state.device_info().volume as u16);

        self.player
            .emit_auto_play_changed_event(self.session.autoplay());

        self.player
            .emit_filter_explicit_content_changed_event(self.session.filter_explicit_content());

        self.player
            .emit_shuffle_changed_event(self.connect_state.shuffling_context());

        self.player.emit_repeat_changed_event(
            self.connect_state.repeat_context(),
            self.connect_state.repeat_track(),
        );
    }

    async fn handle_load(
        &mut self,
        cmd: LoadRequest,
        page: Option<ContextPage>,
        fallback_index: Option<usize>,
    ) -> Result<(), Error> {
        self.connect_state
            .reset_context(if let PlayContext::Uri(ref uri) = cmd.context {
                ResetContext::WhenDifferent(uri)
            } else {
                ResetContext::Completely
            });

        self.connect_state.reset_options();

        let autoplay = matches!(cmd.context_options, Some(LoadContextOptions::Autoplay));
        match cmd.context {
            PlayContext::Uri(uri) => {
                self.load_context_from_uri(uri, page.as_ref(), autoplay)
                    .await?
            }
            PlayContext::Tracks(tracks) => self.load_context_from_tracks(tracks)?,
        }

        let cmd_options = cmd.options;

        self.connect_state.set_active_context(ContextType::Default);

        // for play commands with skip by uid, the context of the command contains
        // tracks with uri and uid, so we merge the new context with the resolved/existing context
        self.connect_state.merge_context(page);

        // load here, so that we clear the queue only after we definitely retrieved a new context
        self.connect_state.clear_next_tracks();
        self.connect_state.clear_restrictions();

        debug!("play track <{:?}>", cmd_options.playing_track);

        let index = match cmd_options.playing_track {
            None => None,
            Some(ref playing_track) => Some(match playing_track {
                PlayingTrack::Index(i) => Ok(*i as usize),
                PlayingTrack::Uri(uri) => {
                    let ctx = self.connect_state.get_context(ContextType::Default)?;
                    ConnectState::find_index_in_context(ctx, |t| &t.uri == uri)
                }
                PlayingTrack::Uid(uid) => {
                    let ctx = self.connect_state.get_context(ContextType::Default)?;
                    ConnectState::find_index_in_context(ctx, |t| &t.uid == uid)
                }
            }),
        }
        .map(|i| {
            i.unwrap_or_else(|why| {
                warn!(
                    "Failed to resolve index by {:?}, using fallback index: {:?} (Error: {why})",
                    cmd_options.playing_track, fallback_index
                );
                fallback_index.unwrap_or_default()
            })
        });

        if let Some(LoadContextOptions::Options(ref options)) = cmd_options.context_options {
            debug!(
                "loading with shuffle: <{}>, repeat track: <{}> context: <{}>",
                options.shuffle, options.repeat, options.repeat_track
            );

            self.connect_state.set_shuffle(options.shuffle);
            self.connect_state.set_repeat_context(options.repeat);
            self.connect_state.set_repeat_track(options.repeat_track);
        }

        if matches!(cmd_options.context_options, Some(LoadContextOptions::Options(ref o)) if o.shuffle)
        {
            if let Some(index) = index {
                self.connect_state.set_current_track(index)?;
            } else {
                self.connect_state.set_current_track_random()?;
            }

            if self.context_resolver.has_next() {
                self.connect_state.update_queue_revision()
            } else {
                self.connect_state.shuffle_new()?;
                self.add_autoplay_resolving_when_required();
            }
        } else {
            self.connect_state
                .set_current_track(index.unwrap_or_default())?;
            self.connect_state.reset_playback_to_position(index)?;
            self.add_autoplay_resolving_when_required();
        }

        if self.connect_state.current_track(MessageField::is_some) {
            self.load_track(cmd_options.start_playing, cmd_options.seek_to)?;
        } else {
            info!("No active track, stopping");
            self.handle_stop()
        }

        Ok(())
    }

    async fn load_context_from_uri(
        &mut self,
        context_uri: String,
        page: Option<&ContextPage>,
        autoplay: bool,
    ) -> Result<(), Error> {
        if !self.connect_state.is_active() {
            self.handle_activate();
        }

        let update_context = if autoplay {
            ContextType::Autoplay
        } else {
            ContextType::Default
        };

        self.connect_state.set_active_context(update_context);

        let fallback = match page {
            // check that the uri is valid or the page has a valid uri that can be used
            Some(page) => match ConnectState::find_valid_uri(Some(&context_uri), Some(page)) {
                Some(ctx_uri) => ctx_uri,
                None => return Err(SpircError::InvalidUri(context_uri).into()),
            },
            // when there is no page, the uri should be valid
            None => &context_uri,
        };

        let current_context_uri = self.connect_state.context_uri();

        if current_context_uri == &context_uri && fallback == context_uri {
            debug!("context <{current_context_uri}> didn't change, no resolving required")
        } else {
            debug!("resolving context for load command");
            self.context_resolver.clear();
            self.context_resolver.add(ResolveContext::from_uri(
                &context_uri,
                fallback,
                update_context,
                ContextAction::Replace,
            ));
            let context = self.context_resolver.get_next_context(Vec::new).await;
            self.handle_next_context(context);
        }

        Ok(())
    }

    fn load_context_from_tracks(&mut self, tracks: impl Into<ContextPage>) -> Result<(), Error> {
        const WEB_API_URI: &str = "spotify:web-api";
        let ctx = Context {
            // by providing values for uri/url the player in the official client's isn't frozen
            uri: Some(WEB_API_URI.into()),
            url: Some(format!("context://{WEB_API_URI}")),
            pages: vec![tracks.into()],
            ..Default::default()
        };

        let _ = self
            .connect_state
            .update_context(ctx, ContextType::Default)?;

        self.emit_set_queue_event();

        Ok(())
    }

    fn handle_play(&mut self) {
        match self.play_status {
            SpircPlayStatus::Paused {
                position_ms,
                preloading_of_next_track_triggered,
            } => {
                self.player.play();
                self.connect_state
                    .update_position(position_ms, self.now_ms());
                self.play_status = SpircPlayStatus::Playing {
                    nominal_start_time: self.now_ms() - position_ms as i64,
                    preloading_of_next_track_triggered,
                };
            }
            SpircPlayStatus::LoadingPause { position_ms } => {
                self.player.play();
                self.play_status = SpircPlayStatus::LoadingPlay { position_ms };
            }
            _ => return,
        }

        // Synchronize the volume from the mixer. This is useful on
        // systems that can switch sources from and back to librespot.
        let current_volume = self.mixer.volume();
        self.set_volume(current_volume);
    }

    fn handle_play_pause(&mut self) {
        match self.play_status {
            SpircPlayStatus::Paused { .. } | SpircPlayStatus::LoadingPause { .. } => {
                self.handle_play()
            }
            SpircPlayStatus::Playing { .. } | SpircPlayStatus::LoadingPlay { .. } => {
                self.handle_pause()
            }
            _ => (),
        }
    }

    fn handle_pause(&mut self) {
        match self.play_status {
            SpircPlayStatus::Playing {
                nominal_start_time,
                preloading_of_next_track_triggered,
            } => {
                self.player.pause();
                let position_ms = (self.now_ms() - nominal_start_time) as u32;
                self.connect_state
                    .update_position(position_ms, self.now_ms());
                self.play_status = SpircPlayStatus::Paused {
                    position_ms,
                    preloading_of_next_track_triggered,
                };
            }
            SpircPlayStatus::LoadingPlay { position_ms } => {
                self.player.pause();
                self.play_status = SpircPlayStatus::LoadingPause { position_ms };
            }
            _ => (),
        }
    }

    fn handle_seek(&mut self, position_ms: u32) {
        let duration = self.connect_state.player().duration;
        if i64::from(position_ms) > duration {
            warn!("tried to seek to {position_ms}ms of {duration}ms");
            return;
        }

        self.connect_state
            .update_position(position_ms, self.now_ms());
        self.player.seek(position_ms);
        let now = self.now_ms();
        match self.play_status {
            SpircPlayStatus::Stopped => (),
            SpircPlayStatus::LoadingPause {
                position_ms: ref mut position,
            }
            | SpircPlayStatus::LoadingPlay {
                position_ms: ref mut position,
            }
            | SpircPlayStatus::Paused {
                position_ms: ref mut position,
                ..
            } => *position = position_ms,
            SpircPlayStatus::Playing {
                ref mut nominal_start_time,
                ..
            } => *nominal_start_time = now - position_ms as i64,
        };
    }

    fn handle_shuffle(&mut self, shuffle: bool) -> Result<(), Error> {
        self.player.emit_shuffle_changed_event(shuffle);
        self.connect_state.handle_shuffle(shuffle)
    }

    fn handle_repeat_context(&mut self, repeat: bool) -> Result<(), Error> {
        self.player
            .emit_repeat_changed_event(repeat, self.connect_state.repeat_track());
        self.connect_state.handle_set_repeat_context(repeat)
    }

    fn handle_repeat_track(&mut self, repeat: bool) {
        self.player
            .emit_repeat_changed_event(self.connect_state.repeat_context(), repeat);
        self.connect_state.set_repeat_track(repeat);
    }

    async fn handle_add_to_queue(&mut self, uri: SpotifyUri) {
        let track_uris: Vec<String> = match uri {
            SpotifyUri::Track { .. } | SpotifyUri::Episode { .. } => vec![uri.to_uri()],
            SpotifyUri::Album { .. } | SpotifyUri::Playlist { .. } => {
                match self.session.spclient().get_context(&uri.to_uri()).await {
                    Ok(context) => context
                        .pages
                        .iter()
                        .flat_map(|page| page.tracks.iter())
                        .filter_map(|track| track.uri.clone())
                        .collect(),
                    Err(e) => {
                        error!("failed to resolve context for {}: {e}", uri.item_type());
                        return;
                    }
                }
            }
            _ => return,
        };

        for track_uri in track_uris {
            let track = ProvidedTrack {
                uri: track_uri.clone(),
                ..Default::default()
            };
            self.connect_state.add_to_queue(track, true);
        }
        self.emit_set_queue_event();
    }

    // Added for Outify - Sets the queue without triggering a full context reload
    async fn handle_set_queue(
        &mut self,
        track_uris: Vec<SpotifyUri>,
        playing_track: Option<PlayingTrack>,
    ) -> Result<(), Error> {
        let position_ms = match self.play_status {
            SpircPlayStatus::Playing {
                nominal_start_time, ..
            } => (self.now_ms() - nominal_start_time) as u32,
            SpircPlayStatus::Paused { position_ms, .. } => position_ms,
            SpircPlayStatus::LoadingPlay { position_ms }
            | SpircPlayStatus::LoadingPause { position_ms } => position_ms,
            _ => 0,
        };

        let start_playing = matches!(
            self.play_status,
            SpircPlayStatus::Playing { .. } | SpircPlayStatus::LoadingPlay { .. }
        );

        let all_tracks: Vec<ProvidedTrack> = track_uris
            .into_iter()
            .map(|uri| ProvidedTrack {
                uri: uri.to_uri(),
                ..Default::default()
            })
            .collect();

        let (prev_tracks, next_tracks, target_index) = if let Some(playing_track) = playing_track {
            let idx = match playing_track {
                PlayingTrack::Index(i) => i as usize,
                PlayingTrack::Uri(ref uri) => {
                    all_tracks.iter().position(|t| &t.uri == uri).unwrap_or(0)
                }
                PlayingTrack::Uid(ref uid) => {
                    all_tracks.iter().position(|t| &t.uid == uid).unwrap_or(0)
                }
            };
            let (prev, next) = all_tracks.split_at(idx);
            (prev.to_vec(), next.to_vec(), Some(idx))
        } else {
            (vec![], all_tracks, None)
        };

        self.connect_state.clear_prev_track();
        self.connect_state.set_prev_tracks(prev_tracks);
        self.connect_state.clear_next_tracks();
        self.connect_state.set_next_tracks(next_tracks);

        if let Some(idx) = target_index {
            self.connect_state.set_current_track(idx)?;
            self.connect_state.fill_up_next_tracks()?;
            if start_playing {
                self.handle_play();
            }
            self.player.seek(position_ms);
        }

        self.emit_set_queue_event();
        Ok(())
    }

    // Lets the player prepare the next tracks, so that a skip starts playing at once. Each
    // call replaces the previous list, and the player keeps what it already has.
    fn prefetch_upcoming_tracks(&self) {
        let upcoming = if self.connect_state.is_active()
            && !matches!(self.play_status, SpircPlayStatus::Stopped)
        {
            self.connect_state.upcoming_tracks(PREFETCH_UPCOMING_TRACKS)
        } else {
            Vec::new()
        };
        self.player.prefetch(upcoming);
    }

    fn handle_preload_next_track(&mut self) {
        // Requests the player thread to preload the next track
        match self.play_status {
            SpircPlayStatus::Paused {
                ref mut preloading_of_next_track_triggered,
                ..
            }
            | SpircPlayStatus::Playing {
                ref mut preloading_of_next_track_triggered,
                ..
            } => {
                *preloading_of_next_track_triggered = true;
            }
            _ => (),
        }

        if let Some(track_id) = self.connect_state.preview_next_track() {
            self.player.preload(track_id);
        }
    }

    // Mark unavailable tracks so we can skip them later
    fn handle_unavailable(&mut self, track_id: &SpotifyUri) -> Result<(), Error> {
        self.connect_state.mark_unavailable(track_id)?;
        self.handle_preload_next_track();

        Ok(())
    }

    fn add_autoplay_resolving_when_required(&mut self) {
        let require_load_new = !self
            .connect_state
            .has_next_tracks(Some(CONTEXT_FETCH_THRESHOLD))
            && self.session.autoplay()
            && !self.connect_state.context_uri().is_empty();

        if !require_load_new {
            return;
        }

        let current_context = self.connect_state.context_uri();
        let fallback = self.connect_state.current_track(|t| &t.uri);

        let has_tracks = self
            .connect_state
            .get_context(ContextType::Autoplay)
            .map(|c| !c.tracks.is_empty())
            .unwrap_or_default();

        let resolve = ResolveContext::from_uri(
            current_context,
            fallback,
            ContextType::Autoplay,
            if has_tracks {
                ContextAction::Append
            } else {
                ContextAction::Replace
            },
        );

        self.context_resolver.add(resolve);
    }

    fn handle_next(&mut self, track_uri: Option<String>) -> Result<(), Error> {
        let continue_playing = self.connect_state.is_playing();

        let current_uri = self.connect_state.current_track(|t| &t.uri);
        let mut has_next_track =
            matches!(track_uri, Some(ref track_uri) if current_uri == track_uri);

        if !has_next_track {
            has_next_track = loop {
                let index = self.connect_state.next_track()?;

                let current_uri = self.connect_state.current_track(|t| &t.uri);
                if matches!(track_uri, Some(ref track_uri) if current_uri != track_uri) {
                    continue;
                } else {
                    break index.is_some();
                }
            };
        };

        if has_next_track {
            self.add_autoplay_resolving_when_required();
            self.load_track(continue_playing, 0)
        } else {
            info!("Not playing next track because there are no more tracks left in queue.");
            self.handle_stop();
            Ok(())
        }
    }

    fn handle_prev(&mut self) -> Result<(), Error> {
        // Previous behaves differently based on the position
        // Under 3s it goes to the previous song (starts playing)
        // Over 3s it seeks to zero (retains previous play status)
        if self.position() < 3000 {
            let repeat_context = self.connect_state.repeat_context();
            match self.connect_state.prev_track()? {
                None if repeat_context => self.connect_state.reset_playback_to_position(None)?,
                None => {
                    self.connect_state.reset_playback_to_position(None)?;
                    self.handle_stop()
                }
                Some(_) => self.load_track(self.connect_state.is_playing(), 0)?,
            }
        } else {
            self.handle_seek(0);
        }

        Ok(())
    }

    fn handle_volume_up(&mut self) {
        let volume = (self.connect_state.device_info().volume as u16)
            .saturating_add(self.connect_state.volume_step_size);

        self.set_volume(volume);
    }

    fn handle_volume_down(&mut self) {
        let volume = (self.connect_state.device_info().volume as u16)
            .saturating_sub(self.connect_state.volume_step_size);

        self.set_volume(volume);
    }

    fn handle_playlist_modification(
        &mut self,
        playlist_modification_info: PlaylistModificationInfo,
    ) -> Result<(), Error> {
        let uri = playlist_modification_info
            .uri
            .ok_or(SpircError::NoUri("playlist modification"))?;
        let uri = String::from_utf8(uri)?;

        if self.connect_state.context_uri() != &uri {
            debug!(
                "ignoring playlist modification update for playlist <{uri}>, because it isn't the current context"
            );
            return Ok(());
        }

        debug!("playlist modification for current context: {uri}");
        self.context_resolver.add(ResolveContext::from_uri(
            uri,
            self.connect_state.current_track(|t| &t.uri),
            ContextType::Default,
            ContextAction::Replace,
        ));

        Ok(())
    }

    async fn handle_session_update(&mut self, session_update: serde_json::Value) {
        // Read reasons as text: Spotify sends values missing from our protobuf enum.
        let reason = session_update
            .get("reason")
            .and_then(serde_json::Value::as_str);

        if let Some(session_id) = session_transfer_id(
            &session_update,
            self.session.device_id(),
            &self.session.session_id(),
        ) {
            info!(
                "session update: <{:?}> for self, current session_id {}, new session_id {}",
                reason,
                self.session.session_id(),
                session_id
            );

            self.session.set_session_id(session_id);
            self.connect_state.set_session_id(session_id.to_owned());

            // Transfer even if this device was already active in the old session.
            // The regular Transfer command intentionally ignores active devices.
            let device_id = self.session.device_id();
            if let Err(error) = self
                .session
                .spclient()
                .transfer(device_id, device_id, None)
                .await
            {
                error!("could not transfer playback after joining Jam {session_id}: {error}");
            }
        } else {
            debug!("session update: <{reason:?}> does not require a playback transfer");
        }

        // Jam pause is separate from is_paused (which may still describe the old
        // host playback state). Only control playback when we are the active host.
        if !self.connect_state.is_active() {
            return;
        }
        match (
            session_pause_state(&session_update, self.session.device_id()),
            &self.play_status,
        ) {
            (Some(true), SpircPlayStatus::Playing { .. } | SpircPlayStatus::LoadingPlay { .. }) => {
                self.handle_pause()
            }
            (
                Some(false),
                SpircPlayStatus::Paused { .. } | SpircPlayStatus::LoadingPause { .. },
            ) => self.handle_play(),
            // Missing flags, stopped playback and duplicate updates are no-ops.
            _ => return,
        }
        self.update_state = true;
    }

    fn position(&mut self) -> u32 {
        match self.play_status {
            SpircPlayStatus::Stopped => 0,
            SpircPlayStatus::LoadingPlay { position_ms }
            | SpircPlayStatus::LoadingPause { position_ms }
            | SpircPlayStatus::Paused { position_ms, .. } => position_ms,
            SpircPlayStatus::Playing {
                nominal_start_time, ..
            } => (self.now_ms() - nominal_start_time) as u32,
        }
    }

    fn load_track(&mut self, start_playing: bool, position_ms: u32) -> Result<(), Error> {
        if self.connect_state.current_track(MessageField::is_none) {
            debug!("current track is none, stopping playback");
            self.handle_stop();
            return Ok(());
        }

        let current_uri = self.connect_state.current_track(|t| &t.uri);
        let id = SpotifyUri::from_uri(current_uri)?;
        self.player.load(id, start_playing, position_ms);

        self.connect_state
            .update_position(position_ms, self.now_ms());
        if start_playing {
            self.play_status = SpircPlayStatus::LoadingPlay { position_ms };
        } else {
            self.play_status = SpircPlayStatus::LoadingPause { position_ms };
        }
        self.connect_state.set_status(&self.play_status);

        Ok(())
    }

    fn update_state_for_publish(&mut self) {
        self.connect_state.set_status(&self.play_status);

        if self.connect_state.is_playing() {
            self.connect_state
                .update_position_in_relation(self.now_ms());
        }

        self.connect_state.set_now(self.now_ms() as u64);
    }

    async fn notify(&mut self) -> Result<(), Error> {
        self.prefetch_upcoming_tracks();
        self.update_state_for_publish();
        if self.session.dealer().connection_generation() != Some(self.connection_generation) {
            return Ok(());
        }
        let bytes = tokio::select! {
            biased;
            id = self.connection_id_update.next() => {
                let id = id.ok_or_else(|| Error::unavailable("Connect connection stream ended"))??;
                return self.handle_connection_id_update(id).await;
            }
            response = self.connect_state.send_state(&self.session) => response?,
        };
        if self.session.dealer().connection_generation() == Some(self.connection_generation)
            && let Ok(cluster) = Cluster::parse_from_bytes(&bytes)
            && (!cluster.device.is_empty() || !cluster.active_device_id.is_empty())
        {
            self.record_cluster(Some(&cluster));
        }
        Ok(())
    }

    fn set_volume(&mut self, volume: u16) {
        debug!("SpircTask::set_volume({volume})");

        let old_volume = self.connect_state.device_info().volume;
        let new_volume = volume as u32;
        if old_volume != new_volume || self.mixer.volume() != volume {
            self.update_volume = true;

            self.connect_state.set_volume(new_volume);
            self.mixer.set_volume(volume);
            if let Some(cache) = self.session.cache() {
                cache.save_volume(volume)
            }
            if self.connect_state.is_active() {
                self.player.emit_volume_changed_event(volume);
            }
        }
    }
}

impl Drop for SpircTask {
    fn drop(&mut self) {
        debug!("drop Spirc[{}]", self.spirc_id);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{core::error::ErrorKind, protocol::connect::Capabilities};

    fn device(name: &str) -> DeviceInfo {
        DeviceInfo {
            name: name.into(),
            can_play: true,
            device_type: DeviceType::SPEAKER.into(),
            capabilities: MessageField::some(Capabilities {
                volume_steps: 64,
                ..Default::default()
            }),
            ..Default::default()
        }
    }

    fn cluster(active_device_id: &str, playing: bool, paused: bool) -> Cluster {
        Cluster {
            active_device_id: active_device_id.into(),
            device: [("speaker".into(), device("Speaker"))].into(),
            player_state: MessageField::some(PlayerState {
                is_playing: playing,
                is_paused: paused,
                ..Default::default()
            }),
            ..Default::default()
        }
    }

    #[test]
    fn connect_devices_visibility_and_restriction_match_connect_contract() {
        let visible = device("Speaker");
        assert!(ConnectDevices::is_visible(&visible));
        assert!(!ConnectDevices::is_restricted("speaker", &visible, "local"));

        let mut hidden = device("Hidden");
        hidden.capabilities.mut_or_insert_default().hidden = true;
        assert!(!ConnectDevices::is_visible(&hidden));

        let mut offline = device("Offline");
        offline.is_offline = true;
        assert!(!ConnectDevices::is_visible(&offline));

        let mut observer = device("Observer");
        observer.device_type = DeviceType::OBSERVER.into();
        assert!(!ConnectDevices::is_visible(&observer));

        let mut local_only = device("LocalOnly");
        local_only
            .capabilities
            .mut_or_insert_default()
            .restrict_to_local = true;
        assert!(!ConnectDevices::is_restricted(
            "local",
            &local_only,
            "local"
        ));
        assert!(ConnectDevices::is_restricted(
            "remote",
            &local_only,
            "local"
        ));

        let mut transfer_disallowed = device("Restricted");
        transfer_disallowed
            .disallow_transfer_reasons
            .push("restricted".into());
        assert!(ConnectDevices::is_restricted(
            "remote",
            &transfer_disallowed,
            "local"
        ));
    }

    #[test]
    fn cluster_roster_tracks_ownership_away_and_back_and_disconnects() {
        let (mut roster, rx) = ClusterRoster::new();
        assert!(rx.borrow().is_none());

        roster.record(1, Some(&cluster("speaker", true, false)));
        let first = rx.borrow().clone().unwrap();
        assert_eq!(first.active_device_id, "speaker");
        assert!(first.is_playing);
        assert_eq!(first.connection_generation, 1);
        assert_eq!(first.ownership_generation, 1);

        // Same owner with state update keeps ownership generation stable.
        roster.record(1, Some(&cluster("speaker", true, true)));
        let paused = rx.borrow().clone().unwrap();
        assert!(!paused.is_playing);
        assert_eq!(paused.ownership_generation, 1);

        // Moving away and back must bump ownership generation even on the same connection.
        roster.record(1, Some(&cluster("local", true, false)));
        let away = rx.borrow().clone().unwrap();
        assert_eq!(away.ownership_generation, 2);

        roster.record(1, Some(&cluster("speaker", true, false)));
        let back = rx.borrow().clone().unwrap();
        assert_eq!(back.ownership_generation, 3);

        roster.record(1, None);
        assert!(rx.borrow().is_none());

        roster.record(2, Some(&cluster("speaker", false, false)));
        let reconnected = rx.borrow().clone().unwrap();
        assert_eq!(reconnected.connection_generation, 2);
        assert!(reconnected.ownership_generation > back.ownership_generation);
    }

    #[tokio::test]
    async fn current_connect_devices_rejects_disconnected_and_stopped_runtimes() {
        let session = Session::new(Default::default(), None);
        let (mut roster, rx) = ClusterRoster::new();
        roster.record(1, Some(&cluster("speaker", true, false)));

        assert_eq!(
            read_connect_devices(&rx, &session).unwrap_err().kind,
            ErrorKind::Unavailable
        );

        session.shutdown();
        assert_eq!(
            read_connect_devices(&rx, &session).unwrap_err().kind,
            ErrorKind::Unavailable
        );
    }
}
