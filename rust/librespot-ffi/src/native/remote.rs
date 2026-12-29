//! Progressive HTTP 206 ranged audio reader with mid-stream mirror failover,
//! automatic CDN URL refresh, disk backing (downloads & resume cache), and
//! Android network-switch recovery.
//!
//! The decoder side is plain blocking `Read + Seek`: reading bytes that have
//! not arrived yet waits on a Condvar with a bounded timeout, while a
//! background Tokio task streams ranged chunks ahead of the playhead.

use std::collections::HashMap;
use std::fs::File;
use std::future::Future;
use std::io::{self, Read, Seek, SeekFrom};
use std::os::unix::fs::FileExt;
use std::path::Path;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use super::resume_cache::ResumeWriter;
use super::spclient::NativeError;

/// Initial request size: fast first-byte playback on mobile networks while
/// comfortably covering Ogg Vorbis / MP3 / ID3 headers.
const FIRST: u64 = 192 * 1024;
/// Chunk size right after a seek (small so the new position starts fast).
const MIN_CHUNK: u64 = 192 * 1024;
/// Max chunk size while streaming linearly (kept modest for mobile switching).
const MAX_CHUNK: u64 = 1024 * 1024;
/// How long a decoder `read()` waits for bytes before reporting a stall.
const READ_TIMEOUT: Duration = Duration::from_secs(25);
/// Per-chunk HTTP request timeout.
const CHUNK_TIMEOUT: Duration = Duration::from_secs(18);
/// Storage block granularity.
const BLOCK: u64 = 128 * 1024;
/// Max in-memory blocks per stream (16 MB cap — mobile RAM friendly).
const MAX_BLOCKS: usize = 128;
/// Read-ahead window ahead of the decoder (~3.5 minutes at 320 kbps).
const AHEAD: u64 = 8 * 1024 * 1024;
/// Tail window prefetched for resume-cache Ogg/MP3 offline seeking.
const TAIL_PREFETCH: u64 = 64 * 1024;
/// Only auto-prefetch the tail for files up to this size (50 MB).
const TAIL_PREFETCH_MAX_LEN: u64 = 50 * 1024 * 1024;

/// Bumped whenever Android switches network (Wi-Fi <-> cellular) so active
/// `fill()` loops reset their retry budgets and reconnect on the fresh pool.
static NETWORK_EPOCH: AtomicU64 = AtomicU64::new(0);

pub fn bump_network_epoch() {
    NETWORK_EPOCH.fetch_add(1, Ordering::SeqCst);
}

/// Async callback that re-resolves fresh signed CDN URLs when existing mirrors
/// return 403/404/410 (expired signature after long pause) or all fail.
pub type UrlRefresher = Arc<
    dyn Fn() -> Pin<Box<dyn Future<Output = Result<Vec<String>, NativeError>> + Send>>
        + Send
        + Sync,
>;

/// Sorted, disjoint half-open byte ranges `[start, end)`.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Ranges(pub Vec<(u64, u64)>);

impl Ranges {
    pub fn from_vec(raw: Vec<(u64, u64)>) -> Self {
        let mut r = Self::default();
        for (a, b) in raw {
            r.insert(a, b);
        }
        r
    }

    pub fn insert(&mut self, start: u64, end: u64) {
        if start >= end {
            return;
        }
        let mut merged = (start, end);
        let mut out = Vec::with_capacity(self.0.len() + 1);
        for &(a, b) in &self.0 {
            if b < merged.0 || a > merged.1 {
                out.push((a, b));
            } else {
                merged = (merged.0.min(a), merged.1.max(b));
            }
        }
        out.push(merged);
        out.sort_unstable();
        self.0 = out;
    }

    /// Bytes available contiguously from `pos` (0 when `pos` isn't covered).
    pub fn available_from(&self, pos: u64) -> u64 {
        self.0
            .iter()
            .find(|&&(a, b)| a <= pos && pos < b)
            .map(|&(_, b)| b - pos)
            .unwrap_or(0)
    }

    /// First missing stretch at or after `from`, else the first one before it;
    /// `None` once `[0, len)` is completely covered.
    pub fn next_gap(&self, from: u64, len: u64) -> Option<(u64, u64)> {
        let gap_after = |from: u64| {
            let mut pos = from;
            for &(a, b) in &self.0 {
                if b <= pos {
                    continue;
                }
                if a > pos {
                    return Some((pos, a.min(len)));
                }
                pos = b;
                if pos >= len {
                    return None;
                }
            }
            (pos < len).then_some((pos, len))
        };
        gap_after(from.min(len)).or_else(|| gap_after(0))
    }

