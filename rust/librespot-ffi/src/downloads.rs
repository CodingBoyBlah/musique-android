//! Offline downloads, like Spotify Premium's "Download" (DownloadsNative.kt).
//!
//! Downloaded songs and episodes live in `filesDir/downloads/<account>/`, never in the cache dir
//! Android may clear, and outside librespot's stream cache size limit. Next to each encrypted audio
//! file librespot keeps its AES key and the item's metadata (see the patched
//! `librespot_core::cache::Cache`), so a download plays with no network. This module owns the
//! explicit index (`index.json`: uri -> file) and the download / removal work. Which playlists,
//! albums and shows are downloaded is the app's business (Kotlin keeps that list); here every
//! entry is one playable item.
//!
//! Only the signed-in account gets a download location: its directory is named after the
//! account's username, so another account on the same install never sees (or plays) them.

use std::{
    collections::{BTreeMap, HashMap},
    fs,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{SystemTime, UNIX_EPOCH},
};

use librespot_core::{Error, FileId, Session, SpotifyId, SpotifyUri, cache::Cache};
use librespot_metadata::{Episode, Metadata, Track, audio::AudioFileFormat};
use once_cell::sync::Lazy;
use serde::{Deserialize, Serialize};

/// Download qualities offered in settings, in the order of the app's enum.
#[derive(Clone, Copy, Debug)]
pub enum Quality {
    /// About 96 kbit/s.
    Normal,
    /// About 160 kbit/s.
    High,
    /// About 320 kbit/s (Premium).
    VeryHigh,
}

impl Quality {
    pub fn from_index(index: i32) -> Self {
        match index {
            0 => Self::Normal,
            1 => Self::High,
            _ => Self::VeryHigh,
        }
    }

    /// Formats to try, best match first, the same fallbacks the player uses.
    fn formats(self) -> [AudioFileFormat; 7] {
        use AudioFileFormat::*;
        match self {
            Self::Normal => [OGG_VORBIS_96, MP3_96, OGG_VORBIS_160, MP3_160, MP3_256, OGG_VORBIS_320, MP3_320],
            Self::High => [OGG_VORBIS_160, MP3_160, OGG_VORBIS_96, MP3_96, MP3_256, OGG_VORBIS_320, MP3_320],
            Self::VeryHigh => [OGG_VORBIS_320, MP3_320, MP3_256, OGG_VORBIS_160, MP3_160, OGG_VORBIS_96, MP3_96],
        }
    }
}

/// One downloaded song or episode.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Entry {
    pub uri: String,
    /// The item actually played when Spotify relinked `uri` to another release.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub played_uri: Option<String>,
    pub file_id: String,
    pub format: String,
    pub size: u64,
    pub downloaded_at: u64,
}

/// The session's cache (clones share its download location) and the app's files dir.
static CACHE: Lazy<Mutex<Option<(Cache, PathBuf)>>> = Lazy::new(|| Mutex::new(None));
/// Guards `index.json` reads and writes.
static INDEX_LOCK: Mutex<()> = Mutex::new(());
/// Cancel flags of downloads in progress, by uri.
static RUNNING: Lazy<Mutex<HashMap<String, Arc<AtomicBool>>>> = Lazy::new(|| Mutex::new(HashMap::new()));

struct RunningDownload<'a> {
    uri: &'a str,
    cancelled: Arc<AtomicBool>,
}

impl<'a> RunningDownload<'a> {
    fn start(uri: &'a str) -> Result<Self, Error> {
        let mut running = RUNNING.lock().unwrap();
        if running.contains_key(uri) {
            return Err(Error::failed_precondition("download already running"));
        }
        let cancelled = Arc::new(AtomicBool::new(false));
        running.insert(uri.to_owned(), cancelled.clone());
        Ok(Self { uri, cancelled })
    }

    fn check(&self) -> Result<(), Error> {
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(Error::unavailable("download cancelled"));
        }
        Ok(())
    }
}

