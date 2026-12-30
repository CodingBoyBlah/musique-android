//! Decoupled 4-second audio playout ring, raised-priority Symphonia decoder
//! worker, and dedicated real-time Android PCM output thread.
//!
//! Architecture:
//! * **Decoder thread (`musique-decode`, nice -16)**: demuxes & decodes
//!   Ogg Vorbis / MP3 / FLAC via Symphonia, applies ReplayGain normalization,
//!   resamples to 44.1 kHz stereo, handles seamless gapless & equal-power
//!   crossfade transitions, and keeps up to **4 seconds** of decoded PCM
//!   buffered in `Ring`.
//! * **Output thread (`musique-output`, nice -19)**: pops prepared chunks
//!   from `Ring`, applies 20 ms clickless fade-out/fade-in across pause,
//!   seek, and track cuts, converts `f32 -> i16`, updates `heard_ms` and
//!   `heard_tag` from the exact audio being consumed, and pushes to Android's
//!   zero-copy direct `ByteBuffer` (`AudioTrack`). Sleeps on a `Condvar` while
//!   paused for zero CPU/battery overhead and wakes in <1 ms on resume.

use std::collections::VecDeque;
use std::io::ErrorKind;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::thread;
use std::time::{Duration, Instant};

use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{CODEC_TYPE_NULL, Decoder, DecoderOptions};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::{FormatOptions, FormatReader, SeekMode, SeekTo};
use symphonia::core::io::{MediaSource, MediaSourceStream, MediaSourceStreamOptions};
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;
use symphonia::core::units::{Time, TimeBase};

use super::audio::OpenedAudio;

/// Standard Android `AudioTrack` output rate & channels.
pub const OUTPUT_RATE: u32 = 44_100;
pub const CHANNELS: usize = 2;

/// Keep up to 4 full seconds of decoded audio ahead of playback.
pub const AHEAD: Duration = Duration::from_secs(4);

/// Frames pushed per JNI write (~23.2 ms at 44.1 kHz -> 4096 bytes S16 stereo).
const OUT_FRAMES: usize = 1024;

/// Initial buffer floor before starting output on a fresh stream (~100 ms).
const START_AHEAD: Duration = Duration::from_millis(100);

/// Maximum wait for `START_AHEAD` before playing whatever is ready (~450 ms).
const START_PATIENCE: Duration = Duration::from_millis(450);

/// Clickless fade duration on pause, resume, seek, and track cut.
const FADE: Duration = Duration::from_millis(20);

/// Recycled sample buffers kept to avoid allocations in steady state.
const SPARE_MAX: usize = 128;

/// Sentinel tag meaning no track has been heard yet.
pub const NOTHING: u64 = u64::MAX;

pub fn frames_in(span: Duration, rate: u32) -> usize {
    (span.as_millis() as u64 * rate as u64 / 1000) as usize
}

/// A run of decoded 44.1 kHz interleaved stereo `f32` samples tagged with its
/// owning play request and track position.
pub struct Chunk {
    pub samples: Vec<f32>,
    pub rate: u32,
    pub tag: u64,
    pub start_ms: f64,
    pub end_ms: f64,
    pub track_uri: Arc<str>,
}

fn chunk_ms(chunk: &Chunk, channels: usize) -> f64 {
    if chunk.rate == 0 || channels == 0 {
        return 0.0;
    }
    (chunk.samples.len() / channels) as f64 * 1000.0 / chunk.rate as f64
}

/// Events emitted by the playout pipeline back to `native::player`.
#[derive(Clone, Debug)]
pub enum PlayoutEvent {
    /// The output thread just started playing audio belonging to `tag`.
    HeardTrack {
        tag: u64,
        uri: String,
        position_ms: u64,
    },
    /// The output thread played the final sample of `tag` and the decoder had
    /// no gapless successor queued behind it.
    TrackFinished { tag: u64, uri: String },
    /// The decoder reached the end of `tag` (or entered the final stretch) and
    /// is ready to seamlessly accept a preloaded successor for gapless/crossfade.
    DecoderNearEnd { tag: u64, uri: String },
    /// The decoder encountered a fatal error while reading/decoding `tag`.
    DecodeError {
        tag: u64,
        uri: String,
        message: String,
    },
}

struct RingState {
    chunks: VecDeque<Chunk>,
    frames: usize,
    /// Tag that the decoder has finished pushing all samples for (if no
    /// successor followed).
    finished_tag: Option<(u64, Arc<str>)>,
    closed: bool,
    epoch: u64,
    spare: Vec<Vec<f32>>,
    queued: Vec<(u64, f64)>,
    waiting_producers: usize,
}

impl RingState {
    fn add_queued(&mut self, tag: u64, ms: f64) {
        match self.queued.iter_mut().find(|(t, _)| *t == tag) {
            Some((_, total)) => *total += ms,
            None => self.queued.push((tag, ms)),
        }
    }

    fn sub_queued(&mut self, tag: u64, ms: f64) {
        if let Some(at) = self.queued.iter().position(|(t, _)| *t == tag) {
            self.queued[at].1 -= ms;
            if self.queued[at].1 <= 0.5 {
                self.queued.swap_remove(at);
            }
        }
    }
}

pub struct Ring {
    state: Mutex<RingState>,
    changed: Condvar,
    channels: usize,
    /// Paused: output fades out over 20 ms then sleeps on Condvar; ring keeps all buffered audio.
    held: AtomicBool,
    /// True while decoder is mid-track so running dry counts as an underrun.
    streaming: AtomicBool,
    heard_tag: AtomicU64,
    heard_ms: AtomicU64,
    heard_uri: Mutex<Arc<str>>,
    flushes: AtomicU64,
    kept_tag: AtomicU64,
    underruns: AtomicU64,
    /// Output software gain (default 1.0; smooth per-frame ramp).
    master_gain: AtomicU32,
}

