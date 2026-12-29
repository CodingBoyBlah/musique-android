//! Musique-owned playback queue and Spotify context resolver.
//!
//! Keeps full ownership of the playback queue inside the native Rust engine:
//! * Local UI interactions, Media3 notification actions, and remote Spotify
//!   Connect commands all enter the exact same queue logic.
//! * Resolves Spotify contexts (`playlist`, `album`, `artist`, `show`,
//!   `collection`, `station`) via `spclient` `/context-resolve/v1/` with
//!   pagination and optional autoplay radio continuation.
//! * Exposes `UpcomingQueue` snapshots and `UpcomingQueueAction` edits
//!   compatible with `QueueNative.kt` (reorder, remove, Smart Shuffle).

use std::collections::{HashSet, VecDeque};
use std::hash::{Hash, Hasher};
use std::sync::atomic::{AtomicU64, Ordering};

use librespot_connect::{UpcomingQueue, UpcomingQueueAction, UpcomingTrack};
use librespot_core::{SpotifyId, SpotifyUri};
use librespot_protocol::autoplay_context_request::AutoplayContextRequest;
use rand::seq::SliceRandom;
use reqwest::Method;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::audio;
use super::spclient::{self, NativeError};
use super::token;

const MAX_PREV: usize = 50;
pub const CONNECT_NEXT_CARRIED: usize = 80;
pub const CONNECT_PREV_CARRIED: usize = 20;

static UID_COUNTER: AtomicU64 = AtomicU64::new(1);

