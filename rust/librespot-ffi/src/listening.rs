// Reports what we actually played to Spotify's listening history.
//
// Connect state (spirc) only tells Spotify what a device is doing right now.
// Recently played, the "Playlist name · 5 tracks played" rows in Recents, play
// counts and the year-end stats all come from a separate stream of events the
// official clients POST to the event service (gabo) when a track stops: one
// `RawCoreStream` per listen, carrying the track, how long it really played and
// the context (playlist / album / artist) it played from. librespot never sends
// those, which is why nothing played here showed up in the Spotify app.
//
// Ported from Musique desktop (src-tauri/src/playback/listening.rs). Listening
// time is the PCM handed to the Android output, so pause, seeks and buffering
// add nothing. The context comes from the Connect state itself (SetQueue
// events), so a play started from another device carries its context too.
//
// Field values and schema ids follow Spotify desktop 1.2.96 and librespot PR
// #1759, which confirmed against a real account that events shaped like this
// land in listening history. The protobufs are hand encoded (tiny `pb` module
// below) because librespot-protocol doesn't compile the event sender protos.

use std::io::Write;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime};

use flate2::{Compression, write::GzEncoder};
use librespot_core::{FileId, Session, SpotifyUri, config};
use librespot_metadata::audio::{AudioFileFormat, AudioFiles};
use librespot_playback::{SAMPLE_RATE, config::Bitrate, player::PlayerEvent};
use once_cell::sync::OnceCell;
use rand::RngCore;
use sha1::{Digest, Sha1};
use tokio::sync::mpsc;

// schema ids observed in spotify desktop 1.2.96.518. the receiver takes other
// values without complaint but history ingestion can quietly drop the event,
// so these stay pinned instead of tracking librespot's own version
const REPORTING_VERSION: &str = "1.2.96.518";
const REPORTING_VERSION_CODE: i64 = 129_600_518;
const REPORTING_CORE_VERSION: i64 = 6_005_400_000_002_005;
const REPORTING_SDK: &str =
    "0.9.4-rl-essopt-loginsend-onlinesend-bcdsend-heartbeat300.0s/30.0s-modern-payload125kB-batch100";

// what the app sends for Liked Songs. spotify's own context uri for it embeds
// the username, which only the session knows
const LIKED_SONGS: &str = "spotify:collection:tracks";

/// Frames (44.1 kHz) handed to the Android output. Written by the PCM sink.
pub static RENDERED_FRAMES: AtomicU64 = AtomicU64::new(0);

static TRACKER: OnceCell<ListenTracker> = OnceCell::new();

/// The process-wide tracker, its reporter started on first use.
pub fn tracker() -> Option<&'static ListenTracker> {
    let mut started = false;
    let tracker = TRACKER
        .get_or_try_init(|| {
            let rt = crate::TOKIO_RUNTIME.get().ok_or(())?;
            let (tx, rx) = mpsc::unbounded_channel();
            // a checkpoint left on disk means the last process died mid-listen
            // (swiped away, killed by the system): that listen still counts
            store::recover_checkpoint();
            rt.spawn(run_reporter(rx));
            started = true;
            Ok::<_, ()>(ListenTracker::with_channel(tx, Bitrate::Bitrate320))
        })
        .ok();
    if started {
        if let Some(rt) = crate::TOKIO_RUNTIME.get() {
            rt.spawn(async {
                let mut tick = tokio::time::interval(CHECKPOINT_EVERY);
                loop {
                    tick.tick().await;
                    if let Some(t) = TRACKER.get() {
                        t.checkpoint();
                    }
                }
            });
        }
    }
    tracker
}

/// How much listening a killed process can lose at most.
const CHECKPOINT_EVERY: Duration = Duration::from_secs(10);

// listen tracking

#[derive(Clone, Copy, PartialEq)]
enum End {
    TrackDone,
    EndPlay,
}

struct Listen {
    play_request_id: u64,
    uri: SpotifyUri,
    context: Option<String>,
    reason_start: &'static str,
    frames_at_start: u64,
    started_at: Option<SystemTime>,
    file: Option<(FileId, AudioFileFormat)>,
}