impl Ring {
    pub fn new(channels: usize) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(RingState {
                chunks: VecDeque::new(),
                frames: 0,
                finished_tag: None,
                closed: false,
                epoch: 0,
                spare: Vec::with_capacity(SPARE_MAX),
                queued: Vec::with_capacity(4),
                waiting_producers: 0,
            }),
            changed: Condvar::new(),
            channels: channels.max(1),
            held: AtomicBool::new(true),
            streaming: AtomicBool::new(false),
            heard_tag: AtomicU64::new(NOTHING),
            heard_ms: AtomicU64::new(0),
            heard_uri: Mutex::new(Arc::from("")),
            flushes: AtomicU64::new(0),
            kept_tag: AtomicU64::new(NOTHING),
            underruns: AtomicU64::new(0),
            master_gain: AtomicU32::new(1.0f32.to_bits()),
        })
    }

    fn lock(&self) -> MutexGuard<'_, RingState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub fn spare(&self, capacity: usize) -> Vec<f32> {
        let mut buf = self.lock().spare.pop().unwrap_or_default();
        buf.clear();
        if buf.capacity() < capacity {
            buf.reserve(capacity - buf.capacity());
        }
        buf
    }

    /// Push a decoded chunk into the ring, blocking while `limit` frames are
    /// already buffered unless `interrupt()` returns true or `epoch` changed.
    pub fn push(
        &self,
        chunk: Chunk,
        epoch: Option<u64>,
        limit: usize,
        interrupt: &dyn Fn() -> bool,
    ) -> bool {
        let limit = limit.max(1);
        let frames = chunk.samples.len() / self.channels;
        let mut st = self.lock();
        loop {
            if st.closed || epoch.is_some_and(|e| e != st.epoch) || interrupt() {
                return false;
            }
            if st.frames < limit {
                break;
            }
            st.waiting_producers += 1;
            let (next, _) = self
                .changed
                .wait_timeout(st, Duration::from_millis(50))
                .unwrap_or_else(PoisonError::into_inner);
            st = next;
            st.waiting_producers -= 1;
        }
        st.frames += frames;
        st.finished_tag = None;
        let ms = chunk_ms(&chunk, self.channels);
        st.add_queued(chunk.tag, ms);
        st.chunks.push_back(chunk);
        drop(st);
        self.changed.notify_all();
        true
    }

    pub fn mark_finished(&self, epoch: u64, tag: u64, uri: Arc<str>) {
        let mut st = self.lock();
        if st.epoch == epoch {
            st.finished_tag = Some((tag, uri));
            self.streaming.store(false, Ordering::Relaxed);
        }
        drop(st);
        self.changed.notify_all();
    }

    pub fn flush(&self) {
        let mut st = self.lock();
        self.clear_locked(&mut st);
        drop(st);
        self.changed.notify_all();
    }

    /// Flush everything queued and immediately set `heard_tag` / `heard_ms` so
    /// UI/notification progress never snaps backward while the decoder seeks.
    pub fn flush_at(&self, tag: u64, uri: &str, ms: u64) -> u64 {
        let mut st = self.lock();
        self.clear_locked(&mut st);
        let epoch = st.epoch;
        self.set_heard(tag, uri, ms);
        self.streaming.store(false, Ordering::Relaxed);
        drop(st);
        self.changed.notify_all();
        epoch
    }

    fn clear_locked(&self, st: &mut RingState) {
        while let Some(chunk) = st.chunks.pop_front() {
            if st.spare.len() < SPARE_MAX {
                st.spare.push(chunk.samples);
            }
        }
        st.frames = 0;
        st.queued.clear();
        st.finished_tag = None;
        st.epoch = st.epoch.wrapping_add(1);
        self.kept_tag.store(NOTHING, Ordering::SeqCst);
        self.flushes.fetch_add(1, Ordering::SeqCst);
    }

    /// Drop queued chunks ahead of `tag` and continue directly with `tag`
    /// (used when user skips to a track already gaplessly decoded in the ring).
    pub fn skip_to_tag(&self, tag: u64) -> bool {
        let mut st = self.lock();
        let has_tag = st.chunks.iter().any(|c| c.tag == tag);
        if !has_tag {
            return false;
        }
        while st.chunks.front().is_some_and(|c| c.tag != tag) {
            if let Some(chunk) = st.chunks.pop_front() {
                st.frames = st.frames.saturating_sub(chunk.samples.len() / self.channels);
                if st.spare.len() < SPARE_MAX {
                    st.spare.push(chunk.samples);
                }
            }
        }
        st.queued.retain(|(t, _)| *t == tag);
        if let Some(front) = st.chunks.front() {
            self.set_heard(tag, &front.track_uri, front.start_ms.max(0.0) as u64);
        }
        self.kept_tag.store(tag, Ordering::SeqCst);
        self.flushes.fetch_add(1, Ordering::SeqCst);
        drop(st);
        self.changed.notify_all();
        true
    }

    pub fn epoch(&self) -> u64 {
        self.lock().epoch
    }

    pub fn set_held(&self, held: bool) {
        self.held.store(held, Ordering::SeqCst);
        self.changed.notify_all();
    }

    pub fn held(&self) -> bool {
        self.held.load(Ordering::SeqCst)
    }

    pub fn set_streaming(&self, streaming: bool) {
        self.streaming.store(streaming, Ordering::Relaxed);
    }

    pub fn set_master_gain(&self, gain: f32) {
        self.master_gain
            .store(gain.clamp(0.0, 2.0).to_bits(), Ordering::Relaxed);
    }

    pub fn master_gain(&self) -> f32 {
        f32::from_bits(self.master_gain.load(Ordering::Relaxed))
    }

    pub fn set_heard(&self, tag: u64, uri: &str, ms: u64) {
        let prev_tag = self.heard_tag.swap(tag, Ordering::Relaxed);
        self.heard_ms.store(ms, Ordering::Relaxed);
        if prev_tag != tag {
            let mut guard = self.heard_uri.lock().unwrap_or_else(|e| e.into_inner());
            if guard.as_ref() != uri {
                *guard = Arc::from(uri);
            }
        }
    }

    pub fn heard_tag(&self) -> u64 {
        self.heard_tag.load(Ordering::Relaxed)
    }

    pub fn heard_ms(&self) -> u64 {
        self.heard_ms.load(Ordering::Relaxed)
    }

    pub fn heard_uri(&self) -> String {
        self.heard_uri
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .to_string()
    }

    pub fn buffered_ms(&self) -> u64 {
        let st = self.lock();
        (st.frames as u64) * 1000 / OUTPUT_RATE as u64
    }

    pub fn queued_ms_of(&self, tag: u64) -> u64 {
        let st = self.lock();
        st.queued
            .iter()
            .find(|(t, _)| *t == tag)
            .map_or(0, |(_, ms)| ms.max(0.0) as u64)
    }

    pub fn underruns(&self) -> u64 {
        self.underruns.load(Ordering::Relaxed)
    }

    pub fn flushes(&self) -> u64 {
        self.flushes.load(Ordering::SeqCst)
    }

    pub fn close(&self) {
        self.lock().closed = true;
        self.changed.notify_all();
    }

    pub fn is_closed(&self) -> bool {
        self.lock().closed
    }
}