pub fn next_uid() -> String {
    let n = UID_COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("mq{n:08x}")
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct QueueItem {
    pub uri: String,
    pub uid: String,
    /// `"queue"`, `"context"`, or `"autoplay"`.
    pub provider: String,
    #[serde(default)]
    pub smart: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub added_by: Option<String>,
}

impl QueueItem {
    pub fn new(uri: impl Into<String>, provider: &str) -> Self {
        Self {
            uri: audio::canonical_uri(&uri.into()),
            uid: next_uid(),
            provider: provider.to_string(),
            smart: false,
            added_by: None,
        }
    }

    pub fn is_manual_queue(&self) -> bool {
        self.provider == "queue" && !self.smart
    }
}

/// Snapshot of the queue for Spotify Connect state publishing.
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct ConnectQueueSnapshot {
    pub current: Option<QueueItem>,
    pub prev: Vec<QueueItem>,
    pub next: Vec<QueueItem>,
    pub context_uri: String,
    pub shuffle: bool,
    pub repeat_context: bool,
    pub repeat_track: bool,
    pub revision: String,
}

#[derive(Default)]
pub struct QueueState {
    pub context_uri: String,
    pub prev: Vec<QueueItem>,
    pub current: Option<QueueItem>,
    pub manual_queue: VecDeque<QueueItem>,
    pub context_next: VecDeque<QueueItem>,
    pub autoplay_next: VecDeque<QueueItem>,
    pub original_context: Vec<QueueItem>,
    pub next_page_urls: VecDeque<String>,
    pub shuffle: bool,
    pub repeat_context: bool,
    pub repeat_track: bool,
    pub revision: String,
}

impl QueueState {
    pub fn new() -> Self {
        Self::default()
    }

    /// Recompute `revision` hash over what remotes and `QueueNative` address.
    pub fn refresh_revision(&mut self) {
        let mut h = std::collections::hash_map::DefaultHasher::new();
        self.context_uri.hash(&mut h);
        for item in self
            .prev
            .iter()
            .rev()
            .take(CONNECT_PREV_CARRIED)
            .chain(self.current.iter())
            .chain(self.all_next_iter().take(CONNECT_NEXT_CARRIED))
        {
            item.uri.hash(&mut h);
            item.uid.hash(&mut h);
            item.provider.hash(&mut h);
            item.smart.hash(&mut h);
        }
        self.revision = h.finish().to_string();
    }

    pub fn all_next_iter(&self) -> impl Iterator<Item = &QueueItem> {
        self.manual_queue
            .iter()
            .chain(self.context_next.iter())
            .chain(self.autoplay_next.iter())
    }

    /// Replace queue from a resolved context or ordered list.
    pub fn load_list(
        &mut self,
        context_uri: String,
        items: Vec<QueueItem>,
        start_uri: Option<&str>,
        shuffle: Option<bool>,
        repeat_context: Option<bool>,
        repeat_track: Option<bool>,
        next_pages: Vec<String>,
    ) -> Option<QueueItem> {
        if let Some(s) = shuffle {
            self.shuffle = s;
        }
        if let Some(rc) = repeat_context {
            self.repeat_context = rc;
        }
        if let Some(rt) = repeat_track {
            self.repeat_track = rt;
        }
        self.context_uri = context_uri;
        self.prev.clear();
        self.manual_queue.clear();
        self.context_next.clear();
        self.autoplay_next.clear();
        self.original_context = items.clone();
        self.next_page_urls = next_pages.into_iter().collect();

        if items.is_empty() {
            if let Some(uri) = start_uri.filter(|u| is_playable_uri(u)) {
                let item = QueueItem::new(uri, "context");
                self.current = Some(item.clone());
                self.original_context = vec![item.clone()];
                self.refresh_revision();
                return Some(item);
            }
            self.current = None;
            self.refresh_revision();
            return None;
        }

        let start_canon = start_uri.map(audio::canonical_uri);
        if self.shuffle {
            let mut pool = items;
            let chosen = if let Some(ref want) = start_canon {
                if let Some(idx) = pool.iter().position(|it| it.uri == *want) {
                    pool.remove(idx)
                } else {
                    QueueItem::new(want.clone(), "context")
                }
            } else {
                let mut rng = rand::rng();
                pool.shuffle(&mut rng);
                pool.remove(0)
            };
            let mut rng = rand::rng();
            pool.shuffle(&mut rng);
            self.current = Some(chosen.clone());
            self.context_next = pool.into_iter().collect();
            self.refresh_revision();
            Some(chosen)
        } else {
            let start_idx = start_canon
                .as_deref()
                .and_then(|want| items.iter().position(|it| it.uri == want));
            match start_idx {
                Some(idx) => {
                    let prev_slice = &items[..idx];
                    let drop = prev_slice.len().saturating_sub(MAX_PREV);
                    self.prev = prev_slice[drop..].to_vec();
                    let cur = items[idx].clone();
                    self.current = Some(cur.clone());
                    self.context_next = items[idx + 1..].iter().cloned().collect();
                    self.refresh_revision();
                    Some(cur)
                }
                None => {
                    if let Some(want) = start_canon.filter(|u| is_playable_uri(u)) {
                        let cur = QueueItem::new(want, "context");
                        self.current = Some(cur.clone());
                        self.context_next = items.into_iter().collect();
                        self.refresh_revision();
                        Some(cur)
                    } else {
                        let mut iter = items.into_iter();
                        let cur = iter.next();
                        self.current = cur.clone();
                        self.context_next = iter.collect();
                        self.refresh_revision();
                        cur
                    }
                }
            }
        }
    }

    /// Append resolved pagination tracks onto `context_next` and `original_context`.
    pub fn append_page(&mut self, mut items: Vec<QueueItem>) {
        if items.is_empty() {
            return;
        }
        self.original_context.extend(items.iter().cloned());
        if self.shuffle {
            let mut rng = rand::rng();
            items.shuffle(&mut rng);
        }
        self.context_next.extend(items);
        self.refresh_revision();
    }

    /// Restore full persisted queue state on cold app startup (zero network).
    pub fn restore(
        &mut self,
        context_uri: String,
        current_uri: String,
        prev_uris: Vec<(String, bool)>,
        next_uris: Vec<(String, bool)>,
        shuffle: bool,
        repeat_context: bool,
        repeat_track: bool,
    ) {
        self.context_uri = context_uri;
        self.shuffle = shuffle;
        self.repeat_context = repeat_context;
        self.repeat_track = repeat_track;
        self.prev = prev_uris
            .into_iter()
            .filter(|(u, _)| is_playable_uri(u))
            .map(|(u, q)| QueueItem::new(u, if q { "queue" } else { "context" }))
            .collect();
        let drop = self.prev.len().saturating_sub(MAX_PREV);
        if drop > 0 {
            self.prev.drain(..drop);
        }
        self.current = is_playable_uri(&current_uri).then(|| QueueItem::new(current_uri, "context"));
        self.manual_queue.clear();
        self.context_next.clear();
        self.autoplay_next.clear();
        self.next_page_urls.clear();
        for (u, is_q) in next_uris {
            if !is_playable_uri(&u) {
                continue;
            }
            if is_q {
                self.manual_queue.push_back(QueueItem::new(u, "queue"));
            } else {
                self.context_next.push_back(QueueItem::new(u, "context"));
            }
        }
        self.original_context.clear();
        self.original_context.extend(self.prev.iter().cloned());
        if let Some(c) = &self.current {
            self.original_context.push(c.clone());
        }
        self.original_context.extend(self.context_next.iter().cloned());
        self.refresh_revision();
    }

    pub fn add_to_queue(&mut self, uri: String, added_by: Option<String>) {
        if !is_playable_uri(&uri) {
            return;
        }
        let mut item = QueueItem::new(uri, "queue");
        item.added_by = added_by;
        self.manual_queue.push_back(item);
        self.refresh_revision();
    }

    /// Replace upcoming tracks from `Spirc.setQueue` or remote Connect `set_queue`.
    pub fn set_tracks(&mut self, tracks: Vec<QueueItem>, playing_uri: Option<&str>) -> Option<QueueItem> {
        if let Some(play) = playing_uri.filter(|u| is_playable_uri(u)) {
            let want = audio::canonical_uri(play);
            if let Some(idx) = tracks.iter().position(|t| t.uri == want) {
                let mut list = tracks;
                let cur = list.remove(idx);
                self.prev.clear();
                self.current = Some(cur.clone());
                self.manual_queue.clear();
                self.context_next = list.into_iter().collect();
                self.autoplay_next.clear();
                self.original_context = self.current.iter().cloned().chain(self.context_next.iter().cloned()).collect();
                self.refresh_revision();
                return Some(cur);
            }
        }
        self.manual_queue.clear();
        self.context_next.clear();
        self.autoplay_next.clear();
        for item in tracks {
            if !is_playable_uri(&item.uri) {
                continue;
            }
            match item.provider.as_str() {
                "queue" if !item.smart => self.manual_queue.push_back(item),
                "autoplay" => self.autoplay_next.push_back(item),
                _ => self.context_next.push_back(item),
            }
        }
        self.refresh_revision();
        self.current.clone()
    }

    /// Advance to the next track. When `auto_advance` is true and `repeat_track`
    /// is enabled, replays `current`.
    pub fn advance_next(&mut self, auto_advance: bool) -> Option<QueueItem> {
        if auto_advance && self.repeat_track {
            return self.current.clone();
        }
        let next = self
            .manual_queue
            .pop_front()
            .or_else(|| self.context_next.pop_front())
            .or_else(|| {
                if self.repeat_context && !self.original_context.is_empty() {
                    let mut pool = self.original_context.clone();
                    if self.shuffle {
                        let mut rng = rand::rng();
                        pool.shuffle(&mut rng);
                    }
                    let mut iter = pool.into_iter();
                    let first = iter.next();
                    self.context_next = iter.collect();
                    first
                } else {
                    None
                }
            })
            .or_else(|| self.autoplay_next.pop_front());

        let next = next?;
        if let Some(prev) = self.current.replace(next.clone()) {
            self.prev.push(prev);
            if self.prev.len() > MAX_PREV {
                let drop = self.prev.len() - MAX_PREV;
                self.prev.drain(..drop);
            }
        }
        self.refresh_revision();
        Some(next)
    }

    /// Step backward to the previous track.
    pub fn step_prev(&mut self) -> Option<QueueItem> {
        let prev = self.prev.pop()?;
        if let Some(cur) = self.current.replace(prev.clone()) {
            if cur.is_manual_queue() {
                self.manual_queue.push_front(cur);
            } else {
                self.context_next.push_front(cur);
            }
        }
        self.refresh_revision();
        Some(prev)
    }

    /// Jump directly to a track URI in `manual_queue` or `context_next` (or `autoplay_next`).
    pub fn skip_to(&mut self, uri: &str) -> Option<QueueItem> {
        let want = audio::canonical_uri(uri);
        if let Some(pos) = self.manual_queue.iter().position(|t| t.uri == want) {
            for _ in 0..pos {
                if let Some(skipped) = self.manual_queue.pop_front() {
                    self.prev.push(skipped);
                }
            }
            let target = self.manual_queue.pop_front()?;
            if let Some(cur) = self.current.replace(target.clone()) {
                self.prev.push(cur);
            }
            self.trim_prev();
            self.refresh_revision();
            return Some(target);
        }
        if let Some(pos) = self.context_next.iter().position(|t| t.uri == want) {
            self.manual_queue.clear();
            for _ in 0..pos {
                if let Some(skipped) = self.context_next.pop_front() {
                    self.prev.push(skipped);
                }
            }
            let target = self.context_next.pop_front()?;
            if let Some(cur) = self.current.replace(target.clone()) {
                self.prev.push(cur);
            }
            self.trim_prev();
            self.refresh_revision();
            return Some(target);
        }
        if let Some(pos) = self.autoplay_next.iter().position(|t| t.uri == want) {
            self.manual_queue.clear();
            self.context_next.clear();
            for _ in 0..pos {
                if let Some(skipped) = self.autoplay_next.pop_front() {
                    self.prev.push(skipped);
                }
            }
            let target = self.autoplay_next.pop_front()?;
            if let Some(cur) = self.current.replace(target.clone()) {
                self.prev.push(cur);
            }
            self.trim_prev();
            self.refresh_revision();
            return Some(target);
        }
        None
    }

    fn trim_prev(&mut self) {
        if self.prev.len() > MAX_PREV {
            let drop = self.prev.len() - MAX_PREV;
            self.prev.drain(..drop);
        }
    }

    /// Peek up to `n` upcoming URIs (in exact playback order) for preloading
    /// and gapless preparation.
    pub fn peek_upcoming(&self, n: usize) -> Vec<String> {
        let mut out = Vec::with_capacity(n);
        if n == 0 {
            return out;
        }
        if self.repeat_track {
            if let Some(cur) = &self.current {
                out.push(cur.uri.clone());
                return out;
            }
        }
        for item in self.all_next_iter() {
            if out.len() >= n {
                return out;
            }
            out.push(item.uri.clone());
        }
        if out.len() < n && self.repeat_context {
            for item in &self.original_context {
                if out.len() >= n {
                    break;
                }
                out.push(item.uri.clone());
            }
        }
        out
    }

    pub fn set_shuffle(&mut self, enabled: bool) {
        if self.shuffle == enabled {
            return;
        }
        self.shuffle = enabled;
        if enabled {
            let mut rest: Vec<QueueItem> = self.context_next.drain(..).collect();
            let mut rng = rand::rng();
            rest.shuffle(&mut rng);
            self.context_next = rest.into_iter().collect();
        } else if !self.original_context.is_empty() {
            // Restore unshuffled order after current track
            let cur_uri = self.current.as_ref().map(|c| c.uri.as_str());
            let idx = cur_uri
                .and_then(|u| self.original_context.iter().position(|it| it.uri == u))
                .map(|i| i + 1)
                .unwrap_or(0);
            self.context_next = self.original_context[idx..].iter().cloned().collect();
        }
        self.refresh_revision();
    }

    pub fn set_repeat(&mut self, repeat_context: bool, repeat_track: bool) {
        self.repeat_context = repeat_context;
        self.repeat_track = repeat_track;
        self.refresh_revision();
    }

    pub fn needs_next_page(&self) -> bool {
        !self.next_page_urls.is_empty() && self.context_next.len() < 15
    }

    pub fn pop_next_page_url(&mut self) -> Option<String> {
        self.next_page_urls.pop_front()
    }

    pub fn needs_autoplay(&self) -> bool {
        !self.repeat_context
            && !self.repeat_track
            && self.manual_queue.is_empty()
            && self.context_next.len() <= 2
            && self.autoplay_next.len() < 5
            && self.next_page_urls.is_empty()
            && self.current.is_some()
    }

    pub fn set_autoplay(&mut self, uris: Vec<String>) {
        self.autoplay_next = uris
            .into_iter()
            .filter(|u| is_playable_uri(u))
            .map(|u| QueueItem::new(u, "autoplay"))
            .collect();
        self.refresh_revision();
    }

    /// Snapshot compatible with `QueueNative.snapshot` / `NowPlayingQueueViewModel`.
    pub fn upcoming_snapshot(&self) -> UpcomingQueue {
        let (current_uri, current_uid) = self
            .current
            .as_ref()
            .map(|c| (c.uri.clone(), c.uid.clone()))
            .unwrap_or_default();
        let tracks = self
            .all_next_iter()
            .take(80)
            .map(|t| UpcomingTrack {
                uri: t.uri.clone(),
                uid: t.uid.clone(),
                provider: t.provider.clone(),
                smart: t.smart,
            })
            .collect();
        UpcomingQueue {
            current_uri,
            current_uid,
            context_uri: self.context_uri.clone(),
            tracks,
        }
    }

    /// Apply a queue edit / Smart Shuffle action from `QueueNative.update`.
    pub fn apply_upcoming_action(&mut self, action: UpcomingQueueAction) -> bool {
        match action {
            UpcomingQueueAction::Edit { expected, keep } => {
                if expected != self.upcoming_snapshot() {
                    return false;
                }
                let visible: Vec<QueueItem> = self.all_next_iter().take(80).cloned().collect();
                let tail_manual_skip = self.manual_queue.len().min(80);
                let tail_context_skip = self
                    .context_next
                    .len()
                    .min(80usize.saturating_sub(tail_manual_skip));
                let tail_autoplay_skip = self
                    .autoplay_next
                    .len()
                    .min(80usize.saturating_sub(tail_manual_skip + tail_context_skip));

                let mut seen = HashSet::with_capacity(keep.len());
                let mut new_manual = VecDeque::new();
                let mut new_context = VecDeque::new();
                let mut new_autoplay = VecDeque::new();
                for &idx in &keep {
                    let Some(item) = visible.get(idx) else {
                        return false;
                    };
                    if !seen.insert(idx) {
                        return false;
                    }
                    if item.provider == "autoplay" {
                        new_autoplay.push_back(item.clone());
                    } else if item.is_manual_queue() {
                        new_manual.push_back(item.clone());
                    } else {
                        new_context.push_back(item.clone());
                    }
                }
                // Preserve anything beyond the 80-item visible window
                new_manual.extend(self.manual_queue.drain(tail_manual_skip..));
                new_context.extend(self.context_next.drain(tail_context_skip..));
                new_autoplay.extend(self.autoplay_next.drain(tail_autoplay_skip..));
                self.manual_queue = new_manual;
                self.context_next = new_context;
                self.autoplay_next = new_autoplay;
                self.refresh_revision();
                true
            }
            UpcomingQueueAction::AddSmart { context_uri, tracks } => {
                if !self.context_uri.is_empty() && self.context_uri != context_uri {
                    return false;
                }
                // Interleave smart tracks every 3rd slot in context_next (matches Spotify Smart Shuffle)
                let mut smart_items: VecDeque<QueueItem> = tracks
                    .into_iter()
                    .filter(|u| is_playable_uri(u))
                    .map(|u| QueueItem {
                        uri: audio::canonical_uri(&u),
                        uid: next_uid(),
                        provider: "queue".to_string(),
                        smart: true,
                        added_by: None,
                    })
                    .collect();
                if smart_items.is_empty() {
                    return false;
                }
                let old_ctx: Vec<QueueItem> = self
                    .context_next
                    .drain(..)
                    .filter(|t| !t.smart)
                    .collect();
                let mut merged = VecDeque::with_capacity(old_ctx.len() + smart_items.len());
                for (i, item) in old_ctx.into_iter().enumerate() {
                    merged.push_back(item);
                    if i % 3 == 1 {
                        if let Some(s) = smart_items.pop_front() {
                            merged.push_back(s);
                        }
                    }
                }
                merged.extend(smart_items);
                self.context_next = merged;
                self.refresh_revision();
                true
            }
            UpcomingQueueAction::RemoveSmart => {
                self.context_next.retain(|t| !t.smart);
                self.manual_queue.retain(|t| !t.smart);
                self.refresh_revision();
                true
            }
        }
    }

    pub fn prev_tracks_dto(&self) -> Vec<(String, bool)> {
        self.prev
            .iter()
            .map(|t| (t.uri.clone(), t.is_manual_queue()))
            .collect()
    }

    pub fn next_tracks_dto(&self) -> Vec<(String, bool)> {
        self.all_next_iter()
            .take(80)
            .map(|t| (t.uri.clone(), t.is_manual_queue()))
            .collect()
    }

    pub fn connect_snapshot(&self) -> ConnectQueueSnapshot {
        let prev_drop = self.prev.len().saturating_sub(CONNECT_PREV_CARRIED);
        ConnectQueueSnapshot {
            current: self.current.clone(),
            prev: self.prev[prev_drop..].to_vec(),
            next: self
                .all_next_iter()
                .take(CONNECT_NEXT_CARRIED)
                .cloned()
                .collect(),
            context_uri: self.context_uri.clone(),
            shuffle: self.shuffle,
            repeat_context: self.repeat_context,
            repeat_track: self.repeat_track,
            revision: self.revision.clone(),
        }
    }
}

pub fn is_playable_uri(uri: &str) -> bool {
    uri.starts_with("spotify:track:") || uri.starts_with("spotify:episode:")
}

/// Resolved context pages: initial tracks + any remaining page URLs.
pub struct ResolvedContext {
    pub tracks: Vec<QueueItem>,
    pub next_pages: Vec<String>,
}

/// Resolve a Spotify context URI (`playlist`, `album`, `artist`, `show`,
/// `collection`, `station`) directly through native `spclient` with 401 refresh.
pub async fn resolve_context(context_uri: &str) -> Result<ResolvedContext, NativeError> {
    if is_playable_uri(context_uri) {
        return Ok(ResolvedContext {
            tracks: vec![QueueItem::new(context_uri, "context")],
            next_pages: Vec::new(),
        });
    }

    let resolved_uri = expand_special_context(context_uri);
    let path = format!(
        "/context-resolve/v1/{}",
        url::form_urlencoded::byte_serialize(resolved_uri.as_bytes()).collect::<String>()
    );
    let mut bearer = token::bearer().await?;
    let bytes = match spclient::fetch(
        &bearer.token,
        Method::GET,
        &path,
        &[("Accept", "application/json")],
        None,
    )
    .await
    {
        Ok(b) => b,
        Err(e) if e.is_auth() => {
            bearer = token::refresh_bearer().await?;
            spclient::fetch(
                &bearer.token,
                Method::GET,
                &path,
                &[("Accept", "application/json")],
                None,
            )
            .await?
        }
        Err(e) => return Err(e),
    };

    let json: Value = serde_json::from_slice(&bytes)
        .map_err(|e| NativeError::Playback(format!("context json: {e}")))?;
    Ok(parse_context_pages(&json))
}

/// Fetch one additional context page URL (`hm://...` or `https://...`).
pub async fn fetch_context_page(page_url: &str) -> Result<ResolvedContext, NativeError> {
    let path = page_url
        .strip_prefix("hm://")
        .map(|rest| format!("/{rest}"))
        .unwrap_or_else(|| page_url.to_string());
    let bearer = token::bearer().await?;
    let bytes = if path.starts_with("http://") || path.starts_with("https://") {
        super::http::client()
            .get(&path)
            .bearer_auth(&bearer.token)
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| NativeError::Network(format!("context page: {e}")))?
            .bytes()
            .await
            .map_err(|e| NativeError::Network(format!("context page body: {e}")))?
    } else {
        spclient::fetch(
            &bearer.token,
            Method::GET,
            &path,
            &[("Accept", "application/json")],
            None,
        )
        .await?
    };
    let json: Value = serde_json::from_slice(&bytes)
        .map_err(|e| NativeError::Playback(format!("context page json: {e}")))?;
    Ok(parse_single_page(&json))
}

