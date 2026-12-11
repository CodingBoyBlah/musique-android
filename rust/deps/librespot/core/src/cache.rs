#[cfg(unix)]
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::{
    cmp::Reverse,
    collections::HashMap,
    fs::{self, File},
    io::{self, Read, Write},
    path::{Path, PathBuf},
    sync::{Arc, Mutex, PoisonError, atomic::{AtomicU64, Ordering}},
    time::SystemTime,
};

use priority_queue::PriorityQueue;
use thiserror::Error;

use crate::{Error, FileId, authentication::Credentials, error::ErrorKind};

const CACHE_LIMITER_POISON_MSG: &str = "cache limiter mutex should not be poisoned";
static STREAM_WRITE_ID: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Error)]
pub enum CacheError {
    #[error("audio cache location is not configured")]
    Path,
}

impl From<CacheError> for Error {
    fn from(err: CacheError) -> Self {
        Error::failed_precondition(err)
    }
}

/// Some kind of data structure that holds some paths, the size of these files and a timestamp.
/// It keeps track of the file sizes and is able to pop the path with the oldest timestamp if
/// a given limit is exceeded.
struct SizeLimiter {
    queue: PriorityQueue<PathBuf, Reverse<SystemTime>>,
    sizes: HashMap<PathBuf, u64>,
    size_limit: u64,
    in_use: u64,
}

impl SizeLimiter {
    /// Creates a new instance with the given size limit.
    fn new(limit: u64) -> Self {
        Self {
            queue: PriorityQueue::new(),
            sizes: HashMap::new(),
            size_limit: limit,
            in_use: 0,
        }
    }

    /// Adds an entry to this data structure.
    ///
    /// If this file is already contained, it will be updated accordingly.
    fn add(&mut self, file: &Path, size: u64, accessed: SystemTime) {
        self.in_use += size;
        self.queue.push(file.to_owned(), Reverse(accessed));
        if let Some(old_size) = self.sizes.insert(file.to_owned(), size) {
            // It's important that decreasing happens after
            // increasing the size, to prevent an overflow.
            self.in_use -= old_size;
        }
    }

    /// Returns true if the limit is exceeded.
    fn exceeds_limit(&self) -> bool {
        self.in_use > self.size_limit
    }

    /// Returns the least recently accessed file if the size of the cache exceeds
    /// the limit.
    ///
    /// The entry is removed from the data structure, but the caller is responsible
    /// to delete the file in the file system.
    fn pop(&mut self) -> Option<PathBuf> {
        if self.exceeds_limit() {
            if let Some((next, _)) = self.queue.pop() {
                if let Some(size) = self.sizes.remove(&next) {
                    self.in_use -= size;
                } else {
                    error!("`queue` and `sizes` should have the same keys.");
                }
                Some(next)
            } else {
                error!("in_use was > 0, so the queue should have contained an item.");
                None
            }
        } else {
            None
        }
    }

    /// Updates the timestamp of an existing element. Returns `true` if the item did exist.
    fn update(&mut self, file: &Path, access_time: SystemTime) -> bool {
        self.queue
            .change_priority(file, Reverse(access_time))
            .is_some()
    }

    /// Removes an element with the specified path. Returns `true` if the item did exist.
    fn remove(&mut self, file: &Path) -> bool {
        if self.queue.remove(file).is_none() {
            return false;
        }

        if let Some(size) = self.sizes.remove(file) {
            self.in_use -= size;
        } else {
            error!("`queue` and `sizes` should have the same keys.");
        }

        true
    }
}

struct FsSizeLimiter {
    limiter: Mutex<SizeLimiter>,
}

impl FsSizeLimiter {
    /// Returns access time and file size of a given path.
    fn get_metadata(file: &Path) -> io::Result<(SystemTime, u64)> {
        let metadata = file.metadata()?;

        // The first of the following timestamps which is available will be chosen as access time:
        // 1. Access time
        // 2. Modification time
        // 3. Creation time
        // 4. Current time
        let access_time = metadata
            .accessed()
            .or_else(|_| metadata.modified())
            .or_else(|_| metadata.created())
            .unwrap_or_else(|_| SystemTime::now());

        let size = metadata.len();

        Ok((access_time, size))
    }