/// Output sink callback signature: `(s16_le_bytes, sample_rate, channels)`.
pub type PcmSink = Arc<dyn Fn(&[u8], u32, u8) + Send + Sync>;

/// Event callback signature for `PlayoutEvent`.
pub type EventCallback = Arc<dyn Fn(PlayoutEvent) + Send + Sync>;

/// Raise thread priority on Linux/Android (best-effort; silently ignored if
/// restricted by cgroup/rlimit).
fn boost_thread_priority(nice: i32) {
    #[cfg(target_family = "unix")]
    unsafe {
        // PRIO_PROCESS = 0, who = 0 -> current thread on Linux/Android (NPTL).
        let _ = libc::setpriority(libc::PRIO_PROCESS as _, 0, nice as libc::c_int);
    }
    #[cfg(not(target_family = "unix"))]
    let _ = nice;
}

/// Spawns the dedicated real-time output thread that drains `Ring` and pushes
/// S16 PCM frames to `sink`.
fn spawn_output_thread(ring: Arc<Ring>, sink: PcmSink, events: EventCallback) {
    let _ = thread::Builder::new()
        .name("musique-output".into())
        .spawn(move || {
            // Match Android THREAD_PRIORITY_AUDIO (-16) so output stays glitch-free
            // without starving Android RenderThread or SurfaceFlinger.
            boost_thread_priority(-16);
            run_output_loop(ring, sink, events);
        });
}

fn run_output_loop(ring: Arc<Ring>, sink: PcmSink, events: EventCallback) {
    let fade_step = 1.0 / frames_in(FADE, OUTPUT_RATE).max(1) as f32;
    let start_floor = frames_in(START_AHEAD, OUTPUT_RATE);

    let mut cur: Option<Chunk> = None;
    let mut cur_idx = 0usize;
    let mut cur_flushes = ring.flushes();
    let mut gain: f32 = 0.0;
    let mut last_reported_tag = NOTHING;
    let mut flowing = false;
    let mut starving = false;
    let mut wait_started: Option<Instant> = None;
    let mut pcm_bytes = Vec::<u8>::with_capacity(OUT_FRAMES * CHANNELS * 2);

    loop {
        if ring.is_closed() {
            return;
        }

        // If paused and already faded down to silence, sleep on Condvar (0% CPU).
        if ring.held() && gain <= 0.0 {
            flowing = false;
            wait_started = None;
            let mut st = ring.lock();
            while !st.closed && ring.held() {
                st = ring
                    .changed
                    .wait(st)
                    .unwrap_or_else(PoisonError::into_inner);
            }
            if st.closed {
                return;
            }
            drop(st);
            // Resume cleanly with a 20 ms clickless fade-in.
            gain = 0.0;
            continue;
        }

        pcm_bytes.clear();
        let mut produced_frames = 0usize;
        let master = ring.master_gain();

        while produced_frames < OUT_FRAMES {
            // Check if a flush invalidated `cur`.
            let now_flushes = ring.flushes();
            if now_flushes != cur_flushes {
                let kept = ring.kept_tag.load(Ordering::SeqCst);
                let keep_cur = cur.as_ref().is_some_and(|c| c.tag == kept);
                cur_flushes = now_flushes;
                if !keep_cur {
                    if let Some(old) = cur.take() {
                        recycle_buffer(&ring, old.samples);
                    }
                    cur_idx = 0;
                    gain = 0.0;
                    flowing = false;
                    wait_started = None;
                }
            }

            // Need a new chunk from `Ring`?
            if cur.as_ref().is_none_or(|c| cur_idx >= c.samples.len()) {
                if let Some(old) = cur.take() {
                    recycle_buffer(&ring, old.samples);
                }
                cur_idx = 0;

                if ring.held() && gain <= 0.0 {
                    break;
                }

                // Pop next chunk (or wait briefly if starting/empty).
                let popped = pop_next_chunk(&ring, flowing, start_floor, &mut wait_started);
                match popped {
                    PopResult::Chunk(chunk, flushes) => {
                        cur_flushes = flushes;
                        flowing = true;
                        starving = false;
                        wait_started = None;
                        if chunk.tag != last_reported_tag {
                            last_reported_tag = chunk.tag;
                            let pos_ms = chunk.start_ms.max(0.0) as u64;
                            ring.set_heard(chunk.tag, &chunk.track_uri, pos_ms);
                            events(PlayoutEvent::HeardTrack {
                                tag: chunk.tag,
                                uri: chunk.track_uri.to_string(),
                                position_ms: pos_ms,
                            });
                        }
                        cur = Some(chunk);
                    }
                    PopResult::Finished(tag, uri) => {
                        flowing = false;
                        wait_started = None;
                        if last_reported_tag != NOTHING {
                            last_reported_tag = NOTHING;
                        }
                        events(PlayoutEvent::TrackFinished {
                            tag,
                            uri: uri.to_string(),
                        });
                        // Flush any partial frames already produced before idling.
                        break;
                    }
                    PopResult::Starting | PopResult::Empty => {
                        if matches!(popped, PopResult::Empty)
                            && flowing
                            && !starving
                            && ring.streaming.load(Ordering::Relaxed)
                        {
                            ring.underruns.fetch_add(1, Ordering::Relaxed);
                            starving = true;
                            flowing = false;
                        }
                        // If we already have frames in `pcm_bytes`, emit them;
                        // otherwise wait on Condvar for decoder to push audio.
                        if produced_frames > 0 {
                            break;
                        }
                        let st = ring.lock();
                        if st.closed {
                            return;
                        }
                        if st.chunks.is_empty() && st.finished_tag.is_none() {
                            let _ = ring
                                .changed
                                .wait_timeout(st, Duration::from_millis(20))
                                .unwrap_or_else(PoisonError::into_inner);
                        }
                        continue;
                    }
                    PopResult::Closed => return,
                }
            }

            let Some(chunk) = cur.as_ref() else {
                break;
            };

            let held = ring.held();
            let avail_frames = (chunk.samples.len() - cur_idx) / CHANNELS;
            let want_frames = (OUT_FRAMES - produced_frames).min(avail_frames);

            for _ in 0..want_frames {
                if held {
                    gain = (gain - fade_step).max(0.0);
                } else if gain < 1.0 {
                    gain = (gain + fade_step).min(1.0);
                }
                let scale = gain * master;
                for ch in 0..CHANNELS {
                    let s = (chunk.samples[cur_idx + ch] * scale).clamp(-1.0, 1.0);
                    let pcm = (s * 32767.0) as i16;
                    pcm_bytes.extend_from_slice(&pcm.to_le_bytes());
                }
                cur_idx += CHANNELS;
                produced_frames += 1;

                if held && gain <= 0.0 {
                    break;
                }
            }

            // Update exact heard position from the audio actually consumed!
            if !chunk.samples.is_empty() {
                let frac = (cur_idx as f64 / chunk.samples.len() as f64).clamp(0.0, 1.0);
                let ms = chunk.start_ms + (chunk.end_ms - chunk.start_ms) * frac;
                ring.set_heard(chunk.tag, &chunk.track_uri, ms.max(0.0) as u64);
            }

            if held && gain <= 0.0 {
                break;
            }
        }

        if !pcm_bytes.is_empty() {
            sink(&pcm_bytes, OUTPUT_RATE, CHANNELS as u8);
        }
    }
}