impl Drop for RunningDownload<'_> {
    fn drop(&mut self) {
        RUNNING.lock().unwrap().remove(self.uri);
    }
}

/// Remembers the session's freshly built cache and gives it the download location of the account
/// that last signed in (saved in `downloads/account`), so downloads play offline before any
/// connection. Called from session setup only.
pub fn register_cache(cache: &Cache, files_dir: &Path) {
    let mut current = CACHE.lock().unwrap();
    let account = fs::read_to_string(account_file(files_dir)).ok();
    let location = account.as_deref().and_then(account_dir_name).map(|name| files_dir.join("downloads").join(name));
    if let Err(e) = cache.set_download_location(location) {
        warn!("cannot prepare the downloads dir: {e}");
    }
    *current = Some((cache.clone(), files_dir.to_owned()));
}

fn account_file(files_dir: &Path) -> PathBuf {
    files_dir.join("downloads").join("account")
}

/// Points downloads at `username`'s directory, or at nothing when signed out. Each account only
/// ever sees (and plays) its own downloads.
pub fn set_account(username: Option<&str>) -> Result<(), Error> {
    let mut guard = CACHE.lock().unwrap();
    if guard.is_none() {
        let files_dir = crate::FILES_DIR.get().ok_or_else(|| Error::failed_precondition("files directory unavailable"))?;
        let cache = Cache::new(None, None, crate::CACHE_DIR.get().map(PathBuf::as_path), None)?;
        *guard = Some((cache, files_dir.clone()));
    }
    let (cache, files_dir) = guard.as_ref().expect("cache initialized above");
    let name = username.and_then(account_dir_name);
    let location = name.as_ref().map(|n| files_dir.join("downloads").join(n));
    if cache.download_location() == location {
        if username.is_none() {
            let _ = fs::remove_file(account_file(files_dir));
        }
        return Ok(());
    }
    fs::create_dir_all(files_dir.join("downloads"))?;
    match (&name, username) {
        (Some(_), Some(user)) => fs::write(account_file(files_dir), user)?,
        _ => {
            let _ = fs::remove_file(account_file(files_dir));
        }
    }
    cache.set_download_location(location)
}

fn account_dir_name(username: &str) -> Option<String> {
    let name: String = username
        .trim()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
        .collect();
    (!name.is_empty() && name != "." && name != "..").then_some(name)
}

/// The signed-in account's download cache, with or without a live session (offline).
pub fn location() -> Option<Cache> {
    CACHE
        .lock()
        .unwrap()
        .as_ref()
        .map(|(cache, _)| cache.clone())
        .filter(|cache| cache.download_location().is_some())
}

fn location_or_err() -> Result<Cache, Error> {
    location().ok_or_else(|| Error::failed_precondition("downloads need a signed-in account"))
}

fn index_path(cache: &Cache) -> Option<PathBuf> {
    cache.download_location().map(|dir| dir.join("index.json"))
}