struct Report {
    uri: SpotifyUri,
    context: Option<String>,
    file: Option<(FileId, AudioFileFormat)>,
    reason_start: &'static str,
    reason_end: &'static str,
    started_at: SystemTime,
    ended_at: SystemTime,
    ms_played: u32,
}

enum Cmd {
    Report(Box<Report>),
    /// Report through this session from now on.
    Session(Session),
}

struct State {
    current: Option<Listen>,
    // the request that was just closed. spirc stops the player after
    // EndOfTrack, and that straggling Stopped must not open a fresh empty listen
    closed: Option<u64>,
    // (context uri, track uri) from the Connect state's last SetQueue
    context: Option<(String, Option<String>)>,
    // audio files of the last TrackChanged. a preloaded or repeated track skips
    // the Loading event, so TrackChanged can arrive before its listen opens
    last_files: Option<(SpotifyUri, AudioFiles)>,
    last_track_done: Option<Instant>,
    // a runtime rebuild is under way: the old player's teardown events are not
    // the end of the listen, and the new runtime picking the same track up
    // where it was carries the same listen on
    handover: bool,
    bitrate: Bitrate,
}

pub struct ListenTracker {
    state: Mutex<State>,
    tx: mpsc::UnboundedSender<Cmd>,
}

impl ListenTracker {
    fn with_channel(tx: mpsc::UnboundedSender<Cmd>, bitrate: Bitrate) -> Self {
        ListenTracker {
            state: Mutex::new(State {
                current: None,
                closed: None,
                context: None,
                last_files: None,
                last_track_done: None,
                handover: false,
                bitrate,
            }),
            tx,
        }
    }

    fn frames() -> u64 {
        RENDERED_FRAMES.load(Ordering::Relaxed)
    }

    /// Report through `session`, at `bitrate`, from now on.
    pub fn set_session(&self, session: Session, bitrate: Bitrate) {
        self.state.lock().unwrap().bitrate = bitrate;
        let _ = self.tx.send(Cmd::Session(session));
    }

    /// The runtime is about to be rebuilt; the listen in progress survives it.
    pub fn begin_handover(&self) {
        self.state.lock().unwrap().handover = true;
    }

    /// The rebuild is over (resumed or not): a later stop is a real stop.
    pub fn end_handover(&self) {
        let mut s = self.state.lock().unwrap();
        if s.handover {
            s.handover = false;
            // nothing took the listen over, so it ended where the old runtime died
            if s.current.is_some() {
                self.finish(&mut s, End::EndPlay);
            }
        }
    }

    /// Saves the listen in progress, as it would be reported if it ended now.
    fn checkpoint(&self) {
        let s = self.state.lock().unwrap();
        let Some(listen) = s.current.as_ref() else {
            store::clear_checkpoint();
            return;
        };
        let report = Self::report(listen, End::EndPlay);
        drop(s);
        match report {
            Some(report) => store::write_checkpoint(&report),
            None => store::clear_checkpoint(),
        }
    }

    fn report(listen: &Listen, end: End) -> Option<Report> {
        let frames = Self::frames().saturating_sub(listen.frames_at_start);
        let ms_played = (frames * 1000 / SAMPLE_RATE as u64).min(i32::MAX as u64) as u32;
        if ms_played == 0 {
            return None;
        }
        let ended_at = SystemTime::now();
        Some(Report {
            uri: listen.uri.clone(),
            context: listen.context.clone(),
            file: listen.file,
            reason_start: listen.reason_start,
            reason_end: match end {
                End::TrackDone => "trackdone",
                End::EndPlay => "endplay",
            },
            started_at: listen
                .started_at
                .unwrap_or_else(|| ended_at - Duration::from_millis(ms_played as u64)),
            ended_at,
            ms_played,
        })
    }