    pub fn remove(&mut self, start: u64, end: u64) {
        let mut out = Vec::with_capacity(self.0.len() + 1);
        for &(a, b) in &self.0 {
            if b <= start || a >= end {
                out.push((a, b));
                continue;
            }
            if a < start {
                out.push((a, start));
            }
            if b > end {
                out.push((end, b));
            }
        }
        self.0 = out;
    }

    pub fn is_complete(&self, len: u64) -> bool {
        len == 0 || self.available_from(0) >= len
    }
}

struct State {
    /// BLOCK-sized in-memory chunks indexed by `offset / BLOCK`.
    blocks: HashMap<u64, Box<[u8]>>,
    /// Ranges currently resident in `blocks`.
    mem_have: Ranges,
    /// Ranges durably readable from `disk_file` via `pread`.
    disk_have: Ranges,
    /// Union of `mem_have` and `disk_have`.
    all_have: Ranges,
    failed: Option<String>,
}

impl State {
    fn rebuild_all_have(&mut self) {
        let mut merged = self.disk_have.clone();
        for &(a, b) in &self.mem_have.0 {
            merged.insert(a, b);
        }
        self.all_have = merged;
    }
}

struct Shared {
    state: Mutex<State>,
    ready: Condvar,
    ready_notify: tokio::sync::Notify,
    len: u64,
    head: AtomicU64,
    readers: AtomicUsize,
    closed: AtomicBool,
    disk_file: Option<Arc<File>>,
    resume_writer: Mutex<Option<Arc<ResumeWriter>>>,
}

impl Shared {
    fn write_at(&self, offset: u64, bytes: &[u8]) {
        if bytes.is_empty() {
            return;
        }
        let writer = self
            .resume_writer
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        if let Some(w) = writer {
            w.write_chunk(offset, bytes);
        }

        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let mut at = offset;
        let mut rest = bytes;
        while !rest.is_empty() {
            let index = at / BLOCK;
            let within = (at % BLOCK) as usize;
            let n = rest.len().min(BLOCK as usize - within);
            let block = st
                .blocks
                .entry(index)
                .or_insert_with(|| vec![0u8; BLOCK as usize].into_boxed_slice());
            block[within..within + n].copy_from_slice(&rest[..n]);
            at += n as u64;
            rest = &rest[n..];
        }
        st.mem_have.insert(offset, at);
        st.all_have.insert(offset, at);
        self.evict(&mut st, offset / BLOCK);
        drop(st);
        self.ready.notify_all();
        self.ready_notify.notify_waiters();
    }

    fn evict(&self, st: &mut State, keep: u64) {
        if st.blocks.len() <= MAX_BLOCKS {
            return;
        }
        let excess = st.blocks.len() - MAX_BLOCKS;
        let head = self.head.load(Ordering::Relaxed) / BLOCK;
        let mut indices: Vec<u64> = st
            .blocks
            .keys()
            .copied()
            .filter(|&i| i != 0 && i != keep)
            .collect();
        indices.sort_by_key(|&i| std::cmp::Reverse(i.abs_diff(head)));
        for i in indices.into_iter().take(excess) {
            st.blocks.remove(&i);
            st.mem_have.remove(i * BLOCK, (i + 1) * BLOCK);
        }
        st.rebuild_all_have();
    }

    fn fail(&self, why: String) {
        self.state.lock().unwrap_or_else(|e| e.into_inner()).failed = Some(why);
        self.ready.notify_all();
        self.ready_notify.notify_waiters();
    }

    fn covered(&self, pos: u64) -> bool {
        pos >= self.len
            || self
                .state
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .all_have
                .available_from(pos)
                > 0
    }
}

/// Blocking `Read + Seek` view used by the Symphonia demuxer thread.
pub struct RemoteFile {
    shared: Arc<Shared>,
    pos: u64,
    splice: Option<(u64, u64)>,
}

impl Drop for RemoteFile {
    fn drop(&mut self) {
        if self.shared.readers.fetch_sub(1, Ordering::SeqCst) == 1 {
            self.shared.closed.store(true, Ordering::Relaxed);
            self.shared.ready.notify_all();
            self.shared.ready_notify.notify_waiters();
        }
    }
}