fn read_index(cache: &Cache) -> BTreeMap<String, Entry> {
    index_path(cache)
        .and_then(|path| fs::read(path).ok())
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

fn write_index(cache: &Cache, index: &BTreeMap<String, Entry>) -> Result<(), Error> {
    let path = index_path(cache).ok_or_else(|| Error::failed_precondition("no download location"))?;
    let tmp = path.with_extension("json.tmp");
    fs::write(&tmp, serde_json::to_vec(index).map_err(Error::internal)?)?;
    fs::rename(tmp, path)?;
    Ok(())
}

fn update_index(cache: &Cache, f: impl FnOnce(&mut BTreeMap<String, Entry>)) -> Result<(), Error> {
    let _guard = INDEX_LOCK.lock().unwrap();
    let mut index = read_index(cache);
    f(&mut index);
    write_index(cache, &index)
}

/// Every complete download whose file is still on disk.
pub fn list() -> Vec<Entry> {
    let Some(cache) = location() else { return Vec::new() };
    let _guard = INDEX_LOCK.lock().unwrap();
    read_index(&cache)
        .into_values()
        .filter(|entry| file_id_from_hex(&entry.file_id).is_ok_and(|id| cache.is_downloaded(id)))
        .collect()
}

pub fn is_downloaded(uri: &str) -> bool {
    let Some(cache) = location() else { return false };
    let _guard = INDEX_LOCK.lock().unwrap();
    read_index(&cache)
        .get(uri)
        .and_then(|entry| file_id_from_hex(&entry.file_id).ok())
        .is_some_and(|id| cache.is_downloaded(id))
}

pub fn is_offline_playable(uri: &str) -> bool {
    use protobuf::Message;
    if is_downloaded(uri) {
        return true;
    }
    let Some(cache) = location().map(Cache::for_offline_playback) else { return false };
    let Ok(id) = SpotifyUri::from_uri(uri) else { return false };
    let Some(bytes) = cache.metadata(uri) else { return false };
    let files = match id {
        SpotifyUri::Track { .. } => <Track as Metadata>::Message::parse_from_bytes(&bytes).ok()
            .and_then(|message| <Track as Metadata>::parse(&message, &id).ok())
            .map(|track| track.files),
        SpotifyUri::Episode { .. } => <Episode as Metadata>::Message::parse_from_bytes(&bytes).ok()
            .and_then(|message| <Episode as Metadata>::parse(&message, &id).ok())
            .map(|episode| episode.audio),
        _ => None,
    };
    files.is_some_and(|files| files.0.values().any(|&file| cache.is_fully_cached(file)))
}

fn file_id_from_hex(hex: &str) -> Result<FileId, ()> {
    if hex.len() != 40 || !hex.is_ascii() {
        return Err(());
    }
    let mut raw = [0u8; 20];
    for (i, byte) in raw.iter_mut().enumerate() {
        *byte = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).map_err(|_| ())?;
    }
    Ok(FileId(raw))
}

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or_default()
}

/// Fetches an item's metadata from Spotify and keeps it for offline use. Returns the uri whose
/// files to download (a relinked alternative when `uri` itself has none) and those files.
async fn refresh_metadata(
    session: &Session,
    cache: &Cache,
    uri: &SpotifyUri,
) -> Result<(SpotifyUri, HashMap<AudioFileFormat, FileId>), Error> {
    match uri {
        SpotifyUri::Track { .. } => {
            let bytes = <Track as Metadata>::request(session, uri).await?;
            cache.save_metadata(&uri.to_uri(), &bytes)?;
            let track = Track::get(session, uri).await?;
            if !track.files.0.is_empty() {
                return Ok((uri.clone(), track.files.0));
            }
            for alternative in &track.alternatives.0 {
                let Ok(bytes) = <Track as Metadata>::request(session, alternative).await else { continue };
                cache.save_metadata(&alternative.to_uri(), &bytes)?;
                if let Ok(alt) = Track::get(session, alternative).await {
                    if !alt.files.0.is_empty() {
                        return Ok((alternative.clone(), alt.files.0));
                    }
                }
            }
            Err(Error::unavailable("this song has no audio files"))
        }
        SpotifyUri::Episode { .. } => {
            let bytes = <Episode as Metadata>::request(session, uri).await?;
            cache.save_metadata(&uri.to_uri(), &bytes)?;
            let episode = Episode::get(session, uri).await?;
            if episode.audio.0.is_empty() {
                // Video-only and externally hosted episodes cannot be downloaded.
                return Err(Error::unavailable("this episode has no spotify audio"));
            }
            Ok((uri.clone(), episode.audio.0))
        }
        _ => Err(Error::invalid_argument("only songs and episodes can be downloaded")),
    }
}

