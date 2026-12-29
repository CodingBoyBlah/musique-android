//! On-disk rolling audio resume cache for zero-network instant cold-start play.
//!
//! Keeps up to 3 recently played tracks/episodes under `filesDir/resume_cache/`
//! with their resolved metadata, AES key (for Spotify streams), ReplayGain,
//! sparse encrypted audio blocks, and `TrackJson`/`EpisodeJson` payload.
//!
//! When the app restarts after process kill and calls `warm_resume(uri, pos)`,
//! the native engine opens the cached entry immediately, seeks straight to
//! `pos`, and pre-decodes 4 seconds of PCM into `playout::Ring` with zero
//! network latency so pressing Play starts sound in <15ms.

use std::fs::{self, File, OpenOptions};
use std::os::unix::fs::FileExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

/// Keep up to 3 recently played entries on disk (current + recent history).
const MAX_ENTRIES: usize = 3;
/// Cap how many raw bytes we mirror to disk for a single entry (protects storage
/// on 3-hour podcasts while fully covering every normal song).
const MAX_WRITTEN_BYTES: u64 = 24 * 1024 * 1024;
/// Persist `meta.json` every ~384 KB of newly written audio (and on close/flush).
const META_FLUSH_STEP: u64 = 384 * 1024;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum ResumeSource {
    Spotify {
        track_hex: String,
        file_hex: String,
        format: u64,
        duration_ms: u64,
        key_hex: String,
        replay_gain: Option<(f32, f32)>,
    },
    External {
        url: String,
        duration_ms: u64,
        content_type: Option<String>,
    },
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct ResumeMeta {
    pub uri: String,
    pub file_len: u64,
    /// Sorted, disjoint half-open `[start, end)` ranges present in `audio.bin`.
    pub have_ranges: Vec<(u64, u64)>,
    pub source: ResumeSource,
    #[serde(default)]
    pub track_json: Option<String>,
    pub updated_at_ms: u64,
}

/// A cached entry ready to be opened by `remote` / `audio`.
#[derive(Clone, Debug)]
pub struct CachedEntry {
    pub meta: ResumeMeta,
    pub audio_path: PathBuf,
}

/// Thread-safe writer attached to an active `RemoteFile` download so incoming
/// CDN chunks are mirrored asynchronously to `resume_cache`.
pub struct ResumeWriter {
    dir: PathBuf,
    file: Arc<File>,
    meta: Arc<Mutex<ResumeMeta>>,
    written_total: AtomicU64,
    since_flush: AtomicU64,
}

impl ResumeWriter {
    /// Mirror a downloaded chunk into `audio.bin` at `offset`. Never panics;
    /// I/O failures are logged and ignored so playback is never disrupted.
    pub fn write_chunk(&self, offset: u64, bytes: &[u8]) {
        if bytes.is_empty() {
            return;
        }
        let prev = self.written_total.fetch_add(bytes.len() as u64, Ordering::Relaxed);
        if prev >= MAX_WRITTEN_BYTES {
            return;
        }
        if let Err(e) = self.file.write_all_at(bytes, offset) {
            debug!("[resume_cache] write_all_at failed: {e}");
            return;
        }
        let end = offset.saturating_add(bytes.len() as u64);
        let should_flush = {
            let mut meta = self.meta.lock().unwrap_or_else(|e| e.into_inner());
            merge_range(&mut meta.have_ranges, offset, end);
            meta.updated_at_ms = now_unix_ms();
            let acc = self
                .since_flush
                .fetch_add(bytes.len() as u64, Ordering::Relaxed)
                + bytes.len() as u64;
            let complete = meta.have_ranges.len() == 1
                && meta.have_ranges[0].0 == 0
                && meta.have_ranges[0].1 >= meta.file_len;
            acc >= META_FLUSH_STEP || complete
        };
        if should_flush {
            self.since_flush.store(0, Ordering::Relaxed);
            self.flush_meta();
        }
    }

    pub fn set_track_json(&self, json: Option<String>) {
        if json.is_none() {
            return;
        }
        {
            let mut meta = self.meta.lock().unwrap_or_else(|e| e.into_inner());
            meta.track_json = json;
            meta.updated_at_ms = now_unix_ms();
        }
        self.flush_meta();
    }

    pub fn set_replay_gain(&self, rg: Option<(f32, f32)>) {
        if rg.is_none() {
            return;
        }
        {
            let mut meta = self.meta.lock().unwrap_or_else(|e| e.into_inner());
            if let ResumeSource::Spotify { replay_gain, .. } = &mut meta.source {
                *replay_gain = rg;
            }
        }
        self.flush_meta();
    }

    pub fn flush_meta(&self) {
        let snapshot = self.meta.lock().unwrap_or_else(|e| e.into_inner()).clone();
        write_meta_atomic(&self.dir.join("meta.json"), &snapshot);
    }
}

impl Drop for ResumeWriter {
    fn drop(&mut self) {
        self.flush_meta();
    }
}

fn cache_root() -> Option<PathBuf> {
    crate::FILES_DIR.get().map(|dir| dir.join("resume_cache"))
}

fn entry_key(uri: &str) -> String {
    let mut out = String::with_capacity(uri.len().min(64));
    for c in uri.chars() {
        if c.is_ascii_alphanumeric() || matches!(c, '_' | '-') {
            out.push(c);
        } else {
            out.push('_');
        }
    }
    if out.is_empty() || out.len() > 80 {
        use sha1::{Digest, Sha1};
        let hash = Sha1::digest(uri.as_bytes());
        hash.iter().map(|b| format!("{b:02x}")).collect()
    } else {
        out
    }
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn merge_range(ranges: &mut Vec<(u64, u64)>, start: u64, end: u64) {
    if start >= end {
        return;
    }
    let mut merged = (start, end);
    let mut out = Vec::with_capacity(ranges.len() + 1);
    for &(a, b) in ranges.iter() {
        if b < merged.0 || a > merged.1 {
            out.push((a, b));
        } else {
            merged = (merged.0.min(a), merged.1.max(b));
        }
    }
    out.push(merged);
    out.sort_unstable();
    *ranges = out;
}

fn write_meta_atomic(path: &Path, meta: &ResumeMeta) {
    let Ok(bytes) = serde_json::to_vec(meta) else {
        return;
    };
    let tmp = path.with_extension("json.tmp");
    if fs::write(&tmp, &bytes).is_ok() {
        if fs::rename(&tmp, path).is_err() {
            let _ = fs::write(path, &bytes);
        }
    }
}

/// Create or reopen a `ResumeWriter` for `uri`. Evicts oldest entries beyond `MAX_ENTRIES`.
pub fn open_writer(
    uri: &str,
    file_len: u64,
    source: ResumeSource,
    track_json: Option<String>,
) -> Option<Arc<ResumeWriter>> {
    let root = cache_root()?;
    open_writer_in(&root, uri, file_len, source, track_json)
}

pub fn open_writer_in(
    root: &Path,
    uri: &str,
    file_len: u64,
    source: ResumeSource,
    track_json: Option<String>,
) -> Option<Arc<ResumeWriter>> {
    if uri.is_empty() || file_len == 0 {
        return None;
    }
    let dir = root.join(entry_key(uri));
    fs::create_dir_all(&dir).ok()?;

    let meta_path = dir.join("meta.json");
    let audio_path = dir.join("audio.bin");

    // Reuse existing cached ranges if this is the exact same file & length.
    let existing = fs::read(&meta_path)
        .ok()
        .and_then(|b| serde_json::from_slice::<ResumeMeta>(&b).ok())
        .filter(|m| m.uri == uri && m.file_len == file_len && same_file(&m.source, &source))
        .filter(|_| audio_path.is_file());

    let (have_ranges, merged_json, truncate) = match existing {
        Some(prev) => (prev.have_ranges, track_json.or(prev.track_json), false),
        None => (Vec::new(), track_json, true),
    };

    let mut opts = OpenOptions::new();
    opts.create(true).read(true).write(true);
    if truncate {
        opts.truncate(true);
    }
    let file = opts.open(&audio_path).ok()?;

    let meta = ResumeMeta {
        uri: uri.to_string(),
        file_len,
        have_ranges,
        source,
        track_json: merged_json,
        updated_at_ms: now_unix_ms(),
    };
    write_meta_atomic(&meta_path, &meta);
    prune_old_entries(root, &dir);

    Some(Arc::new(ResumeWriter {
        dir,
        file: Arc::new(file),
        meta: Arc::new(Mutex::new(meta)),
        written_total: AtomicU64::new(0),
        since_flush: AtomicU64::new(0),
    }))
}

fn same_file(a: &ResumeSource, b: &ResumeSource) -> bool {
    match (a, b) {
        (
            ResumeSource::Spotify {
                file_hex: fa,
                format: foa,
                ..
            },
            ResumeSource::Spotify {
                file_hex: fb,
                format: fob,
                ..
            },
        ) => fa == fb && foa == fob,
        (ResumeSource::External { url: ua, .. }, ResumeSource::External { url: ub, .. }) => {
            ua == ub
        }
        _ => false,
    }
}

/// Look up a cached track/episode by URI for instant zero-network resume.
pub fn load(uri: &str) -> Option<CachedEntry> {
    let root = cache_root()?;
    load_from(&root, uri)
}

pub fn load_from(root: &Path, uri: &str) -> Option<CachedEntry> {
    let dir = root.join(entry_key(uri));
    let meta_path = dir.join("meta.json");
    let audio_path = dir.join("audio.bin");
    if !audio_path.is_file() {
        return None;
    }
    let bytes = fs::read(&meta_path).ok()?;
    let meta: ResumeMeta = serde_json::from_slice(&bytes).ok()?;
    if meta.uri != uri || meta.file_len == 0 || meta.have_ranges.is_empty() {
        return None;
    }
    // Must at least have the start of the stream so headers can be probed locally.
    if meta.have_ranges[0].0 != 0 || meta.have_ranges[0].1 < 1024 {
        return None;
    }
    Some(CachedEntry { meta, audio_path })
}

/// Remove all cached resume entries (called on sign-out).
pub fn clear_all() {
    if let Some(root) = cache_root() {
        let _ = fs::remove_dir_all(&root);
    }
}

fn prune_old_entries(root: &Path, keep: &Path) {
    let Ok(entries) = fs::read_dir(root) else {
        return;
    };
    let mut dirs: Vec<(u64, PathBuf)> = entries
        .flatten()
        .filter(|e| e.file_type().is_ok_and(|t| t.is_dir()))
        .map(|e| {
            let p = e.path();
            let ts = fs::read(p.join("meta.json"))
                .ok()
                .and_then(|b| serde_json::from_slice::<ResumeMeta>(&b).ok())
                .map(|m| m.updated_at_ms)
                .unwrap_or(0);
            (ts, p)
        })
        .collect();
    if dirs.len() <= MAX_ENTRIES {
        return;
    }
    dirs.sort_by_key(|(ts, _)| *ts);
    let remove_count = dirs.len().saturating_sub(MAX_ENTRIES);
    let mut removed = 0;
    for (_, path) in dirs {
        if removed >= remove_count {
            break;
        }
        if path == keep {
            continue;
        }
        let _ = fs::remove_dir_all(&path);
        removed += 1;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn writer_and_loader_round_trip_and_prune() {
        let root = std::env::temp_dir().join(format!(
            "musique-resume-cache-test-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&root);

        for i in 0..5 {
            let uri = format!("spotify:track:000000000000000000000{i}");
            let src = ResumeSource::Spotify {
                track_hex: "00".repeat(16),
                file_hex: format!("{i:040x}"),
                format: 2,
                duration_ms: 180_000,
                key_hex: "ab".repeat(16),
                replay_gain: Some((-3.5, 0.95)),
            };
            let writer =
                open_writer_in(&root, &uri, 8192, src, Some(r#"{"name":"Song"}"#.into())).unwrap();
            writer.write_chunk(0, &vec![0x55; 4096]);
            writer.write_chunk(4096, &vec![0x66; 4096]);
            writer.flush_meta();
            std::thread::sleep(std::time::Duration::from_millis(5));
        }

        // Latest entry loads cleanly with full merged range
        let latest = load_from(&root, "spotify:track:0000000000000000000004").unwrap();
        assert_eq!(latest.meta.file_len, 8192);
        assert_eq!(latest.meta.have_ranges, vec![(0, 8192)]);
        assert_eq!(latest.meta.track_json.as_deref(), Some(r#"{"name":"Song"}"#));
        let data = fs::read(&latest.audio_path).unwrap();
        assert_eq!(data.len(), 8192);
        assert_eq!(data[0], 0x55);
        assert_eq!(data[4096], 0x66);

        // Oldest entries were pruned to MAX_ENTRIES
        let count = fs::read_dir(&root).unwrap().count();
        assert_eq!(count, MAX_ENTRIES);

        let _ = fs::remove_dir_all(&root);
    }
}