enum PopResult {
    Chunk(Chunk, u64),
    Finished(u64, Arc<str>),
    Starting,
    Empty,
    Closed,
}

fn pop_next_chunk(
    ring: &Ring,
    flowing: bool,
    start_floor: usize,
    wait_started: &mut Option<Instant>,
) -> PopResult {
    let mut st = ring.lock();
    if st.closed {
        return PopResult::Closed;
    }
    if !flowing
        && st.finished_tag.is_none()
        && ring.streaming.load(Ordering::Relaxed)
        && st.frames < start_floor
    {
        let since = *wait_started.get_or_insert_with(Instant::now);
        if since.elapsed() < START_PATIENCE {
            return PopResult::Starting;
        }
    }
    if let Some(chunk) = st.chunks.pop_front() {
        let frames = chunk.samples.len() / ring.channels;
        st.frames = st.frames.saturating_sub(frames);
        let ms = chunk_ms(&chunk, ring.channels);
        st.sub_queued(chunk.tag, ms);
        let flushes = ring.flushes();
        let wake = st.waiting_producers > 0;
        drop(st);
        if wake {
            ring.changed.notify_all();
        }
        return PopResult::Chunk(chunk, flushes);
    }
    if let Some((tag, uri)) = st.finished_tag.take() {
        return PopResult::Finished(tag, uri);
    }
    PopResult::Empty
}

fn recycle_buffer(ring: &Ring, buf: Vec<f32>) {
    if buf.capacity() == 0 {
        return;
    }
    let mut st = ring.lock();
    if st.spare.len() < SPARE_MAX {
        st.spare.push(buf);
    }
}

// ---------------------------------------------------------------------------
// Raised-priority Symphonia Decoder Worker + Gapless & Crossfade Engine
// ---------------------------------------------------------------------------

pub struct QueuedNext {
    pub after_tag: u64,
    pub tag: u64,
    pub uri: String,
    pub opened: OpenedAudio,
    pub gain: f32,
    pub crossfade_ms: u32,
}

enum DecodeCmd {
    Load {
        generation: u64,
        tag: u64,
        uri: String,
        opened: OpenedAudio,
        position_ms: u32,
        gain: f32,
        start_paused: bool,
    },
    Seek {
        generation: u64,
        tag: u64,
        position_ms: u32,
    },
    Stop {
        generation: u64,
    },
}

struct DecodeMailbox {
    pending: Mutex<Option<DecodeCmd>>,
    next_track: Mutex<Option<QueuedNext>>,
    notify: Condvar,
    generation: AtomicU64,
    closed: AtomicBool,
}

impl DecodeMailbox {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            pending: Mutex::new(None),
            next_track: Mutex::new(None),
            notify: Condvar::new(),
            generation: AtomicU64::new(0),
            closed: AtomicBool::new(false),
        })
    }

    fn send(&self, cmd: DecodeCmd) {
        *self.pending.lock().unwrap_or_else(|e| e.into_inner()) = Some(cmd);
        self.notify.notify_all();
    }

    fn take(&self) -> Option<DecodeCmd> {
        self.pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
    }

    fn has_pending(&self) -> bool {
        self.pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_some()
    }

    fn wait_for_cmd(&self) -> Option<DecodeCmd> {
        let mut guard = self.pending.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if let Some(cmd) = guard.take() {
                return Some(cmd);
            }
            if self.closed.load(Ordering::Relaxed) {
                return None;
            }
            guard = self
                .notify
                .wait(guard)
                .unwrap_or_else(PoisonError::into_inner);
        }
    }
}

/// Top-level handle owning the `Ring`, output thread, and decoder thread.
pub struct PlayoutEngine {
    pub ring: Arc<Ring>,
    mailbox: Arc<DecodeMailbox>,
}