/// Downloads one song or episode at `quality`, reporting `progress(done, total)` bytes.
/// An item already on disk (in any quality) only gets its metadata and key refreshed.
pub async fn download(
    session: &Session,
    uri: &str,
    quality: Quality,
    mut progress: impl FnMut(u64, u64) + Send,
) -> Result<Entry, Error> {
    let job = RunningDownload::start(uri)?;
    let account = account_dir_name(&session.username())
        .ok_or_else(|| Error::failed_precondition("downloads need a signed-in account"))?;
    let location = location_or_err()?.download_location()
        .filter(|dir| dir.file_name().is_some_and(|name| name == account.as_str()))
        .ok_or_else(|| Error::failed_precondition("the download account changed"))?;
    // Keep this job's file paths on the same account if the UI signs out while it is running.
    let cache = Cache::new::<&Path>(None, None, None, None)?;
    cache.set_download_location(Some(location))?;
    let spotify_uri = SpotifyUri::from_uri(uri)?;
    let (played, files) = refresh_metadata(session, &cache, &spotify_uri).await?;
    job.check()?;

    let existing = files.iter().find(|(_, id)| cache.is_downloaded(**id)).map(|(f, id)| (*f, *id));
    let (format, file_id) = match existing {
        Some(found) => found,
        None => quality
            .formats()
            .iter()
            .find_map(|format| files.get(format).map(|id| (*format, *id)))
            .ok_or_else(|| Error::unavailable("no downloadable format"))?,
    };

    // The key first: a file that cannot be decrypted later is no download at all.
    if cache.audio_key(file_id).is_none() {
        let id: SpotifyId = (&played).try_into()?;
        let key = session.audio_key().request(id, file_id).await?;
        job.check()?;
        cache.save_audio_key(file_id, &key.0)?;
    }

    let size = if existing.is_some() {
        cache.download_path(file_id).and_then(|p| fs::metadata(p).ok()).map(|m| m.len()).unwrap_or_default()
    } else {
        fetch_file(session, &cache, file_id, &job.cancelled, &mut progress).await?
    };
    progress(size, size);

    let entry = Entry {
        uri: uri.to_owned(),
        played_uri: (played != spotify_uri).then(|| played.to_uri()),
        file_id: file_id.to_base16(),
        format: format!("{format:?}"),
        size,
        downloaded_at: now(),
    };
    update_index(&cache, |index| {
        index.insert(uri.to_owned(), entry.clone());
    })?;
    Ok(entry)
}

async fn fetch_file(
    session: &Session,
    cache: &Cache,
    file_id: FileId,
    cancel: &AtomicBool,
    progress: &mut (impl FnMut(u64, u64) + Send),
) -> Result<u64, Error> {
    let part = cache.download_part_path(file_id).ok_or_else(|| Error::failed_precondition("no download location"))?;
    let mut out = fs::OpenOptions::new().create(true).truncate(false).read(true).write(true).open(&part)?;
    let size = librespot_audio::download_whole_file(session, file_id, &mut out, cancel, |done, total| {
        progress(done as u64, total as u64)
    })
    .await;
    match size {
        Ok(size) => {
            out.set_len(size as u64)?;
            out.sync_all()?;
            drop(out);
            cache.commit_download(file_id)?;
            Ok(size as u64)
        }
        Err(e) => {
            if cancel.load(Ordering::Relaxed) {
                let _ = fs::remove_file(&part);
            }
            Err(e)
        }
    }
}

/// Stops a download in progress; its partial file is discarded.
pub fn cancel(uri: &str) {
    if let Some(flag) = RUNNING.lock().unwrap().get(uri) {
        flag.store(true, Ordering::Relaxed);
    }
}