    /// Recursively search a directory for files and add them to the `limiter` struct.
    fn init_dir(limiter: &mut SizeLimiter, path: &Path) {
        let list_dir = match fs::read_dir(path) {
            Ok(list_dir) => list_dir,
            Err(e) => {
                warn!("Could not read directory {path:?} in cache dir: {e}");
                return;
            }
        };

        for entry in list_dir {
            let entry = match entry {
                Ok(entry) => entry,
                Err(e) => {
                    warn!("Could not directory {path:?} in cache dir: {e}");
                    return;
                }
            };

            match entry.file_type() {
                Ok(file_type) if file_type.is_dir() || file_type.is_symlink() => {
                    Self::init_dir(limiter, &entry.path())
                }
                Ok(file_type) if file_type.is_file() => {
                    let path = entry.path();
                    match Self::get_metadata(&path) {
                        Ok((access_time, size)) => {
                            limiter.add(&path, size, access_time);
                        }
                        Err(e) => {
                            warn!("Could not read file {path:?} in cache dir: {e}")
                        }
                    }
                }
                Ok(ft) => {
                    warn!(
                        "File {:?} in cache dir has unsupported type {:?}",
                        entry.path(),
                        ft
                    )
                }
                Err(e) => {
                    warn!(
                        "Could not get type of file {:?} in cache dir: {}",
                        entry.path(),
                        e
                    )
                }
            };
        }
    }

    fn add(&self, file: &Path, size: u64) {
        self.limiter
            .lock()
            .expect(CACHE_LIMITER_POISON_MSG)
            .add(file, size, SystemTime::now())
    }

    fn touch(&self, file: &Path) -> bool {
        self.limiter
            .lock()
            .expect(CACHE_LIMITER_POISON_MSG)
            .update(file, SystemTime::now())
    }

    fn remove(&self, file: &Path) -> bool {
        self.limiter
            .lock()
            .expect(CACHE_LIMITER_POISON_MSG)
            .remove(file)
    }

    fn prune_internal<F: FnMut() -> Option<PathBuf>>(mut pop: F) -> Result<(), Error> {
        let mut first = true;
        let mut count = 0;
        let mut last_error = None;

        while let Some(file) = pop() {
            if first {
                debug!("Cache dir exceeds limit, removing least recently used files.");
                first = false;
            }

            let res = fs::remove_file(&file);
            if let Err(e) = res {
                warn!("Could not remove file {file:?} from cache dir: {e}");
                last_error = Some(e);
            } else {
                count += 1;
            }
        }

        if count > 0 {
            info!("Removed {count} cache files.");
        }

        if let Some(err) = last_error {
            Err(err.into())
        } else {
            Ok(())
        }
    }

    fn prune(&self) -> Result<(), Error> {
        Self::prune_internal(|| self.limiter.lock().expect(CACHE_LIMITER_POISON_MSG).pop())
    }

    fn new(path: &Path, limit: u64) -> Result<Self, Error> {
        let mut limiter = SizeLimiter::new(limit);

        Self::init_dir(&mut limiter, path);
        Self::prune_internal(|| limiter.pop())?;

        Ok(Self {
            limiter: Mutex::new(limiter),
        })
    }
}

/// A cache for volume, credentials and audio files.
#[derive(Clone)]
pub struct Cache {
    credentials_location: Option<PathBuf>,
    memory_credentials: Option<Arc<Mutex<Option<Credentials>>>>,
    volume_location: Option<PathBuf>,
    audio_location: Option<PathBuf>,
    size_limiter: Option<Arc<FsSizeLimiter>>,
    /// PATCHED (Musique): files the user downloaded for offline listening.
    /// Kept apart from `audio_location` (which may sit in a cache dir the OS
    /// clears) and never counted by `size_limiter`, so nothing evicts them.
    /// Set once the signed-in account is known (see `set_download_location`)
    /// and shared by every clone, so the session's cache picks it up too.
    download_location: Arc<std::sync::RwLock<Option<PathBuf>>>,
    offline_playback: bool,
}