impl RemoteFile {
    fn new(shared: Arc<Shared>, splice: Option<(u64, u64)>) -> Self {
        shared.readers.fetch_add(1, Ordering::SeqCst);
        Self {
            shared,
            pos: 0,
            splice,
        }
    }

    pub fn reopen(&self) -> RemoteFile {
        RemoteFile::new(Arc::clone(&self.shared), None)
    }

    pub fn len(&self) -> u64 {
        match self.splice {
            Some((head, resume)) => head + (self.shared.len - resume),
            None => self.shared.len,
        }
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    fn physical(&self, pos: u64) -> (u64, u64) {
        match self.splice {
            Some((head, _)) if pos < head => (pos, head - pos),
            Some((head, resume)) => (resume + (pos - head), u64::MAX),
            None => (pos, u64::MAX),
        }
    }
}

impl Read for RemoteFile {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let s = &self.shared;
        if self.pos >= self.len() || buf.is_empty() {
            return Ok(0);
        }
        let (at, limit) = self.physical(self.pos);
        s.head.store(at, Ordering::Relaxed);

        let mut st = s.state.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            // 1. Instant RAM block hit
            let within = at % BLOCK;
            let mem_avail = st.mem_have.available_from(at).min(limit).min(BLOCK - within);
            if mem_avail > 0 {
                let n = (mem_avail as usize).min(buf.len());
                let block = st
                    .blocks
                    .get(&(at / BLOCK))
                    .ok_or_else(|| io::Error::other("audio block missing"))?;
                buf[..n].copy_from_slice(&block[within as usize..within as usize + n]);
                self.pos += n as u64;
                return Ok(n);
            }

            // 2. Instant zero-copy flash read (`pread`) from disk backing
            if let Some(disk_file) = &s.disk_file {
                let disk_avail = st
                    .disk_have
                    .available_from(at)
                    .min(limit)
                    .min(s.len.saturating_sub(at));
                if disk_avail > 0 {
                    let n = (disk_avail as usize).min(buf.len());
                    let file = Arc::clone(disk_file);
                    drop(st);
                    let got = file.read_at(&mut buf[..n], at)?;
                    if got > 0 {
                        self.pos += got as u64;
                        return Ok(got);
                    }
                    // Unexpected EOF on disk file: fall through and let CDN fetch if available.
                    st = s.state.lock().unwrap_or_else(|e| e.into_inner());
                    st.disk_have.remove(at, at + n as u64);
                    st.rebuild_all_have();
                    continue;
                }
            }

            if let Some(why) = &st.failed {
                return Err(io::Error::other(why.clone()));
            }
            if s.closed.load(Ordering::Relaxed) {
                return Err(io::Error::new(
                    io::ErrorKind::Interrupted,
                    "audio stream closed",
                ));
            }
            let (next, timeout) = s
                .ready
                .wait_timeout(st, READ_TIMEOUT)
                .unwrap_or_else(|e| e.into_inner());
            st = next;
            if timeout.timed_out() && st.all_have.available_from(at) == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "audio stream stalled",
                ));
            }
        }
    }
}

impl Seek for RemoteFile {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        let len = self.len() as i128;
        let next = match to {
            SeekFrom::Start(p) => p as i128,
            SeekFrom::End(d) => len + d as i128,
            SeekFrom::Current(d) => self.pos as i128 + d as i128,
        };
        if next < 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "seek before start",
            ));
        }
        self.pos = next as u64;
        Ok(self.pos)
    }
}

/// Player-side handle for prefetching seek targets and attaching resume writers.
#[derive(Clone)]
pub struct RemoteHandle(Arc<Shared>);

impl RemoteHandle {
    pub fn len(&self) -> u64 {
        self.0.len
    }

    pub fn is_empty(&self) -> bool {
        self.0.len == 0
    }

    /// Attach a `ResumeWriter` (e.g. when a preloaded stream becomes the active
    /// playing track) and immediately flush any already-buffered RAM blocks.
    pub fn attach_resume_writer(&self, writer: Arc<ResumeWriter>) {
        let snapshot: Vec<(u64, Vec<u8>)> = {
            let mut rw = self
                .0
                .resume_writer
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            *rw = Some(Arc::clone(&writer));
            let st = self.0.state.lock().unwrap_or_else(|e| e.into_inner());
            let mut out = Vec::new();
            for &(start, end) in &st.mem_have.0 {
                let mut at = start;
                while at < end {
                    let idx = at / BLOCK;
                    let within = (at % BLOCK) as usize;
                    let take = ((end - at).min(BLOCK - within as u64)) as usize;
                    if let Some(block) = st.blocks.get(&idx) {
                        out.push((at, block[within..within + take].to_vec()));
                    }
                    at += take as u64;
                }
            }
            out
        };
        for (off, bytes) in snapshot {
            writer.write_chunk(off, &bytes);
        }
        writer.flush_meta();
    }