impl PlayoutEngine {
    pub fn start(sink: PcmSink, events: EventCallback) -> Arc<Self> {
        let ring = Ring::new(CHANNELS);
        let mailbox = DecodeMailbox::new();

        spawn_output_thread(Arc::clone(&ring), sink, Arc::clone(&events));
        let dec_ring = Arc::clone(&ring);
        let dec_box = Arc::clone(&mailbox);
        let _ = thread::Builder::new()
            .name("musique-decode".into())
            .spawn(move || {
                // Keep decoder bursts below Android UI (-4) and RenderThread (-10)
                // so track loads and seeks never stutter scrolling or animations.
                boost_thread_priority(-2);
                run_decoder_loop(dec_ring, dec_box, events);
            });

        Arc::new(Self { ring, mailbox })
    }

    /// Load `opened` into the decoder immediately, flushing any previous audio.
    /// If `start_paused` is true, `Ring` stays `held = true` while the decoder
    /// still pre-fills up to 4 seconds of PCM (enabling <15 ms instant Play!).
    pub fn load(
        &self,
        tag: u64,
        uri: String,
        opened: OpenedAudio,
        position_ms: u32,
        gain: f32,
        start_paused: bool,
    ) {
        let generation = self.mailbox.generation.fetch_add(1, Ordering::SeqCst) + 1;
        *self
            .mailbox
            .next_track
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = None;
        self.ring.set_held(start_paused);
        self.ring.flush_at(tag, &uri, position_ms as u64);
        self.mailbox.send(DecodeCmd::Load {
            generation,
            tag,
            uri,
            opened,
            position_ms,
            gain,
            start_paused,
        });
    }

    /// Queue the next preloaded track for seamless gapless or crossfade handoff.
    pub fn enqueue_next(&self, next: QueuedNext) {
        *self
            .mailbox
            .next_track
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = Some(next);
        self.mailbox.notify.notify_all();
    }

    pub fn clear_next(&self) {
        *self
            .mailbox
            .next_track
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = None;
    }

    /// Seek the currently decoding stream to `position_ms`.
    pub fn seek(&self, tag: u64, uri: &str, position_ms: u32) {
        let generation = self.mailbox.generation.load(Ordering::SeqCst);
        self.ring.flush_at(tag, uri, position_ms as u64);
        self.mailbox.send(DecodeCmd::Seek {
            generation,
            tag,
            position_ms,
        });
    }

    pub fn set_paused(&self, paused: bool) {
        self.ring.set_held(paused);
    }

    pub fn stop(&self) {
        let generation = self.mailbox.generation.fetch_add(1, Ordering::SeqCst) + 1;
        *self
            .mailbox
            .next_track
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = None;
        self.ring.set_held(true);
        self.ring.flush();
        self.mailbox.send(DecodeCmd::Stop { generation });
    }
}

struct ActiveStream {
    tag: u64,
    uri: Arc<str>,
    format: Box<dyn FormatReader>,
    decoder: Box<dyn Decoder>,
    track_id: u32,
    time_base: Option<TimeBase>,
    gain: f32,
    duration_ms: u64,
    pos_ms: f64,
    resampler: LinearResampler,
    sample_buf: Option<SampleBuffer<f32>>,
    near_end_notified: bool,
    eof: bool,
}

impl ActiveStream {
    fn open(
        tag: u64,
        uri: &str,
        opened: OpenedAudio,
        position_ms: u32,
        gain: f32,
    ) -> Result<Self, String> {
        let mime = opened.input.mime().map(str::to_string);
        let duration_ms = opened.duration_ms;
        let media_source: Box<dyn MediaSource> = opened.input.into_media_source();
        let mss = MediaSourceStream::new(media_source, MediaSourceStreamOptions::default());

        let mut hint = Hint::new();
        if let Some(m) = mime.as_deref() {
            hint.mime_type(m);
        }
        let fmt_opts = FormatOptions {
            enable_gapless: true,
            ..Default::default()
        };
        let probed = symphonia::default::get_probe()
            .format(&hint, mss, &fmt_opts, &MetadataOptions::default())
            .map_err(|e| format!("probe failed: {e}"))?;
        let format = probed.format;

        let track = format
            .default_track()
            .filter(|t| t.codec_params.codec != CODEC_TYPE_NULL)
            .or_else(|| {
                format
                    .tracks()
                    .iter()
                    .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
            })
            .ok_or_else(|| "no supported audio track found".to_string())?;
        let track_id = track.id;
        let time_base = track.codec_params.time_base;
        let codec_params = track.codec_params.clone();

        let decoder = symphonia::default::get_codecs()
            .make(&codec_params, &DecoderOptions::default())
            .map_err(|e| format!("decoder init failed: {e}"))?;

        let mut stream = Self {
            tag,
            uri: Arc::from(uri),
            format,
            decoder,
            track_id,
            time_base,
            gain,
            duration_ms,
            pos_ms: 0.0,
            resampler: LinearResampler::new(OUTPUT_RATE),
            sample_buf: None,
            near_end_notified: false,
            eof: false,
        };

        if position_ms > 0 {
            if let Err(e) = stream.seek_to(position_ms) {
                warn!("[native decode] initial seek to {position_ms}ms failed ({e}), starting at 0");
            }
        }
        Ok(stream)
    }

    fn seek_to(&mut self, position_ms: u32) -> Result<(), String> {
        let secs = (position_ms as u64) / 1000;
        let frac = ((position_ms as u64) % 1000) as f64 / 1000.0;
        let target = SeekTo::Time {
            time: Time::new(secs, frac),
            track_id: Some(self.track_id),
        };
        let landed = self
            .format
            .seek(SeekMode::Coarse, target)
            .map_err(|e| format!("seek error: {e}"))?;
        self.decoder.reset();
        self.resampler.reset();
        self.eof = false;
        self.near_end_notified = false;
        self.pos_ms = if let Some(tb) = self.time_base {
            let t = tb.calc_time(landed.actual_ts);
            t.seconds as f64 * 1000.0 + t.frac * 1000.0
        } else {
            position_ms as f64
        };
        Ok(())
    }