impl Cache {
    pub fn new<P: AsRef<Path>>(
        credentials_path: Option<P>,
        volume_path: Option<P>,
        audio_path: Option<P>,
        size_limit: Option<u64>,
    ) -> Result<Self, Error> {
        let mut size_limiter = None;

        if let Some(location) = &credentials_path {
            fs::create_dir_all(location)?;
        }

        let credentials_location = credentials_path
            .as_ref()
            .map(|p| p.as_ref().join("credentials.json"));

        if let Some(location) = &volume_path {
            fs::create_dir_all(location)?;
        }

        let volume_location = volume_path.as_ref().map(|p| p.as_ref().join("volume"));

        if let Some(location) = &audio_path {
            fs::create_dir_all(location)?;

            if let Some(limit) = size_limit {
                let limiter = FsSizeLimiter::new(location.as_ref(), limit)?;
                size_limiter = Some(Arc::new(limiter));
            }
        }

        let audio_location = audio_path.map(|p| p.as_ref().to_owned());

        let cache = Cache {
            credentials_location,
            memory_credentials: None,
            volume_location,
            audio_location,
            size_limiter,
            download_location: Arc::new(std::sync::RwLock::new(None)),
            offline_playback: false,
        };

        Ok(cache)
    }

    /// Keep credentials only in memory, shared by clones of this cache.
    ///
    /// This disables credential file reads and writes, even when `new` was
    /// given a credential directory. Volume and audio caching are unchanged.
    /// Applications can read the reusable credential after connecting and
    /// persist it in their own protected store. Existing files are not removed;
    /// migrating or deleting them remains the application's responsibility.
    pub fn with_memory_credentials(mut self) -> Self {
        self.credentials_location = None;
        self.memory_credentials = Some(Arc::new(Mutex::new(None)));
        self
    }

    pub fn credentials(&self) -> Option<Credentials> {
        if let Some(credentials) = &self.memory_credentials {
            return credentials
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .clone();
        }
        let location = self.credentials_location.as_ref()?;

        // This closure is just convencience to enable the question mark operator
        let read = || -> Result<Credentials, Error> {
            let file = File::open(location)?;
            #[cfg(unix)]
            if file.metadata()?.mode() & 0o004 != 0 {
                warn!(
                    "credential file {location:?} is currently world readable, consider using  chmod 600 {location:?} to fix this"
                )
            }
            Ok(serde_json::from_reader(file)?)
        };

        match read() {
            Ok(c) => Some(c),
            Err(e) => {
                // If the file did not exist, the file was probably not written
                // before. Otherwise, log the error.
                if e.kind != ErrorKind::NotFound {
                    warn!("Error reading credentials from cache: {e}");
                }
                None
            }
        }
    }

    pub fn save_credentials(&self, cred: &Credentials) {
        if let Some(credentials) = &self.memory_credentials {
            *credentials.lock().unwrap_or_else(PoisonError::into_inner) = Some(cred.clone());
            return;
        }
        if let Some(location) = &self.credentials_location {
            let mut file = File::options();
            #[cfg(unix)]
            let file = file.mode(0o600);
            let result = file
                .create(true)
                .write(true)
                .truncate(true)
                .open(location)
                .and_then(|file| Ok(serde_json::to_writer(file, cred)?));

            if let Err(e) = result {
                warn!("Cannot save credentials to cache: {e}")
            }
        }
    }

    pub fn volume(&self) -> Option<u16> {
        let location = self.volume_location.as_ref()?;

        let read = || -> Result<u16, Error> {
            let mut file = File::open(location)?;
            let mut contents = String::new();
            file.read_to_string(&mut contents)?;
            Ok(contents.parse()?)
        };

        match read() {
            Ok(v) => Some(v),
            Err(e) => {
                if e.kind != ErrorKind::NotFound {
                    warn!("Error reading volume from cache: {e}");
                }
                None
            }
        }
    }