    /// Move the download head to `byte` and wait up to `wait` until it's available.
    pub async fn prefetch(&self, byte: u64, wait: Duration) {
        if self.0.len == 0 {
            return;
        }
        let byte = byte.min(self.0.len.saturating_sub(1));
        if self.0.covered(byte) {
            return;
        }
        self.0.head.store(byte, Ordering::Relaxed);
        let deadline = tokio::time::Instant::now() + wait;
        loop {
            let notified = self.0.ready_notify.notified();
            if self.0.covered(byte) {
                return;
            }
            if self
                .0
                .state
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .failed
                .is_some()
            {
                return;
            }
            let now = tokio::time::Instant::now();
            if now >= deadline {
                break;
            }
            if tokio::time::timeout(deadline - now, notified).await.is_err() {
                break;
            }
        }
    }

    /// Close the background downloader early if no longer needed.
    pub fn cancel(&self) {
        self.0.closed.store(true, Ordering::Relaxed);
        self.0.ready.notify_all();
        self.0.ready_notify.notify_waiters();
    }
}

pub struct Opened {
    pub reader: RemoteFile,
    pub handle: RemoteHandle,
    pub len: u64,
    pub content_type: Option<String>,
}

fn range_request(
    url: &str,
    user_agent: Option<&'static str>,
    start: u64,
    end: u64,
) -> reqwest::RequestBuilder {
    let mut req = super::http::client()
        .get(url)
        .timeout(CHUNK_TIMEOUT)
        .header("Range", format!("bytes={start}-{}", end - 1));
    if let Some(ua) = user_agent {
        req = req.header("User-Agent", ua);
    }
    req
}

/// "bytes 0-196607/7500000" -> 7500000
fn total_from_content_range(v: &str) -> Option<u64> {
    v.rsplit('/').next()?.trim().parse().ok()
}

/// Open a remote stream trying `urls` in order. Once the first chunk arrives,
/// spawns a background `fill()` loop with full mirror failover and optional
/// URL re-resolution on 403/410.
pub async fn open_urls(
    urls: &[String],
    user_agent: Option<&'static str>,
    min_len: u64,
    refresher: Option<UrlRefresher>,
    resume_writer: Option<Arc<ResumeWriter>>,
) -> Result<Opened, NativeError> {
    let mut last_err = NativeError::Network("no CDN mirrors provided".into());

    for (idx, url) in urls.iter().enumerate() {
        match open_single_mirror(
            url,
            urls,
            idx,
            user_agent,
            min_len,
            refresher.clone(),
            resume_writer.clone(),
        )
        .await
        {
            Ok(opened) => return Ok(opened),
            Err(e) => {
                warn!("[native remote] mirror {idx} failed ({e}), trying next");
                last_err = e;
            }
        }
    }
    Err(last_err)
}