    pub fn on_event(&self, event: &PlayerEvent) {
        match event {
            PlayerEvent::Loading { play_request_id, track_id, .. } => {
                self.open(*play_request_id, track_id, false)
            }
            PlayerEvent::Playing { play_request_id, track_id, .. } => {
                self.open(*play_request_id, track_id, true)
            }
            PlayerEvent::TrackChanged { audio_item } => {
                let mut s = self.state.lock().unwrap();
                let order = format_order(s.bitrate);
                let file = pick_file(&order, &audio_item.files);
                if let Some(cur) = s.current.as_mut() {
                    if cur.uri == audio_item.track_id && cur.file.is_none() {
                        cur.file = file;
                    }
                }
                s.last_files = Some((audio_item.track_id.clone(), audio_item.files.clone()));
            }
            PlayerEvent::SetQueue { context_uri, current_track, .. } => {
                let mut s = self.state.lock().unwrap();
                let track = current_track.as_ref().map(|t| t.uri.clone());
                if let Some(cur) = s.current.as_mut() {
                    if cur.context.is_none() && track.as_deref() == Some(cur.uri.to_uri().as_str()) {
                        cur.context = usable_context(context_uri);
                    }
                }
                s.context = Some((context_uri.clone(), track));
            }
            PlayerEvent::EndOfTrack { play_request_id, .. } => {
                self.close_if(*play_request_id, Some(End::TrackDone))
            }
            PlayerEvent::Stopped { play_request_id, .. } => {
                self.close_if(*play_request_id, Some(End::EndPlay))
            }
            // nothing played, nothing to report
            PlayerEvent::Unavailable { play_request_id, .. } => self.close_if(*play_request_id, None),
            _ => {}
        }
    }

    fn open(&self, play_request_id: u64, track_id: &SpotifyUri, playing: bool) {
        let now = SystemTime::now();
        let mut s = self.state.lock().unwrap();
        let handover = std::mem::take(&mut s.handover);
        if !handover && s.closed == Some(play_request_id) {
            return;
        }
        if let Some(cur) = s.current.as_mut() {
            if handover && cur.uri == *track_id {
                cur.play_request_id = play_request_id;
            }
            if cur.play_request_id == play_request_id {
                if playing && cur.started_at.is_none() {
                    cur.started_at = Some(now);
                }
                return;
            }
        }
        // a new request took over, so whatever was playing ended here
        self.finish(&mut s, End::EndPlay);
        // only spotify audio goes to spotify's history, never local files
        if !matches!(track_id, SpotifyUri::Track { .. } | SpotifyUri::Episode { .. }) {
            return;
        }

        // the Connect state's current context. a SetQueue for a new context
        // can land just after the first Loading; the SetQueue arm fixes that up
        let context = s.context.as_ref().and_then(|(ctx, _)| usable_context(ctx));
        let reason_start = if s.last_track_done.is_some_and(|t| t.elapsed() < Duration::from_secs(30)) {
            "trackdone"
        } else {
            "playbtn"
        };
        let order = format_order(s.bitrate);
        let file = match &s.last_files {
            Some((uri, files)) if uri == track_id => pick_file(&order, files),
            _ => None,
        };
        s.current = Some(Listen {
            play_request_id,
            uri: track_id.clone(),
            context,
            reason_start,
            frames_at_start: Self::frames(),
            started_at: playing.then_some(now),
            file,
        });
    }

    fn close_if(&self, play_request_id: u64, end: Option<End>) {
        let mut s = self.state.lock().unwrap();
        if s.handover {
            // the old player shutting down; the new runtime decides
            return;
        }
        if s.current.as_ref().is_none_or(|c| c.play_request_id != play_request_id) {
            return;
        }
        match end {
            Some(end) => self.finish(&mut s, end),
            None => {
                s.current = None;
                s.closed = Some(play_request_id);
            }
        }
    }

    fn finish(&self, s: &mut State, end: End) {
        let Some(listen) = s.current.take() else { return };
        s.closed = Some(listen.play_request_id);
        s.last_track_done = (end == End::TrackDone).then(Instant::now);

        let report = Self::report(&listen, end);
        store::clear_checkpoint();
        let Some(report) = report else { return };
        if let Err(mpsc::error::SendError(Cmd::Report(report))) = self.tx.send(Cmd::Report(Box::new(report))) {
            warn!("listening: reporter is gone, keeping the listen for later");
            store::push_outbox(&report);
        }
    }
}