fn expand_special_context(uri: &str) -> String {
    if uri == "spotify:collection:tracks" || uri == "outify:liked" {
        if let Some(u) = token::cached_username() {
            return format!("spotify:user:{u}:collection");
        }
    }
    if let Some(artist) = uri.strip_prefix("outify:liked:artist:") {
        if let Some(u) = token::cached_username() {
            return format!("spotify:user:{u}:collection:artist:{artist}");
        }
    }
    uri.to_string()
}

fn parse_context_pages(root: &Value) -> ResolvedContext {
    let mut tracks = Vec::new();
    let mut next_pages = Vec::new();
    if let Some(pages) = root["pages"].as_array() {
        for page in pages {
            collect_page_tracks(page, &mut tracks);
            if let Some(url) = page["page_url"].as_str().filter(|s| !s.is_empty()) {
                if page["tracks"].as_array().is_none_or(|a| a.is_empty()) {
                    next_pages.push(url.to_string());
                }
            }
            if let Some(url) = page["next_page_url"].as_str().filter(|s| !s.is_empty()) {
                next_pages.push(url.to_string());
            }
        }
    }
    ResolvedContext { tracks, next_pages }
}

fn parse_single_page(page: &Value) -> ResolvedContext {
    let mut tracks = Vec::new();
    let mut next_pages = Vec::new();
    collect_page_tracks(page, &mut tracks);
    if let Some(url) = page["next_page_url"].as_str().filter(|s| !s.is_empty()) {
        next_pages.push(url.to_string());
    }
    ResolvedContext { tracks, next_pages }
}