async fn open_single_mirror(
    url: &str,
    all_urls: &[String],
    winning_idx: usize,
    user_agent: Option<&'static str>,
    min_len: u64,
    refresher: Option<UrlRefresher>,
    resume_writer: Option<Arc<ResumeWriter>>,
) -> Result<Opened, NativeError> {
    let mut res = range_request(url, user_agent, 0, FIRST)
        .send()
        .await
        .map_err(|e| NativeError::Network(format!("cdn open: {e}")))?;
    let status = res.status();
    if !status.is_success() {
        return Err(NativeError::Network(format!("cdn open returned {status}")));
    }
    let ranged = status.as_u16() == 206;
    let len = if ranged {
        res.headers()
            .get(reqwest::header::CONTENT_RANGE)
            .and_then(|v| v.to_str().ok())
            .and_then(total_from_content_range)
    } else {
        res.content_length()
    }
    .filter(|&n| n > min_len)
    .ok_or_else(|| NativeError::Playback("cdn returned empty or unsized audio".into()))?;

    let content_type = res
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);
    let final_url = res.url().to_string();

    let shared = Arc::new(Shared {
        state: Mutex::new(State {
            blocks: HashMap::new(),
            mem_have: Ranges::default(),
            disk_have: Ranges::default(),
            all_have: Ranges::default(),
            failed: None,
        }),
        ready: Condvar::new(),
        ready_notify: tokio::sync::Notify::new(),
        len,
        head: AtomicU64::new(0),
        readers: AtomicUsize::new(0),
        closed: AtomicBool::new(false),
        disk_file: None,
        resume_writer: Mutex::new(resume_writer),
    });

    let bg = Arc::clone(&shared);
    if ranged {
        let mut pos = 0u64;
        let first = FIRST.min(len);
        while let Some(chunk) = res
            .chunk()
            .await
            .map_err(|e| NativeError::Network(format!("cdn first chunk: {e}")))?
        {
            let take = chunk.len().min((first - pos) as usize);
            shared.write_at(pos, &chunk[..take]);
            pos += take as u64;
            if pos >= first {
                break;
            }
        }
        if pos == 0 {
            return Err(NativeError::Network("cdn sent empty initial chunk".into()));
        }

        // Put resolved final URL first, followed by backup mirrors.
        let mut mirrors = Vec::with_capacity(all_urls.len());
        mirrors.push(final_url);
        for (i, u) in all_urls.iter().enumerate() {
            if i != winning_idx && !mirrors.iter().any(|m| m == u) {
                mirrors.push(u.clone());
            }
        }
        tokio::spawn(fill(bg, mirrors, user_agent, Some(pos), refresher));
    } else {
        // Server ignored Range header: stream the single response sequentially.
        tokio::spawn(async move {
            let mut pos = 0u64;
            loop {
                if bg.closed.load(Ordering::Relaxed) {
                    return;
                }
                match res.chunk().await {
                    Ok(Some(chunk)) => {
                        bg.write_at(pos, &chunk);
                        pos += chunk.len() as u64;
                    }
                    Ok(None) => return,
                    Err(e) => {
                        bg.fail(format!("audio stream: {e}"));
                        return;
                    }
                }
            }
        });
    }

    Ok(Opened {
        reader: RemoteFile::new(Arc::clone(&shared), None),
        handle: RemoteHandle(shared),
        len,
        content_type,
    })
}

/// Open a file already on disk (either a 100% offline download OR a partial/complete
/// `resume_cache` entry). Zero network I/O is performed during open!
///
/// If `disk_ranges` does not cover `[0, file_len)` and `refresher` is provided,
/// a background task lazily resolves fresh CDN URLs and streams any missing gaps
/// seamlessly into `Shared` and `resume_writer`.
pub fn open_disk(
    path: &Path,
    file_len: u64,
    disk_ranges: Vec<(u64, u64)>,
    content_type: Option<String>,
    refresher: Option<UrlRefresher>,
    resume_writer: Option<Arc<ResumeWriter>>,
) -> Result<Opened, NativeError> {
    let file = File::open(path)
        .map_err(|e| NativeError::Playback(format!("cannot open local audio file: {e}")))?;
    let ranges = Ranges::from_vec(disk_ranges);
    let complete = ranges.is_complete(file_len);

    let shared = Arc::new(Shared {
        state: Mutex::new(State {
            blocks: HashMap::new(),
            mem_have: Ranges::default(),
            disk_have: ranges.clone(),
            all_have: ranges,
            failed: None,
        }),
        ready: Condvar::new(),
        ready_notify: tokio::sync::Notify::new(),
        len: file_len,
        head: AtomicU64::new(0),
        readers: AtomicUsize::new(0),
        closed: AtomicBool::new(false),
        disk_file: Some(Arc::new(file)),
        resume_writer: Mutex::new(resume_writer),
    });

    if !complete {
        if let Some(refresh) = refresher {
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                let bg = Arc::clone(&shared);
                handle.spawn(async move {
                    fill(bg, Vec::new(), None, None, Some(refresh)).await;
                });
            } else if let Some(rt) = crate::TOKIO_RUNTIME.get() {
                let bg = Arc::clone(&shared);
                rt.spawn(async move {
                    fill(bg, Vec::new(), None, None, Some(refresh)).await;
                });
            }
        }
    }

    Ok(Opened {
        reader: RemoteFile::new(Arc::clone(&shared), None),
        handle: RemoteHandle(shared),
        len: file_len,
        content_type,
    })
}