/// A context Spotify's history understands, or none (a plain track play).
fn usable_context(context: &str) -> Option<String> {
    (context.starts_with("spotify:") && context.len() > "spotify:".len()
        // a queue of loose tracks is not a context
        && !context.starts_with("spotify:track:"))
    .then(|| context.to_owned())
}

// reporter

async fn run_reporter(mut rx: mpsc::UnboundedReceiver<Cmd>) {
    let mut session: Option<Session> = None;
    let mut sender = EventSender::new();
    // undelivered listens (no network, no session, killed process) wait on disk
    // and go out as soon as a session can carry them, oldest first
    let mut retry = tokio::time::interval(Duration::from_secs(120));
    loop {
        let cmd = tokio::select! {
            cmd = rx.recv() => match cmd {
                Some(cmd) => Some(cmd),
                None => return,
            },
            _ = retry.tick() => None,
        };
        match cmd {
            Some(Cmd::Session(next)) => session = Some(next),
            Some(Cmd::Report(report)) => {
                let Some(current) = session.as_ref() else {
                    warn!("listening: no session yet, keeping {} for later", report.uri.to_uri());
                    store::push_outbox(&report);
                    continue;
                };
                if !deliver(&mut sender, current, &report).await {
                    store::push_outbox(&report);
                    continue;
                }
            }
            None => {}
        }
        if let Some(current) = session.as_ref() {
            for report in store::take_outbox() {
                if !deliver(&mut sender, current, &report).await {
                    store::push_outbox(&report);
                }
            }
        }
    }
}

/// true once Spotify has the listen (or rejected it for good, so it never loops).
async fn deliver(sender: &mut EventSender, session: &Session, report: &Report) -> bool {
    let sent = tokio::time::timeout(Duration::from_secs(60), sender.send(session, report)).await;
    match sent {
        Ok(Ok(())) => {
            info!(
                "listening: submitted {} ({} ms) from {}",
                report.uri.to_uri(),
                report.ms_played,
                report.context.as_deref().unwrap_or("no context"),
            );
            true
        }
        Ok(Err(e)) if e.starts_with("event rejected") => {
            warn!("listening: report for {} rejected for good: {e}", report.uri.to_uri());
            true
        }
        Ok(Err(e)) => {
            warn!("listening: report for {} failed, will retry: {e}", report.uri.to_uri());
            false
        }
        Err(_) => {
            warn!("listening: report for {} timed out, will retry", report.uri.to_uri());
            false
        }
    }
}

/// Listens that are not delivered yet, kept in the app's files dir.
mod store {
    use super::{Report, millis};
    use librespot_core::{FileId, SpotifyUri};
    use librespot_metadata::audio::AudioFileFormat;
    use serde::{Deserialize, Serialize};
    use std::io::Write;
    use std::path::PathBuf;
    use std::sync::Mutex;
    use std::time::{Duration, SystemTime, UNIX_EPOCH};

    const OUTBOX: &str = "listen_outbox.jsonl";
    const CHECKPOINT: &str = "listen_current.json";
    /// Spotify ignores very old listens anyway; never let the outbox grow forever.
    const MAX_OUTBOX: usize = 2000;
    static LOCK: Mutex<()> = Mutex::new(());

    #[derive(Serialize, Deserialize)]
    struct Stored {
        uri: String,
        context: Option<String>,
        file: Option<(String, u8)>,
        reason_start: String,
        reason_end: String,
        started_ms: i64,
        ended_ms: i64,
        ms_played: u32,
    }

    fn path(name: &str) -> Option<PathBuf> {
        crate::FILES_DIR.get().map(|dir| dir.join(name))
    }

    fn format_code(format: AudioFileFormat) -> u8 {
        use AudioFileFormat::*;
        match format {
            OGG_VORBIS_96 => 0,
            OGG_VORBIS_160 => 1,
            MP3_256 => 3,
            MP3_320 => 4,
            MP3_160 => 5,
            MP3_96 => 6,
            _ => 2,
        }
    }