/// Removes downloads (file, key, metadata) unless another kept entry shares the file.
pub fn remove(uris: &[String]) -> Result<(), Error> {
    let cache = location_or_err()?;
    for uri in uris {
        cancel(uri);
    }
    let _guard = INDEX_LOCK.lock().unwrap();
    let mut index = read_index(&cache);
    let removed: Vec<Entry> = uris.iter().filter_map(|uri| index.remove(uri)).collect();
    for entry in removed {
        let shared = index.values().any(|other| other.file_id == entry.file_id);
        if !shared {
            if let Ok(id) = file_id_from_hex(&entry.file_id) {
                cache.remove_download(id)?;
            }
        }
        for uri in std::iter::once(entry.uri.as_str()).chain(entry.played_uri.as_deref()) {
            if !index.values().any(|other| other.uri == uri || other.played_uri.as_deref() == Some(uri)) {
                cache.remove_metadata(uri);
            }
        }
    }
    write_index(&cache, &index)
}

/// Deletes every download of the signed-in account.
pub fn remove_all() -> Result<(), Error> {
    let cache = location_or_err()?;
    for flag in RUNNING.lock().unwrap().values() {
        flag.store(true, Ordering::Relaxed);
    }
    let _guard = INDEX_LOCK.lock().unwrap();
    let dir = cache.download_location().ok_or_else(|| Error::failed_precondition("no download location"))?;
    for sub in ["audio", "keys", "meta"] {
        let path = dir.join(sub);
        if path.exists() {
            fs::remove_dir_all(&path)?;
        }
        fs::create_dir_all(&path)?;
    }
    write_index(&cache, &BTreeMap::new())
}

/// The saved metadata of a downloaded song or episode, as the same JSON the player listener
/// sends (TrackJson / EpisodeJson). Reads only the disk, so it works offline.
pub fn saved_json(uri: &str) -> Option<String> {
    use protobuf::Message;
    let cache = location()?.for_offline_playback();
    let spotify_uri = SpotifyUri::from_uri(uri).ok()?;
    let bytes = cache.metadata(uri)?;
    match spotify_uri {
        SpotifyUri::Track { .. } => {
            let msg = <Track as Metadata>::Message::parse_from_bytes(&bytes).ok()?;
            let track = <Track as Metadata>::parse(&msg, &spotify_uri).ok()?;
            serde_json::to_string(&crate::metadata::track::TrackJson::from(&track)).ok()
        }
        SpotifyUri::Episode { .. } => {
            let msg = <Episode as Metadata>::Message::parse_from_bytes(&bytes).ok()?;
            let episode = <Episode as Metadata>::parse(&msg, &spotify_uri).ok()?;
            serde_json::to_string(&crate::metadata::podcast::EpisodeJson::from(&episode)).ok()
        }
        _ => None,
    }
}

/// Bytes the signed-in account's downloads take on disk.
pub fn storage_used() -> u64 {
    fn walk(path: &Path) -> u64 {
        let Ok(entries) = fs::read_dir(path) else { return 0 };
        entries
            .flatten()
            .map(|entry| match entry.file_type() {
                Ok(t) if t.is_dir() => walk(&entry.path()),
                Ok(_) => entry.metadata().map(|m| m.len()).unwrap_or_default(),
                Err(_) => 0,
            })
            .sum()
    }
    location().and_then(|c| c.download_location()).map(|dir| walk(&dir)).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_ids_round_trip_through_hex() {
        let id = FileId([0xab; 20]);
        assert_eq!(file_id_from_hex(&id.to_base16()), Ok(id));
        assert!(file_id_from_hex("zz").is_err());
    }

    #[test]
    fn account_dir_names_are_safe() {
        assert_eq!(account_dir_name("31abc_DEF-9.x").as_deref(), Some("31abc_DEF-9.x"));
        assert_eq!(account_dir_name("../evil").as_deref(), Some("..evil"));
        assert_eq!(account_dir_name("..").as_deref(), None);
        assert_eq!(account_dir_name("ü").as_deref(), None);
        assert_eq!(account_dir_name(" user
").as_deref(), Some("user"));
    }
}