    pub fn save_volume(&self, volume: u16) {
        if let Some(ref location) = self.volume_location {
            let result = File::create(location).and_then(|mut file| write!(file, "{volume}"));
            if let Err(e) = result {
                warn!("Cannot save volume to cache: {e}");
            }
        }
    }

    pub fn file_path(&self, file: FileId) -> Option<PathBuf> {
        self.audio_location.as_ref().map(|location| {
            let name = file.to_base16();
            let mut path = location.join(&name[0..2]);
            path.push(&name[2..]);
            path
        })
    }

    pub fn file(&self, file: FileId) -> Option<File> {
        // PATCHED (Musique): a downloaded copy wins over the stream cache.
        if let Some(path) = self.download_path(file) {
            if let Ok(found) = File::open(&path) {
                return Some(found);
            }
        }
        let path = self.file_path(file)?;
        match File::open(&path) {
            Ok(file) => {
                if let Some(limiter) = self.size_limiter.as_deref() {
                    if !limiter.touch(&path) {
                        error!("limiter could not touch {path:?}");
                    }
                }
                Some(file)
            }
            Err(e) => {
                if e.kind() != io::ErrorKind::NotFound {
                    warn!("Error reading file from cache: {e}")
                }
                None
            }
        }
    }

    pub fn save_file<F: Read>(&self, file: FileId, contents: &mut F) -> Result<PathBuf, Error> {
        let path = self.file_path(file).ok_or(CacheError::Path)?;
        fs::create_dir_all(path.parent().ok_or(CacheError::Path)?)?;
        let write_id = STREAM_WRITE_ID.fetch_add(1, Ordering::Relaxed);
        let partial = path.with_extension(format!("part-{}-{write_id}", std::process::id()));
        let result = (|| {
            let size = io::copy(contents, &mut File::create(&partial)?)?;
            fs::rename(&partial, &path)?;
            Ok::<u64, io::Error>(size)
        })();
        if result.is_err() {
            let _ = fs::remove_file(partial);
        }
        let size = result?;
        if let Some(limiter) = self.size_limiter.as_deref() {
            limiter.add(&path, size);
            limiter.prune()?;
        }
        Ok(path)
    }

    pub fn remove_file(&self, file: FileId) -> Result<(), Error> {
        // PATCHED (Musique): `file` may have served a downloaded copy; when the
        // player finds it unreadable, it has to go too or it is served again.
        if let Some(path) = self.download_path(file) {
            if path.exists() {
                fs::remove_file(&path)?;
                return Ok(());
            }
        }
        let path = self.file_path(file).ok_or(CacheError::Path)?;

        fs::remove_file(&path)?;
        if let Some(limiter) = self.size_limiter.as_deref() {
            limiter.remove(&path);
        }

        Ok(())
    }

    // ---------------------------------------------------------------------
    // PATCHED (Musique): offline downloads.
    //
    // Layout under the download location (one per account):
    //   audio/<ab>/<rest of file id>   encrypted audio file, as the CDN serves it
    //   keys/<file id>                 its 16 byte AES audio key
    //   meta/<uri with _ for :>        raw metadata protobuf (track / episode)
    // ---------------------------------------------------------------------

    /// Stores downloads under `path` (outside the size limit), or stops
    /// serving them with `None` (signed out / another account).
    pub fn set_download_location(&self, path: Option<PathBuf>) -> Result<(), Error> {
        if let Some(path) = &path {
            for dir in ["audio", "keys", "meta"] {
                fs::create_dir_all(path.join(dir))?;
            }
        }
        *self
            .download_location
            .write()
            .unwrap_or_else(PoisonError::into_inner) = path;
        Ok(())
    }