    fn reason(value: &str) -> &'static str {
        match value {
            "trackdone" => "trackdone",
            "endplay" => "endplay",
            _ => "playbtn",
        }
    }

    fn time(ms: i64) -> SystemTime {
        UNIX_EPOCH + Duration::from_millis(ms.max(0) as u64)
    }

    fn encode(report: &Report) -> Option<String> {
        serde_json::to_string(&Stored {
            uri: report.uri.to_uri(),
            context: report.context.clone(),
            file: report.file.map(|(id, f)| (super::hex_encode(&id.0), format_code(f))),
            reason_start: report.reason_start.to_owned(),
            reason_end: report.reason_end.to_owned(),
            started_ms: millis(report.started_at),
            ended_ms: millis(report.ended_at),
            ms_played: report.ms_played,
        })
        .ok()
    }

    fn decode(line: &str) -> Option<Report> {
        let s: Stored = serde_json::from_str(line).ok()?;
        let file = s.file.and_then(|(hex, code)| {
            let bytes: [u8; 20] = super::hex_decode(&hex)?.try_into().ok()?;
            let format = AudioFileFormat::try_from(code as i32).ok()?;
            Some((FileId(bytes), format))
        });
        Some(Report {
            uri: SpotifyUri::from_uri(&s.uri).ok()?,
            context: s.context,
            file,
            reason_start: reason(&s.reason_start),
            reason_end: reason(&s.reason_end),
            started_at: time(s.started_ms),
            ended_at: time(s.ended_ms),
            ms_played: s.ms_played,
        })
    }

    pub fn push_outbox(report: &Report) {
        let (Some(path), Some(line)) = (path(OUTBOX), encode(report)) else { return };
        let _guard = LOCK.lock().unwrap();
        let count = std::fs::read_to_string(&path).map(|s| s.lines().count()).unwrap_or(0);
        if count >= MAX_OUTBOX {
            warn!("listening: outbox full, dropping {}", report.uri.to_uri());
            return;
        }
        let written = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path)
            .and_then(|mut f| writeln!(f, "{line}"));
        if let Err(e) = written {
            warn!("listening: cannot keep {} for later: {e}", report.uri.to_uri());
        }
    }

    pub fn take_outbox() -> Vec<Report> {
        let Some(path) = path(OUTBOX) else { return Vec::new() };
        let _guard = LOCK.lock().unwrap();
        let Ok(text) = std::fs::read_to_string(&path) else { return Vec::new() };
        let _ = std::fs::remove_file(&path);
        let reports: Vec<Report> = text.lines().filter_map(decode).collect();
        if !reports.is_empty() {
            info!("listening: retrying {} undelivered listens", reports.len());
        }
        reports
    }

    pub fn write_checkpoint(report: &Report) {
        let (Some(path), Some(line)) = (path(CHECKPOINT), encode(report)) else { return };
        let tmp = path.with_extension("tmp");
        if std::fs::write(&tmp, line).is_ok() {
            let _ = std::fs::rename(&tmp, &path);
        }
    }

    pub fn clear_checkpoint() {
        if let Some(path) = path(CHECKPOINT) {
            let _ = std::fs::remove_file(path);
        }
    }

    pub fn recover_checkpoint() {
        let Some(path) = path(CHECKPOINT) else { return };
        let Ok(text) = std::fs::read_to_string(&path) else { return };
        let _ = std::fs::remove_file(&path);
        if let Some(report) = decode(&text) {
            info!("listening: recovered {} ({} ms) from a killed session", report.uri.to_uri(), report.ms_played);
            push_outbox(&report);
        }
    }
}

struct EventSender {
    app_session_id: [u8; 16],
    sequence_id: [u8; 20],
    sequence: i64,
    clock: Instant,
}

impl EventSender {
    fn new() -> Self {
        let mut app_session_id = [0u8; 16];
        let mut sequence_id = [0u8; 20];
        rand::rng().fill_bytes(&mut app_session_id);
        rand::rng().fill_bytes(&mut sequence_id);
        EventSender { app_session_id, sequence_id, sequence: 0, clock: Instant::now() }
    }