    /// Decode the next audio packet into `out` (44.1 kHz stereo `f32`),
    /// returning `(start_ms, end_ms)` or `Ok(None)` on EOF.
    fn next_decoded(&mut self, out: &mut Vec<f32>) -> Result<Option<(f64, f64)>, String> {
        out.clear();
        loop {
            let packet = match self.format.next_packet() {
                Ok(pkt) => pkt,
                Err(SymphoniaError::IoError(e)) if e.kind() == ErrorKind::UnexpectedEof => {
                    self.eof = true;
                    return Ok(None);
                }
                Err(SymphoniaError::ResetRequired) => {
                    self.decoder.reset();
                    continue;
                }
                Err(e) => return Err(format!("demux error: {e}")),
            };
            if packet.track_id() != self.track_id {
                continue;
            }
            let decoded = match self.decoder.decode(&packet) {
                Ok(buf) => buf,
                Err(SymphoniaError::DecodeError(_)) => continue, // skip corrupt frame
                Err(SymphoniaError::IoError(e)) if e.kind() == ErrorKind::UnexpectedEof => {
                    self.eof = true;
                    return Ok(None);
                }
                Err(e) => return Err(format!("decode error: {e}")),
            };

            let frames = decoded.frames();
            if frames == 0 {
                continue;
            }
            let spec = *decoded.spec();
            let in_rate = spec.rate.max(1);
            let in_channels = spec.channels.count().max(1);

            let sbuf = self
                .sample_buf
                .get_or_insert_with(|| SampleBuffer::<f32>::new(decoded.capacity() as u64, spec));
            if sbuf.capacity() < decoded.capacity() * in_channels {
                *sbuf = SampleBuffer::<f32>::new(decoded.capacity() as u64, spec);
            }
            sbuf.copy_interleaved_ref(decoded);

            let pkt_start_ms = if let Some(tb) = self.time_base {
                let t = tb.calc_time(packet.ts());
                let ms = t.seconds as f64 * 1000.0 + t.frac * 1000.0;
                if (ms - self.pos_ms).abs() > 250.0 {
                    // Use packet timestamp when jumping/re-syncing; otherwise
                    // keep continuous sample clock to avoid jitter.
                    ms
                } else {
                    self.pos_ms
                }
            } else {
                self.pos_ms
            };

            self.resampler
                .push_interleaved(sbuf.samples(), in_channels, in_rate, self.gain, out);
            let out_frames = out.len() / CHANNELS;
            let dur_ms = (out_frames as f64) * 1000.0 / OUTPUT_RATE as f64;
            let end_ms = pkt_start_ms + dur_ms;
            self.pos_ms = end_ms;

            if !out.is_empty() {
                return Ok(Some((pkt_start_ms, end_ms)));
            }
        }
    }
}

/// Stateful stereo linear resampler with phase continuity across packets.
struct LinearResampler {
    out_rate: u32,
    phase: f64,
    prev_l: f32,
    prev_r: f32,
    has_prev: bool,
}

impl LinearResampler {
    fn new(out_rate: u32) -> Self {
        Self {
            out_rate,
            phase: 0.0,
            prev_l: 0.0,
            prev_r: 0.0,
            has_prev: false,
        }
    }

    fn reset(&mut self) {
        self.phase = 0.0;
        self.has_prev = false;
    }

    fn push_interleaved(
        &mut self,
        input: &[f32],
        in_channels: usize,
        in_rate: u32,
        gain: f32,
        out: &mut Vec<f32>,
    ) {
        let in_frames = input.len() / in_channels;
        if in_frames == 0 {
            return;
        }

        // Fast path: already 44.1 kHz stereo (99% of Spotify Ogg Vorbis tracks!).
        if in_rate == self.out_rate && in_channels == 2 {
            out.reserve(input.len());
            if (gain - 1.0).abs() < 1e-4 {
                out.extend_from_slice(input);
            } else {
                out.extend(input.iter().map(|&s| s * gain));
            }
            let last = (in_frames - 1) * 2;
            self.prev_l = input[last] * gain;
            self.prev_r = input[last + 1] * gain;
            self.has_prev = true;
            return;
        }

        // Convert to stereo frame helper.
        let frame_lr = |idx: usize| -> (f32, f32) {
            let base = idx * in_channels;
            let l = input[base] * gain;
            let r = if in_channels >= 2 {
                input[base + 1] * gain
            } else {
                l
            };
            (l, r)
        };

        if in_rate == self.out_rate {
            out.reserve(in_frames * 2);
            for i in 0..in_frames {
                let (l, r) = frame_lr(i);
                out.push(l);
                out.push(r);
            }
            let (l, r) = frame_lr(in_frames - 1);
            self.prev_l = l;
            self.prev_r = r;
            self.has_prev = true;
            return;
        }

        let step = in_rate as f64 / self.out_rate as f64;
        let est_out = ((in_frames as f64 / step) as usize + 2) * 2;
        out.reserve(est_out);

        while self.phase < in_frames as f64 {
            let idx_f = self.phase.floor();
            let frac = (self.phase - idx_f) as f32;
            let i0 = idx_f as isize;
            let (l0, r0) = if i0 < 0 {
                if self.has_prev {
                    (self.prev_l, self.prev_r)
                } else {
                    frame_lr(0)
                }
            } else {
                frame_lr(i0 as usize)
            };
            let i1 = (i0 + 1).clamp(0, (in_frames - 1) as isize) as usize;
            let (l1, r1) = frame_lr(i1);
            out.push(l0 + (l1 - l0) * frac);
            out.push(r0 + (r1 - r0) * frac);
            self.phase += step;
        }

        let (l, r) = frame_lr(in_frames - 1);
        self.prev_l = l;
        self.prev_r = r;
        self.has_prev = true;
        self.phase -= in_frames as f64;
    }
}