    pub fn download_location(&self) -> Option<PathBuf> {
        self.download_location
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    /// Where the downloaded copy of `file` lives (whether or not it exists).
    pub fn download_path(&self, file: FileId) -> Option<PathBuf> {
        self.download_location().map(|location| {
            let name = file.to_base16();
            let mut path = location.join("audio");
            path.push(&name[0..2]);
            path.push(&name[2..]);
            path
        })
    }

    pub fn is_downloaded(&self, file: FileId) -> bool {
        self.download_path(file).is_some_and(|path| path.is_file())
    }

    /// Where a download in progress is written before [`Self::commit_download`].
    pub fn download_part_path(&self, file: FileId) -> Option<PathBuf> {
        let path = self.download_path(file)?;
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        Some(path.with_extension("part"))
    }

    /// Publishes a finished download: the part file becomes the served file.
    pub fn commit_download(&self, file: FileId) -> Result<PathBuf, Error> {
        let path = self.download_path(file).ok_or(CacheError::Path)?;
        fs::rename(path.with_extension("part"), &path)?;
        Ok(path)
    }

    /// Removes the downloaded file and its key. Missing files are fine.
    pub fn remove_download(&self, file: FileId) -> Result<(), Error> {
        let part = self.download_path(file).map(|path| path.with_extension("part"));
        for path in [self.download_path(file), part, self.key_path(file)]
            .into_iter()
            .flatten()
        {
            match fs::remove_file(&path) {
                Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e.into()),
                _ => {}
            }
        }
        Ok(())
    }

    fn key_path(&self, file: FileId) -> Option<PathBuf> {
        self.download_location()
            .map(|location| location.join("keys").join(file.to_base16()))
    }

    /// The saved audio key of a downloaded file.
    pub fn audio_key(&self, file: FileId) -> Option<[u8; 16]> {
        let bytes = self.key_path(file).and_then(|path| fs::read(path).ok())
            .or_else(|| fs::read(self.stream_asset_path("keys", &file.to_base16())?).ok())?;
        bytes.try_into().ok()
    }

    pub fn cache_stream_key(&self, file: FileId, key: &[u8; 16]) {
        self.cache_stream_asset("keys", &file.to_base16(), key);
    }

    pub fn for_offline_playback(mut self) -> Self {
        self.offline_playback = true;
        self
    }

    pub fn offline_playback(&self) -> bool {
        self.offline_playback
    }

    pub fn is_fully_cached(&self, file: FileId) -> bool {
        (self.is_downloaded(file) || self.file_path(file).is_some_and(|path| path.is_file()))
            && self.audio_key(file).is_some()
    }

    pub fn save_audio_key(&self, file: FileId, key: &[u8; 16]) -> Result<(), Error> {
        let path = self.key_path(file).ok_or(CacheError::Path)?;
        fs::write(path, key)?;
        Ok(())
    }

    fn metadata_path(&self, uri: &str) -> Option<PathBuf> {
        self.download_location().map(|location| location.join("meta").join(Self::metadata_name(uri)))
    }

    fn metadata_name(uri: &str) -> String {
        uri
            .chars()
            .map(|c| if c.is_ascii_alphanumeric() { c } else { '_' })
            .collect()
    }

    /// Raw metadata saved for offline use, keyed by the item's URI.
    pub fn metadata(&self, uri: &str) -> Option<Vec<u8>> {
        self.metadata_path(uri).and_then(|path| fs::read(path).ok()).or_else(|| {
            if !self.offline_playback { return None; }
            fs::read(self.stream_asset_path("meta", &Self::metadata_name(uri))?).ok()
        })
    }

    pub fn cache_stream_metadata(&self, uri: &str, bytes: &[u8]) {
        self.cache_stream_asset("meta", &Self::metadata_name(uri), bytes);
    }

    fn stream_asset_path(&self, kind: &str, name: &str) -> Option<PathBuf> {
        let account = self.download_location()?;
        Some(self.audio_location.as_ref()?.join("offline-stream").join(account.file_name()?).join(kind).join(name))
    }