    async fn send(&mut self, session: &Session, report: &Report) -> Result<(), String> {
        // the track's audio identity. history ingestion expects it; if the
        // lookup fails the event still goes out and spotify decides
        let audio_id = match session.spclient().get_audio_files_metadata(&report.uri).await {
            Ok(bytes) => pb::find_bytes(&bytes, 4).map(<[u8]>::to_vec),
            Err(e) => {
                warn!("listening: audio files lookup failed for {}: {e}", report.uri.to_uri());
                None
            }
        };
        let content_uri = report.uri.to_uri();
        let play_context = match report.context.as_deref() {
            Some(LIKED_SONGS) => format!("spotify:user:{}:collection", session.username()),
            Some(ctx) => ctx.to_string(),
            None => content_uri.clone(),
        };

        let message = raw_core_stream(report, &content_uri, &play_context, audio_id.as_deref(), &self.app_session_id);
        self.sequence += 1;
        let body = gzip(&self.envelope(session, report, message))?;

        // a transient rejection is retried with the SAME bytes (same sequence
        // number), so a retry can never turn into a second listen
        for attempt in 0..3u32 {
            let response = session
                .spclient()
                .publish_events(&body)
                .await
                .map_err(|e| e.to_string())?;
            match rejection(&response) {
                None => return Ok(()),
                Some((true, reason)) if attempt < 2 => {
                    warn!("listening: transient rejection (reason {reason}), retrying");
                    tokio::time::sleep(Duration::from_secs(1 << attempt)).await;
                }
                Some((_, reason)) => return Err(format!("event rejected, reason {reason}")),
            }
        }
        unreachable!()
    }

    fn envelope(&self, session: &Session, report: &Report, message: Vec<u8>) -> Vec<u8> {
        use pb::Msg;
        let fragment = |name: &str, data: Vec<u8>| Msg::new().str(1, name).bytes(2, &data);
        let client_id = hex_decode(&session.client_id()).unwrap_or_default();
        let installation_id = &Sha1::digest(session.device_id().as_bytes())[..16];

        let envelope = Msg::new()
            .str(2, "RawCoreStream")
            .msg(3, fragment("message", message))
            .msg(3, fragment("context_client_id", Msg::new().bytes(1, &client_id).finish()))
            .msg(3, fragment("context_installation_id", Msg::new().bytes(1, installation_id).finish()))
            .msg(3, fragment(
                "context_application_desktop",
                Msg::new()
                    .str(1, REPORTING_VERSION)
                    .int(2, REPORTING_VERSION_CODE)
                    .bytes(3, &self.app_session_id)
                    .finish(),
            ))
            .msg(3, fragment(
                "context_device_desktop",
                Msg::new()
                    .str(1, config::OS)
                    .str(2, "librespot")
                    .str(3, "librespot")
                    .str(4, session.device_id())
                    .str(5, &config::os_version())
                    .finish(),
            ))
            .msg(3, fragment("context_time", Msg::new().int(1, millis(report.ended_at)).finish()))
            .msg(3, fragment(
                "context_monotonic_clock",
                Msg::new().int(1, 1).int(2, self.clock.elapsed().as_millis() as i64).finish(),
            ))
            .msg(3, fragment(
                "context_sdk",
                Msg::new().str(1, REPORTING_SDK).str(2, "cpp").finish(),
            ))
            .msg(3, Msg::new().str(1, "context_client_context_id"))
            .bytes(4, &self.sequence_id)
            .int(5, self.sequence);

        // PublishEventsRequest { repeated EventEnvelope event = 1 }
        Msg::new().msg(1, envelope).finish()
    }
}