fn collect_page_tracks(page: &Value, out: &mut Vec<QueueItem>) {
    let Some(list) = page["tracks"].as_array() else {
        return;
    };
    for t in list {
        let uri = t["uri"].as_str().unwrap_or_default();
        if !is_playable_uri(uri) {
            continue;
        }
        let uid = t["uid"]
            .as_str()
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .unwrap_or_else(next_uid);
        out.push(QueueItem {
            uri: uri.to_string(),
            uid,
            provider: "context".to_string(),
            smart: false,
            added_by: None,
        });
    }
}

/// Fetch autoplay/radio recommendations when a context reaches its end.
pub async fn fetch_autoplay(context_uri: &str, recent_uris: Vec<String>) -> Vec<String> {
    let Ok(session) = crate::session::with_session(Clone::clone) else {
        return Vec::new();
    };
    let req = AutoplayContextRequest {
        context_uri: Some(context_uri.to_string()),
        recent_track_uri: recent_uris,
        ..Default::default()
    };
    let Ok(ctx) = session.spclient().get_autoplay_context(&req).await else {
        return Vec::new();
    };
    ctx.pages
        .into_iter()
        .flat_map(|p| p.tracks)
        .filter_map(|t| {
            let uri = t
                .uri
                .as_deref()
                .and_then(|u| SpotifyUri::from_uri(u).ok())
                .or_else(|| {
                    let id = SpotifyId::from_raw(t.gid.as_deref()?).ok()?;
                    Some(SpotifyUri::Track { id })
                })?;
            matches!(uri, SpotifyUri::Track { .. }).then(|| uri.to_uri())
        })
        .take(30)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queue_advances_manual_before_context_and_supports_repeat() {
        let mut q = QueueState::new();
        let items = vec![
            QueueItem::new("spotify:track:0000000000000000000001", "context"),
            QueueItem::new("spotify:track:0000000000000000000002", "context"),
            QueueItem::new("spotify:track:0000000000000000000003", "context"),
        ];
        let first = q
            .load_list("spotify:album:abc".into(), items, None, Some(false), Some(false), Some(false), vec![])
            .unwrap();
        assert_eq!(first.uri, "spotify:track:0000000000000000000001");

        q.add_to_queue("spotify:track:0000000000000000000099".into(), None);
        assert_eq!(
            q.advance_next(false).unwrap().uri,
            "spotify:track:0000000000000000000099"
        );
        assert_eq!(
            q.advance_next(false).unwrap().uri,
            "spotify:track:0000000000000000000002"
        );

        // Repeat-track replays current on auto_advance, advances on manual skip
        q.set_repeat(false, true);
        assert_eq!(
            q.advance_next(true).unwrap().uri,
            "spotify:track:0000000000000000000002"
        );
        assert_eq!(
            q.advance_next(false).unwrap().uri,
            "spotify:track:0000000000000000000003"
        );

        // Repeat-context wraps around
        q.set_repeat(true, false);
        assert_eq!(
            q.advance_next(true).unwrap().uri,
            "spotify:track:0000000000000000000001"
        );
    }

    #[test]
    fn upcoming_edit_reorders_and_removes_cleanly() {
        let mut q = QueueState::new();
        let items = vec![
            QueueItem::new("spotify:track:0000000000000000000001", "context"),
            QueueItem::new("spotify:track:0000000000000000000002", "context"),
            QueueItem::new("spotify:track:0000000000000000000003", "context"),
        ];
        q.load_list("spotify:playlist:p".into(), items, None, Some(false), Some(false), Some(false), vec![]);
        let snap = q.upcoming_snapshot();
        assert_eq!(snap.tracks.len(), 2);
        // Reverse order of the two upcoming tracks
        let ok = q.apply_upcoming_action(UpcomingQueueAction::Edit {
            expected: snap,
            keep: vec![1, 0],
        });
        assert!(ok);
        let after = q.upcoming_snapshot();
        assert_eq!(after.tracks[0].uri, "spotify:track:0000000000000000000003");
        assert_eq!(after.tracks[1].uri, "spotify:track:0000000000000000000002");
    }

    #[test]
    fn restore_state_preserves_prev_current_and_next() {
        let mut q = QueueState::new();
        q.restore(
            "spotify:playlist:xyz".into(),
            "spotify:track:0000000000000000000002".into(),
            vec![("spotify:track:0000000000000000000001".into(), false)],
            vec![
                ("spotify:track:0000000000000000000099".into(), true),
                ("spotify:track:0000000000000000000003".into(), false),
            ],
            true,
            true,
            false,
        );
        assert_eq!(q.prev.len(), 1);
        assert_eq!(q.manual_queue.len(), 1);
        assert_eq!(q.context_next.len(), 1);
        assert!(q.shuffle && q.repeat_context && !q.repeat_track);
    }
}