#[derive(Debug)]
enum ChunkErr {
    /// Expired signed URL (403/404/410) — ask refresher for fresh mirrors.
    Expired(String),
    /// Mirror error / timeout / connection drop — rotate to next mirror.
    Transient(String),
}

/// Continuously fill missing ranges around `shared.head` with multi-mirror
/// failover, expired-URL re-resolution, and network-switch recovery.
async fn fill(
    shared: Arc<Shared>,
    mut mirrors: Vec<String>,
    user_agent: Option<&'static str>,
    mut last_end: Option<u64>,
    refresher: Option<UrlRefresher>,
) {
    let mut size = MIN_CHUNK;
    let mut mirror_idx = 0usize;
    let mut consecutive_failures = 0u32;
    let mut refreshed_for_burst = false;
    let mut tail_done = false;
    let mut last_net_epoch = NETWORK_EPOCH.load(Ordering::Relaxed);

    loop {
        if shared.closed.load(Ordering::Relaxed) {
            return;
        }

        // Reset failure budget if Android just switched networks.
        let net_epoch = NETWORK_EPOCH.load(Ordering::Relaxed);
        if net_epoch != last_net_epoch {
            last_net_epoch = net_epoch;
            consecutive_failures = 0;
            refreshed_for_burst = false;
            last_end = None;
        }

        let head = shared.head.load(Ordering::Relaxed);
        let gap = {
            let st = shared.state.lock().unwrap_or_else(|e| e.into_inner());
            st.all_have.next_gap(head, shared.len)
        };
        let Some((mut start, mut gap_end)) = gap else {
            return;
        };

        // If we are far enough ahead of playhead, optionally fetch the final 64 KB
        // once (when mirroring to resume_cache) so offline Ogg seeking works
        // without hitting the network on cold restart.
        if start < head || start >= head + AHEAD {
            let want_tail = !tail_done
                && shared.len > FIRST + TAIL_PREFETCH
                && shared.len <= TAIL_PREFETCH_MAX_LEN
                && shared
                    .resume_writer
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .is_some();
            if want_tail {
                let tail_start = shared.len.saturating_sub(TAIL_PREFETCH);
                let tail_gap = shared
                    .state
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .all_have
                    .next_gap(tail_start, shared.len);
                tail_done = true;
                if let Some((ts, te)) = tail_gap {
                    if ts >= tail_start {
                        start = ts;
                        gap_end = te;
                    } else {
                        tokio::time::sleep(Duration::from_millis(250)).await;
                        last_end = None;
                        continue;
                    }
                } else {
                    tokio::time::sleep(Duration::from_millis(250)).await;
                    last_end = None;
                    continue;
                }
            } else {
                tokio::time::sleep(Duration::from_millis(250)).await;
                last_end = None;
                continue;
            }
        }

        // Lazily acquire initial mirrors (e.g. partial resume_cache entry).
        if mirrors.is_empty() {
            if let Some(ref refresh) = refresher {
                match refresh().await {
                    Ok(fresh) if !fresh.is_empty() => {
                        mirrors = fresh;
                        mirror_idx = 0;
                        consecutive_failures = 0;
                    }
                    Ok(_) => {
                        consecutive_failures += 1;
                    }
                    Err(e) => {
                        consecutive_failures += 1;
                        debug!("[native remote] lazy CDN resolve failed: {e}");
                    }
                }
            }
            if mirrors.is_empty() {
                if consecutive_failures >= 6 {
                    shared.fail("cannot resolve Spotify CDN for remaining audio".into());
                    return;
                }
                tokio::time::sleep(Duration::from_millis(400 * consecutive_failures as u64)).await;
                continue;
            }
        }

        size = if last_end == Some(start) {
            (size * 2).min(MAX_CHUNK)
        } else {
            MIN_CHUNK
        };
        let end = (start + size).min(gap_end);
        let url = mirrors[mirror_idx % mirrors.len()].clone();

        match fetch_into(&shared, &url, user_agent, start, end).await {
            Ok(reached) => {
                consecutive_failures = 0;
                refreshed_for_burst = false;
                last_end = Some(reached);
            }
            Err(ChunkErr::Expired(why)) => {
                warn!("[native remote] CDN URL expired ({why}), refreshing mirrors");
                last_end = None;
                if !refreshed_for_burst {
                    refreshed_for_burst = true;
                    if let Some(ref refresh) = refresher {
                        match refresh().await {
                            Ok(fresh) if !fresh.is_empty() => {
                                mirrors = fresh;
                                mirror_idx = 0;
                                continue;
                            }
                            Ok(_) => {}
                            Err(e) => warn!("[native remote] CDN refresh failed: {e}"),
                        }
                    }
                }
                mirror_idx = mirror_idx.wrapping_add(1);
                consecutive_failures += 1;
                if consecutive_failures >= 6 {
                    shared.fail(why);
                    return;
                }
                tokio::time::sleep(Duration::from_millis(350 * consecutive_failures as u64)).await;
            }
            Err(ChunkErr::Transient(why)) => {
                consecutive_failures += 1;
                last_end = None;
                warn!(
                    "[native remote] range {start}-{end} failed on mirror {}: {why} (attempt {consecutive_failures})",
                    mirror_idx % mirrors.len()
                );
                // Immediately rotate to next CDN mirror.
                mirror_idx = mirror_idx.wrapping_add(1);
                // If we've cycled through all mirrors, try refreshing CDN URLs once.
                if consecutive_failures as usize >= mirrors.len() && !refreshed_for_burst {
                    refreshed_for_burst = true;
                    if let Some(ref refresh) = refresher {
                        if let Ok(fresh) = refresh().await {
                            if !fresh.is_empty() {
                                mirrors = fresh;
                                mirror_idx = 0;
                                continue;
                            }
                        }
                    }
                }
                if consecutive_failures >= 6 {
                    shared.fail(why);
                    return;
                }
                let backoff = Duration::from_millis((300 * consecutive_failures as u64).min(2000));
                tokio::time::sleep(backoff).await;
            }
        }
    }
}