// same preference order the player uses to pick a file for each bitrate, so
// the reported file is the one that actually streamed
fn format_order(bitrate: Bitrate) -> [AudioFileFormat; 7] {
    use AudioFileFormat::*;
    match bitrate {
        Bitrate::Bitrate96 => [OGG_VORBIS_96, MP3_96, OGG_VORBIS_160, MP3_160, MP3_256, OGG_VORBIS_320, MP3_320],
        Bitrate::Bitrate160 => [OGG_VORBIS_160, MP3_160, OGG_VORBIS_96, MP3_96, MP3_256, OGG_VORBIS_320, MP3_320],
        Bitrate::Bitrate320 => [OGG_VORBIS_320, MP3_320, MP3_256, OGG_VORBIS_160, MP3_160, OGG_VORBIS_96, MP3_96],
    }
}

fn pick_file(order: &[AudioFileFormat], files: &AudioFiles) -> Option<(FileId, AudioFileFormat)> {
    order.iter().find_map(|f| files.get(f).map(|id| (*id, *f)))
}

fn format_label(format: AudioFileFormat) -> &'static str {
    match format {
        AudioFileFormat::OGG_VORBIS_96 => "Vorbis 96 kbps",
        AudioFileFormat::OGG_VORBIS_160 => "Vorbis 160 kbps",
        AudioFileFormat::MP3_96 => "MP3 96 kbps",
        AudioFileFormat::MP3_160 => "MP3 160 kbps",
        AudioFileFormat::MP3_256 => "MP3 256 kbps",
        AudioFileFormat::MP3_320 => "MP3 320 kbps",
        _ => "Vorbis 320 kbps",
    }
}

// RawCoreStream (proto2, field numbers from desktop 1.2.96.518)
fn raw_core_stream(
    r: &Report,
    content_uri: &str,
    play_context: &str,
    audio_id: Option<&[u8]>,
    app_session_id: &[u8],
) -> Vec<u8> {
    let played = r.ms_played as i64;
    let mut m = pb::Msg::new()
        .bytes(1, &random_id())
        .bytes(2, &[0u8; 16])
        .str(3, "");
    if let Some((file_id, _)) = r.file {
        m = m.bytes(4, &file_id.0);
    }
    m = m
        .str(5, "audio")
        .str(9, "librespot")
        .str(10, r.reason_start)
        .str(11, "librespot")
        .str(12, r.reason_end)
        .int(13, millis(r.started_at))
        .int(14, played)
        .int(15, played)
        .int(16, 0)
        .int(17, 0)
        .int(19, 0)
        .bool(20, false)
        .str(22, format_label(r.file.map_or(AudioFileFormat::OGG_VORBIS_320, |f| f.1)))
        .str(23, play_context)
        .str(24, content_uri)
        .str(25, "")
        .bool(26, false)
        .bool(27, false)
        .str(28, "context")
        .str(29, "unknown")
        .str(32, "none")
        .int(37, REPORTING_CORE_VERSION)
        .str(38, "full")
        .bool(39, true)
        .int(40, 0)
        .bool(42, false)
        .bool(43, false)
        .str(44, "local")
        .str(45, "boombox")
        .int(46, 0)
        .int(50, 0)
        .int(51, 0)
        .bytes(53, &random_id())
        .int(56, millis(r.ended_at))
        .str(59, &hex_encode(app_session_id));
    if let Some(id) = audio_id.filter(|id| !id.is_empty()) {
        m = m.bytes(63, hex_encode(id).as_bytes());
    }
    m.int(67, 0)
        .str(69, "boombox")
        .str(71, "context-player")
        .str(78, "librespot")
        .str(79, "librespot")
        .str(80, "computer")
        .finish()
}

// PublishEventsResponse { repeated EventError error = 1 { index = 1; transient = 2; reason = 3 } }
// -> (transient, reason) of the first error, None when the event was accepted
fn rejection(response: &[u8]) -> Option<(bool, u64)> {
    let error = pb::find_bytes(response, 1)?;
    let fields = pb::fields(error).unwrap_or_default();
    let varint = |n| fields.iter().find_map(|(f, v)| match v {
        pb::Value::Varint(x) if *f == n => Some(*x),
        _ => None,
    });
    Some((varint(2).unwrap_or(0) != 0, varint(3).unwrap_or(0)))
}