    fn cache_stream_asset(&self, kind: &str, name: &str, bytes: &[u8]) {
        if let Some(path) = self.stream_asset_path(kind, name)
            && let Some(parent) = path.parent()
            && fs::create_dir_all(parent).is_ok()
        {
            let _ = fs::write(path, bytes);
        }
    }

    pub fn save_metadata(&self, uri: &str, bytes: &[u8]) -> Result<(), Error> {
        let path = self.metadata_path(uri).ok_or(CacheError::Path)?;
        fs::write(path, bytes)?;
        Ok(())
    }

    pub fn remove_metadata(&self, uri: &str) {
        if let Some(path) = self.metadata_path(uri) {
            let _ = fs::remove_file(path);
        }
    }
}

#[cfg(test)]
mod test {
    use super::*;
    use std::time::Duration;

    fn ordered_time(v: u64) -> SystemTime {
        SystemTime::UNIX_EPOCH + Duration::from_secs(v)
    }

    #[test]
    fn memory_credentials_share_updates_without_reading_or_writing_files() {
        let root = std::env::temp_dir().join(format!(
            "librespot-memory-credentials-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(SystemTime::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let disk = Cache::new(Some(&root), Some(&root), None, None).unwrap();
        let original = Credentials::with_password("dummy-old-user", "dummy-old-grant");
        disk.save_credentials(&original);
        let original_file = fs::read(root.join("credentials.json")).unwrap();
        let memory = disk.clone().with_memory_credentials();
        assert!(memory.credentials().is_none());
        let clone = memory.clone();
        let updated = Credentials::with_password("dummy-new-user", "dummy-new-grant");
        clone.save_credentials(&updated);
        assert_eq!(memory.credentials(), Some(updated));
        assert_eq!(
            fs::read(root.join("credentials.json")).unwrap(),
            original_file
        );
        assert_eq!(disk.credentials(), Some(original));
        memory.save_volume(1234);
        assert_eq!(disk.volume(), Some(1234));
        fs::remove_file(root.join("credentials.json")).unwrap();
        memory.save_credentials(&Credentials::with_access_token("dummy-token"));
        assert!(!root.join("credentials.json").exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn test_size_limiter() {
        let mut limiter = SizeLimiter::new(1000);

        limiter.add(Path::new("a"), 500, ordered_time(2));
        limiter.add(Path::new("b"), 500, ordered_time(1));

        // b (500) -> a (500)  => sum: 1000 <= 1000
        assert!(!limiter.exceeds_limit());
        assert_eq!(limiter.pop(), None);

        limiter.add(Path::new("c"), 1000, ordered_time(3));

        // b (500) -> a (500) -> c (1000)  => sum: 2000 > 1000
        assert!(limiter.exceeds_limit());
        assert_eq!(limiter.pop().as_deref(), Some(Path::new("b")));
        // a (500) -> c (1000)  => sum: 1500 > 1000
        assert_eq!(limiter.pop().as_deref(), Some(Path::new("a")));
        // c (1000)   => sum: 1000 <= 1000
        assert_eq!(limiter.pop().as_deref(), None);

        limiter.add(Path::new("d"), 5, ordered_time(2));
        // d (5) -> c (1000) => sum: 1005 > 1000
        assert_eq!(limiter.pop().as_deref(), Some(Path::new("d")));
        // c (1000)   => sum: 1000 <= 1000
        assert_eq!(limiter.pop().as_deref(), None);

        // Test updating

        limiter.add(Path::new("e"), 500, ordered_time(3));
        //  c (1000) -> e (500)  => sum: 1500 > 1000
        assert!(limiter.update(Path::new("c"), ordered_time(4)));
        // e (500) -> c (1000)  => sum: 1500 > 1000
        assert_eq!(limiter.pop().as_deref(), Some(Path::new("e")));
        // c (1000)  => sum: 1000 <= 1000

        // Test removing
        limiter.add(Path::new("f"), 500, ordered_time(2));
        assert!(limiter.remove(Path::new("c")));
        assert!(!limiter.exceeds_limit());
    }
}