async fn fetch_into(
    shared: &Shared,
    url: &str,
    user_agent: Option<&'static str>,
    start: u64,
    end: u64,
) -> Result<u64, ChunkErr> {
    let mut res = range_request(url, user_agent, start, end)
        .send()
        .await
        .map_err(|e| ChunkErr::Transient(e.to_string()))?;
    let status = res.status();
    if matches!(status.as_u16(), 401 | 403 | 404 | 410) {
        return Err(ChunkErr::Expired(format!("HTTP {status}")));
    }
    if status.as_u16() != 206 {
        return Err(ChunkErr::Transient(format!(
            "expected HTTP 206, got {status}"
        )));
    }
    let mut pos = start;
    while let Some(chunk) = res
        .chunk()
        .await
        .map_err(|e| ChunkErr::Transient(e.to_string()))?
    {
        let take = chunk.len().min((end - pos) as usize);
        shared.write_at(pos, &chunk[..take]);
        pos += take as u64;
        if pos >= end || shared.closed.load(Ordering::Relaxed) {
            break;
        }
        // Bail early if the decoder jumped somewhere outside this range.
        let head = shared.head.load(Ordering::Relaxed);
        if (head < start || head >= end) && !shared.covered(head) {
            break;
        }
    }
    if pos == start {
        return Err(ChunkErr::Transient("empty range response".into()));
    }
    Ok(pos)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges_merge_and_gaps() {
        let mut r = Ranges::default();
        r.insert(10, 20);
        r.insert(30, 40);
        r.insert(20, 30);
        assert_eq!(r.0, vec![(10, 40)]);
        assert_eq!(r.available_from(15), 25);
        assert_eq!(r.next_gap(15, 100), Some((40, 100)));
        r.insert(40, 100);
        assert_eq!(r.next_gap(50, 100), Some((0, 10)));
        r.insert(0, 10);
        assert!(r.is_complete(100));
        assert_eq!(r.next_gap(0, 100), None);
    }

    #[test]
    fn disk_backed_reader_reads_and_seeks_without_network() {
        let path = std::env::temp_dir().join(format!(
            "musique-remote-disk-{}.bin",
            std::process::id()
        ));
        let data: Vec<u8> = (0..4096u32).map(|i| (i % 251) as u8).collect();
        std::fs::write(&path, &data).unwrap();

        let opened = open_disk(&path, data.len() as u64, vec![(0, data.len() as u64)], None, None, None).unwrap();
        let mut reader = opened.reader;
        reader.seek(SeekFrom::Start(1000)).unwrap();
        let mut buf = vec![0u8; 500];
        reader.read_exact(&mut buf).unwrap();
        assert_eq!(buf, data[1000..1500]);

        let _ = std::fs::remove_file(&path);
    }
}