fn gzip(data: &[u8]) -> Result<Vec<u8>, String> {
    let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
    encoder.write_all(data).map_err(|e| e.to_string())?;
    encoder.finish().map_err(|e| e.to_string())
}

fn millis(t: SystemTime) -> i64 {
    t.duration_since(SystemTime::UNIX_EPOCH).unwrap_or_default().as_millis() as i64
}

// random uuid v4 bytes
fn random_id() -> [u8; 16] {
    let mut id = [0u8; 16];
    rand::rng().fill_bytes(&mut id);
    id[6] = (id[6] & 0x0f) | 0x40;
    id[8] = (id[8] & 0x3f) | 0x80;
    id
}

fn hex_encode(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push(DIGITS[(b >> 4) as usize] as char);
        s.push(DIGITS[(b & 0x0f) as usize] as char);
    }
    s
}

fn hex_decode(s: &str) -> Option<Vec<u8>> {
    if s.len() % 2 != 0 {
        return None;
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(s.get(i..i + 2)?, 16).ok())
        .collect()
}

// just enough protobuf to write the event messages and read two fields back
pub(crate) mod pb {
    #[derive(Default)]
    pub struct Msg(Vec<u8>);

    impl Msg {
        pub fn new() -> Self {
            Msg::default()
        }

        fn varint(&mut self, mut v: u64) {
            while v >= 0x80 {
                self.0.push(v as u8 | 0x80);
                v >>= 7;
            }
            self.0.push(v as u8);
        }

        fn key(&mut self, field: u32, wire_type: u8) {
            self.varint(((field as u64) << 3) | wire_type as u64);
        }

        pub fn int(mut self, field: u32, v: i64) -> Self {
            self.key(field, 0);
            self.varint(v as u64);
            self
        }

        pub fn bool(self, field: u32, v: bool) -> Self {
            self.int(field, v as i64)
        }

        pub fn bytes(mut self, field: u32, v: &[u8]) -> Self {
            self.key(field, 2);
            self.varint(v.len() as u64);
            self.0.extend_from_slice(v);
            self
        }

        pub fn str(self, field: u32, v: &str) -> Self {
            self.bytes(field, v.as_bytes())
        }

        pub fn msg(self, field: u32, m: Msg) -> Self {
            self.bytes(field, &m.0)
        }

        pub fn finish(self) -> Vec<u8> {
            self.0
        }
    }

    pub enum Value<'a> {
        Varint(u64),
        Bytes(&'a [u8]),
        Fixed,
    }

    fn read_varint(buf: &[u8], pos: &mut usize) -> Option<u64> {
        let mut v = 0u64;
        for shift in (0..64).step_by(7) {
            let b = *buf.get(*pos)?;
            *pos += 1;
            v |= ((b & 0x7f) as u64) << shift;
            if b < 0x80 {
                return Some(v);
            }
        }
        None
    }

    /// Top-level fields of a message, or None when it's malformed.
    pub fn fields(buf: &[u8]) -> Option<Vec<(u32, Value<'_>)>> {
        let mut out = Vec::new();
        let mut pos = 0;
        while pos < buf.len() {
            let key = read_varint(buf, &mut pos)?;
            let field = (key >> 3) as u32;
            let value = match key & 7 {
                0 => Value::Varint(read_varint(buf, &mut pos)?),
                1 | 5 => {
                    pos += if key & 7 == 1 { 8 } else { 4 };
                    Value::Fixed
                }
                2 => {
                    let len = read_varint(buf, &mut pos)? as usize;
                    let end = pos.checked_add(len).filter(|&e| e <= buf.len())?;
                    let bytes = &buf[pos..end];
                    pos = end;
                    Value::Bytes(bytes)
                }
                _ => return None,
            };
            out.push((field, value));
        }
        (pos == buf.len()).then_some(out)
    }

    pub fn find_bytes(buf: &[u8], field: u32) -> Option<&[u8]> {
        fields(buf)?.into_iter().find_map(|(f, v)| match v {
            Value::Bytes(b) if f == field => Some(b),
            _ => None,
        })
    }
}