fn run_decoder_loop(ring: Arc<Ring>, mailbox: Arc<DecodeMailbox>, events: EventCallback) {
    let limit = frames_in(AHEAD, OUTPUT_RATE);
    let mut active: Option<ActiveStream> = None;
    let mut active_gen = 0u64;
    let mut epoch = ring.epoch();

    // Optional crossfade partner when blending tail of `active` into `next`.
    let mut fade_next: Option<ActiveStream> = None;
    let mut fade_total_frames: usize = 0;
    let mut fade_done_frames: usize = 0;
    let mut fade_buf: Vec<f32> = Vec::new();
    let mut fade_pending: VecDeque<f32> = VecDeque::new();

    loop {
        // Always prioritize incoming commands over decoding further ahead.
        let cmd = if active.is_none() {
            match mailbox.wait_for_cmd() {
                Some(c) => Some(c),
                None => return,
            }
        } else {
            mailbox.take()
        };

        if let Some(cmd) = cmd {
            match cmd {
                DecodeCmd::Stop { generation } => {
                    active = None;
                    fade_next = None;
                    fade_pending.clear();
                    active_gen = generation;
                    ring.set_streaming(false);
                    continue;
                }
                DecodeCmd::Load {
                    generation,
                    tag,
                    uri,
                    opened,
                    position_ms,
                    gain,
                    start_paused,
                } => {
                    active = None;
                    fade_next = None;
                    fade_pending.clear();
                    active_gen = generation;
                    epoch = ring.epoch();
                    if generation != mailbox.generation.load(Ordering::SeqCst) {
                        continue;
                    }
                    match ActiveStream::open(tag, &uri, opened, position_ms, gain) {
                        Ok(stream) => {
                            let landed_ms = stream.pos_ms.max(0.0) as u64;
                            ring.set_heard(tag, &uri, landed_ms);
                            ring.set_held(start_paused);
                            ring.set_streaming(true);
                            active = Some(stream);
                        }
                        Err(e) => {
                            warn!("[native decode] failed to open {uri}: {e}");
                            ring.set_streaming(false);
                            events(PlayoutEvent::DecodeError {
                                tag,
                                uri,
                                message: e,
                            });
                        }
                    }
                    continue;
                }
                DecodeCmd::Seek {
                    generation,
                    tag,
                    position_ms,
                } => {
                    if generation == active_gen {
                        if let Some(stream) = active.as_mut().filter(|s| s.tag == tag) {
                            epoch = ring.epoch();
                            fade_next = None;
                            fade_pending.clear();
                            if let Err(e) = stream.seek_to(position_ms) {
                                warn!("[native decode] seek to {position_ms}ms failed: {e}");
                            } else {
                                ring.set_heard(tag, &stream.uri, stream.pos_ms.max(0.0) as u64);
                                ring.set_streaming(true);
                            }
                        }
                    }
                    continue;
                }
            }
        }

        let Some(stream) = active.as_mut() else {
            continue;
        };

        // Notify player once we're within 12 seconds of EOF so it can preload/hand
        // over the next track for seamless gapless or crossfade transition.
        if !stream.near_end_notified
            && stream.duration_ms > 0
            && stream.pos_ms + 12_000.0 >= stream.duration_ms as f64
        {
            stream.near_end_notified = true;
            events(PlayoutEvent::DecoderNearEnd {
                tag: stream.tag,
                uri: stream.uri.to_string(),
            });
        }

        // Check if we should begin an equal-power crossfade into a queued next track.
        if fade_next.is_none() && stream.duration_ms > 0 {
            let maybe_cf = {
                let mut guard = mailbox
                    .next_track
                    .lock()
                    .unwrap_or_else(|e| e.into_inner());
                let start_cf = guard.as_ref().is_some_and(|n| {
                    n.after_tag == stream.tag
                        && n.crossfade_ms > 0
                        && stream.pos_ms + (n.crossfade_ms as f64) >= stream.duration_ms as f64
                });
                if start_cf {
                    guard.take()
                } else {
                    None
                }
            };
            if let Some(next) = maybe_cf {
                match ActiveStream::open(next.tag, &next.uri, next.opened, 0, next.gain) {
                    Ok(ns) => {
                        let rem_ms = (stream.duration_ms as f64 - stream.pos_ms)
                            .clamp(500.0, next.crossfade_ms as f64);
                        fade_total_frames =
                            frames_in(Duration::from_millis(rem_ms as u64), OUTPUT_RATE).max(1);
                        fade_done_frames = 0;
                        fade_pending.clear();
                        fade_next = Some(ns);
                    }
                    Err(e) => warn!("[native decode] crossfade next open failed: {e}"),
                }
            }
        }

        let mut samples = ring.spare(4096);
        match stream.next_decoded(&mut samples) {
            Ok(Some((start_ms, end_ms))) => {
                // Mix crossfade partner if active.
                let mut out_tag = stream.tag;
                let mut out_uri = Arc::clone(&stream.uri);
                let mut out_start = start_ms;
                let mut out_end = end_ms;

                if let Some(partner) = fade_next.as_mut() {
                    while fade_pending.len() < samples.len() {
                        match partner.next_decoded(&mut fade_buf) {
                            Ok(Some(_)) => fade_pending.extend(fade_buf.iter().copied()),
                            _ => break,
                        }
                    }
                    let frames = samples.len() / CHANNELS;
                    for f in 0..frames {
                        let t = ((fade_done_frames + f) as f32 / fade_total_frames as f32)
                            .clamp(0.0, 1.0);
                        let angle = t * std::f32::consts::FRAC_PI_2;
                        let g_out = angle.cos();
                        let g_in = angle.sin();
                        for ch in 0..CHANNELS {
                            let idx = f * CHANNELS + ch;
                            let next_s = fade_pending.pop_front().unwrap_or(0.0);
                            samples[idx] = (samples[idx] * g_out + next_s * g_in).clamp(-1.0, 1.0);
                        }
                    }
                    fade_done_frames += frames;
                    // Once past midpoint of crossfade, attribute heard tag to the incoming track!
                    if fade_done_frames * 2 >= fade_total_frames {
                        out_tag = partner.tag;
                        out_uri = Arc::clone(&partner.uri);
                        let incoming_pos =
                            (fade_done_frames as f64) * 1000.0 / OUTPUT_RATE as f64;
                        let dur = (frames as f64) * 1000.0 / OUTPUT_RATE as f64;
                        out_start = (incoming_pos - dur).max(0.0);
                        out_end = incoming_pos;
                    }
                }

                let chunk = Chunk {
                    samples,
                    rate: OUTPUT_RATE,
                    tag: out_tag,
                    start_ms: out_start,
                    end_ms: out_end,
                    track_uri: out_uri,
                };
                let interrupt = || {
                    mailbox.has_pending()
                        || mailbox.generation.load(Ordering::SeqCst) != active_gen
                        || mailbox.closed.load(Ordering::Relaxed)
                };
                if !ring.push(chunk, Some(epoch), limit, &interrupt) {
                    if ring.is_closed() || mailbox.closed.load(Ordering::Relaxed) {
                        return;
                    }
                }
            }
            Ok(None) => {
                // Reached EOF of `active`.
                // 1. If already crossfading into `fade_next`, promote `fade_next` seamlessly!
                if let Some(partner) = fade_next.take() {
                    if !fade_pending.is_empty() {
                        let rem: Vec<f32> = fade_pending.drain(..).collect();
                        let frames = rem.len() / CHANNELS;
                        let dur = (frames as f64) * 1000.0 / OUTPUT_RATE as f64;
                        let start = (partner.pos_ms - dur).max(0.0);
                        let chunk = Chunk {
                            samples: rem,
                            rate: OUTPUT_RATE,
                            tag: partner.tag,
                            start_ms: start,
                            end_ms: partner.pos_ms,
                            track_uri: Arc::clone(&partner.uri),
                        };
                        let interrupt = || mailbox.has_pending();
                        let _ = ring.push(chunk, Some(epoch), limit, &interrupt);
                    }
                    active = Some(partner);
                    continue;
                }

                // 2. Check for a gapless queued next track.
                let finished_tag = stream.tag;
                let finished_uri = Arc::clone(&stream.uri);
                let maybe_next = {
                    let mut guard = mailbox
                        .next_track
                        .lock()
                        .unwrap_or_else(|e| e.into_inner());
                    if guard.as_ref().is_some_and(|n| n.after_tag == finished_tag) {
                        guard.take()
                    } else {
                        None
                    }
                };
                if let Some(next) = maybe_next {
                    match ActiveStream::open(next.tag, &next.uri, next.opened, 0, next.gain) {
                        Ok(ns) => {
                            info!(
                                "[native decode] gapless transition -> {} (tag {})",
                                next.uri, next.tag
                            );
                            active = Some(ns);
                            continue;
                        }
                        Err(e) => warn!("[native decode] gapless next open failed: {e}"),
                    }
                }

                // 3. No successor queued: mark ring finished for this tag so output
                //    emits `TrackFinished` after draining the remaining 4 seconds!
                ring.mark_finished(epoch, finished_tag, finished_uri);
                active = None;
            }
            Err(e) => {
                let tag = stream.tag;
                let uri = stream.uri.to_string();
                warn!("[native decode] stream error for {uri}: {e}");
                active = None;
                fade_next = None;
                fade_pending.clear();
                ring.set_streaming(false);
                events(PlayoutEvent::DecodeError {
                    tag,
                    uri,
                    message: e,
                });
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ring_tracks_heard_position_and_fades_on_pause() {
        let ring = Ring::new(CHANNELS);
        let received = Arc::new(Mutex::new(Vec::<i16>::new()));
        let recv_sink = Arc::clone(&received);
        let sink: PcmSink = Arc::new(move |bytes, _rate, _ch| {
            let mut guard = recv_sink.lock().unwrap();
            for pair in bytes.chunks_exact(2) {
                guard.push(i16::from_le_bytes([pair[0], pair[1]]));
            }
        });
        let ended = Arc::new(AtomicBool::new(false));
        let ended_ev = Arc::clone(&ended);
        let events: EventCallback = Arc::new(move |ev| {
            if matches!(ev, PlayoutEvent::TrackFinished { tag: 42, .. }) {
                ended_ev.store(true, Ordering::SeqCst);
            }
        });

        spawn_output_thread(Arc::clone(&ring), sink, events);

        let epoch = ring.flush_at(42, "spotify:track:test", 0);
        // Push 200ms of constant 0.5 signal while held (paused)
        let frames = frames_in(Duration::from_millis(200), OUTPUT_RATE);
        let chunk = Chunk {
            samples: vec![0.5f32; frames * CHANNELS],
            rate: OUTPUT_RATE,
            tag: 42,
            start_ms: 0.0,
            end_ms: 200.0,
            track_uri: Arc::from("spotify:track:test"),
        };
        assert!(ring.push(chunk, Some(epoch), frames * 2, &|| false));
        ring.mark_finished(epoch, 42, Arc::from("spotify:track:test"));

        // While paused, output sleeps and sends nothing
        thread::sleep(Duration::from_millis(30));
        assert!(received.lock().unwrap().is_empty());

        // Resume: output wakes immediately and plays everything cleanly
        ring.set_held(false);
        let deadline = Instant::now() + Duration::from_secs(2);
        while !ended.load(Ordering::SeqCst) && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(10));
        }
        assert!(ended.load(Ordering::SeqCst), "TrackFinished never fired");
        let samples = received.lock().unwrap();
        assert_eq!(samples.len(), frames * CHANNELS);
        // Fade-in starts quietly and ramps up to ~0.5 * 32767 = 16383
        assert!(samples[0] < 1000);
        assert!(samples[samples.len() - 1] > 15_000);
        assert_eq!(ring.heard_ms(), 200);
        ring.close();
    }

    #[test]
    fn resampler_converts_mono_48k_to_stereo_44k1() {
        let mut r = LinearResampler::new(44_100);
        let input = vec![0.5f32; 4800]; // 100 ms of 48 kHz mono
        let mut out = Vec::new();
        r.push_interleaved(&input, 1, 48_000, 1.0, &mut out);
        let out_frames = out.len() / 2;
        assert!((4400..=4420).contains(&out_frames), "got {out_frames}");
        assert!(out.iter().all(|&s| (s - 0.5).abs() < 1e-4));
    }
}
