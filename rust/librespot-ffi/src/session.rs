use std::{
    pin::Pin,
    sync::{
        Mutex, RwLock,
        atomic::{AtomicU32, Ordering},
    },
    time::Duration,
};

use crate::{CACHE_DIR, FILES_DIR, TOKIO_RUNTIME};
use librespot_core::{Session, SessionConfig, cache::Cache, config::KEYMASTER_CLIENT_ID};
use once_cell::sync::OnceCell;

pub static SESSION: OnceCell<RwLock<Option<Session>>> = OnceCell::new();

/// How many attempts the last [`rebuild_all`] consumed, for the debug screen.
static LAST_ATTEMPTS_USED: AtomicU32 = AtomicU32::new(0);

/// Canonical username of the authenticated account.
static USERNAME: OnceCell<Mutex<Option<String>>> = OnceCell::new();

/// How often a rebuild is attempted before giving up.
const MAX_REBUILD_ATTEMPTS: u32 = 5;

/// What was playing when a rebuild gave up (no network, Spotify down). The app keeps retrying,
/// and the rebuild that finally works picks the song back up, instead of every later attempt
/// seeing a stopped player and leaving the music off for good.
static INTERRUPTED: std::sync::Mutex<Option<(bool, bool, std::time::Instant)>> = std::sync::Mutex::new(None);
/// Past this, coming back online does not start music on its own.
const RESUME_WINDOW: Duration = Duration::from_secs(15 * 60);

pub fn init_session_container() {
    SESSION.get_or_init(|| RwLock::new(None));
    USERNAME.get_or_init(|| Mutex::new(None));
}

// Initializes the session work further usage
pub async fn initialize_session() -> Result<(), librespot_core::Error> {
    let container = SESSION.get().ok_or_else(|| {
        error!("session container not initialized, call libInit first");
        librespot_core::Error::internal("session container not initialized")
    })?;

    {
        let guard = container.read().unwrap();
        if guard.is_some() {
            warn!("session container already has a session");
        }
    }

    let rt = match TOKIO_RUNTIME.get() {
        Some(r) => r,
        None => {
            warn!("tokio runtime not available for session init");
            return Err(librespot_core::Error::internal(
                "tokio runtime not available",
            ));
        }
    };

    // Geting session cache dir
    let os_cache_dir = match CACHE_DIR.get() {
        Some(dir) => dir.to_path_buf(),
        None => {
            error!("cache dir not set, call libInit first");
            return Err(librespot_core::Error::internal("cache dir not set"));
        }
    };
    let os_files_dir = match FILES_DIR.get() {
        Some(dir) => dir.to_path_buf(),
        None => {
            error!("files dir not set, call libInit first");
            return Err(librespot_core::Error::internal("files dir not set"));
        }
    };
    let cache = match Cache::new(Some(&os_files_dir), None, Some(&os_cache_dir), None) {
        Ok(c) => c,
        Err(e) => {
            error!("cache init failed: {e}");
            return Err(librespot_core::Error::internal(format!(
                "cache init failed: {e}"
            )));
        }
    };
    trace!("cache initialized");
    // Offline downloads (downloads.rs): the cache also serves the signed-in account's downloads
    // from filesDir/downloads/<account>, pinned outside the stream cache above.
    crate::downloads::register_cache(&cache, &os_files_dir);

    let handle = rt.handle().clone();
    let mut session_config = SessionConfig {
        client_id: KEYMASTER_CLIENT_ID.to_owned(),
        ..Default::default()
    };
    // One Connect identity for the life of the install, like the official
    // apps. A fresh id per session made every rebuild and every launch a new
    // device: transfers to the old id came back 410 Gone and other clients
    // (Musique desktop included) kept pointing at a device that had vanished.
    session_config.device_id = stable_device_id(&os_files_dir, &session_config.device_id);
    // Keep playing similar songs when an album or playlist runs out, like the Spotify app's
    // Autoplay. librespot otherwise reads it from an account attribute that is often missing,
    // and playback just stopped at the end of every context. The app's setting writes the
    // opt-out file.
    session_config.autoplay = Some(!os_files_dir.join("autoplay_off").exists());
    let session = Session::with_handle(session_config, Some(cache), handle);

    crate::collection::start(&session).await;
    let mut guard = container.write().unwrap();
    *guard = Some(session.clone());

    start_shutdown_listener(&session);
    debug!("session initialized");
    Ok(())
}

/// The persisted Connect device id, written on first use from `fallback`.
fn stable_device_id(files_dir: &std::path::Path, fallback: &str) -> String {
    let path = files_dir.join("connect_device_id");
    if let Ok(saved) = std::fs::read_to_string(&path) {
        let saved = saved.trim();
        if !saved.is_empty() && saved.len() <= 64 {
            return saved.to_owned();
        }
    }
    if let Err(e) = std::fs::write(&path, fallback) {
        warn!("cannot persist the connect device id: {e}");
    }
    fallback.to_owned()
}

// Connects the already initialized session
pub async fn connect() -> Result<Session, librespot_core::Error> {
    let session = match with_session(|s| s.clone()) {
        Ok(s) => s,
        Err(e) => {
            error!("failed to clone session for connect: {e}");
            return Err(librespot_core::Error::internal(
                "failed to clone session for connect",
            ));
        }
    };

    let credentials = session
        .cache()
        .and_then(|cache| cache.credentials())
        .ok_or_else(|| {
            warn!("no cached credentials for connect");
            librespot_core::Error::unauthenticated("No cached credentials available".to_string())
        })?;

    session.connect(credentials, false).await.map_err(|e| {
        error!("session connect failed: {e}");
        e
    })?;

    debug!("session connected");
    Ok(session.clone())
}

// Listens for session shutdowns
fn start_shutdown_listener(session: &Session) {
    let rt = match TOKIO_RUNTIME.get() {
        Some(r) => r,
        None => {
            warn!("tokio runtime not available for shutdown listener");
            return;
        }
    };

    let instance_id = session.instance_id().to_owned();
    let mut shutdown_rx = session.subscribe_shutdown();

    rt.handle().spawn(async move {
        // `changed` fails once the sender is gone, which also means this session
        // is finished. Either way it has to be rebuilt.
        if shutdown_rx.changed().await.is_err() {
            debug!("session shutdown channel closed");
        }

        // Listeners of sessions that a previous rebuild already replaced must not
        // tear down the current session.
        if !is_current_session_instance(&instance_id) {
            debug!("ignoring shutdown of a stale session");
            return;
        }

        notify_callback("onShutdown");

        // Reconnect ONLY the catalog Session in the background without
        // interrupting or restarting the native Spotify playback engine.
        if let Err(e) = rebuild_all("session lost").await {
            error!("catalog session rebuild after session loss gave up: {e}");
        }
    });
}

/// Rebuilds the background catalog `librespot-core::Session` (Home, Search,
/// Library, Collection, Jam, Downloads) without interrupting native playback.
static REBUILD_LOCK: std::sync::OnceLock<tokio::sync::Mutex<()>> = std::sync::OnceLock::new();

pub async fn rebuild_all(reason: &str) -> Result<(), String> {
    let _guard = REBUILD_LOCK
        .get_or_init(|| tokio::sync::Mutex::new(()))
        .lock()
        .await;
    info!("rebuilding catalog session ({reason}) — native playback continues uninterrupted");

    notify_callback("onRestarting");
    cleanup().await;

    let mut delay = Duration::from_millis(500);
    let mut last_error = "rebuild never ran".to_string();
    LAST_ATTEMPTS_USED.store(0, Ordering::Relaxed);

    for attempt in 1..=MAX_REBUILD_ATTEMPTS {
        LAST_ATTEMPTS_USED.store(attempt, Ordering::Relaxed);
        if let Err(e) = initialize_session().await {
            warn!("catalog session init attempt {attempt} failed: {e}");
            last_error = e.to_string();
        } else {
            // Connect and authenticate the catalog session synchronously here so
            // CollectionSync, UserProfileCache, Home, Search, and Connect receive
            // an already-authenticated session as soon as `onRestarted` fires.
            if crate::native::token::has_credentials() {
                if let Err(e) = crate::spirc::connect_catalog_session_with_retries(false).await {
                    warn!("catalog session connect during rebuild ({reason}) failed: {e}");
                    // Keep native playback Ready so offline/local playback stays usable.
                }
            }
            crate::spirc::set_state(crate::spirc::SpircState::Ready);
            notify_callback("onRestarted");
            info!("catalog session rebuild finished after {attempt} attempt(s)");
            return Ok(());
        }

        if attempt < MAX_REBUILD_ATTEMPTS {
            tokio::time::sleep(delay).await;
            delay = std::cmp::min(delay * 2, Duration::from_secs(8));
        }
    }

    error!("catalog session rebuild failed after {MAX_REBUILD_ATTEMPTS} attempts: {last_error}");
    notify_callback_with_arg("onFailed", &last_error);
    Err(last_error)
}

/// Attempts consumed by the last [`rebuild_all`]. `0` before the first one.
pub fn last_rebuild_attempts() -> u32 {
    LAST_ATTEMPTS_USED.load(Ordering::Relaxed)
}

/// Whether a session is currently published, without cloning it.
pub fn session_present() -> bool {
    SESSION
        .get()
        .and_then(|container| container.read().ok())
        .map(|guard| guard.is_some())
        .unwrap_or(false)
}

/// Whether the published catalog session exists, is valid, and is authenticated.
pub fn is_authenticated() -> bool {
    SESSION
        .get()
        .and_then(|container| container.read().ok())
        .and_then(|guard| {
            guard.as_ref().map(|session| {
                let u = session.username();
                !session.is_invalid() && !u.is_empty() && u != "UNKNOWN"
            })
        })
        .unwrap_or(false)
}

/// Publishes `onRestarted` to Kotlin so `CollectionSyncCoordinator` and
/// `UserProfileCache` activate immediately once the catalog session authenticates.
pub fn notify_restarted() {
    notify_callback("onRestarted");
}

/// Clears cached canonical username (called on login/logout).
pub fn clear_cached_username() {
    if let Some(cache) = USERNAME.get() {
        if let Ok(mut guard) = cache.lock() {
            *guard = None;
        }
    }
}

/// Tears down the catalog session and cached username when the user signs out.
pub fn clear_on_logout() {
    clear_cached_username();
    crate::collection::stop();
    crate::jam_runtime::stop();
    if let Some(lock) = SESSION.get() {
        if let Ok(mut guard) = lock.write() {
            if let Some(old) = guard.take() {
                old.shutdown();
            }
        }
    }
}

/// Whether this immutable instance is still published, independent of playback/Jam IDs.
fn is_current_session_instance(instance_id: &str) -> bool {
    SESSION
        .get()
        .and_then(|container| container.read().ok())
        .and_then(|guard| {
            guard
                .as_ref()
                .map(|session| session.instance_id() == instance_id)
        })
        .unwrap_or(false)
}

fn notify_callback(method: &str) {
    notify_callback_with_arg(method, "");
}

fn notify_callback_with_arg(method: &str, arg: &str) {
    let callback = match crate::jni_impl::session::session_cb() {
        Some(c) => c,
        None => {
            error!("session callback not set");
            return;
        }
    };

    let (idx, args) = match method {
        "onInitialized" => (crate::jni_impl::session::METHOD_INITIALIZED, vec![]),
        "onShutdown" => (crate::jni_impl::session::METHOD_SHUTDOWN, vec![]),
        "onRestarting" => (crate::jni_impl::session::METHOD_RESTARTING, vec![]),
        "onRestarted" => (crate::jni_impl::session::METHOD_RESTARTED, vec![]),
        "onFailed" => (
            crate::jni_impl::session::METHOD_FAILED,
            vec![crate::jni_utils::jni_bridge::BridgeArg::Str(
                arg.to_string(),
            )],
        ),
        _ => return,
    };

    crate::jni_utils::jni_bridge::dispatch(callback, idx, args);
}

async fn cleanup() {
    crate::collection::stop();
    if let Some(lock) = SESSION.get() {
        let mut guard = lock.write().unwrap();
        if let Some(old) = guard.take() {
            old.shutdown();
        }
    }

    crate::spirc::teardown_runtime("session cleanup");
}

/// Resolves the canonical username of the authenticated account.
pub fn get_username() -> Result<String, librespot_core::Error> {
    if let Some(container) = SESSION.get() {
        if let Ok(guard) = container.read() {
            if let Some(session) = guard.as_ref() {
                let username = session.username();
                if !username.is_empty() && username != "UNKNOWN" {
                    if let Some(cache) = USERNAME.get() {
                        if let Ok(mut cached) = cache.lock() {
                            *cached = Some(username.clone());
                        }
                    }
                    return Ok(username);
                }
            }
        }
    }

    cached_username().ok_or_else(|| {
        warn!("no username available, session is not authenticated");
        librespot_core::Error::internal("username unavailable")
    })
}

fn cached_username() -> Option<String> {
    USERNAME.get()?.lock().ok()?.clone()
}

// Helper function to retrieve &Session
pub fn with_session<F, R>(f: F) -> Result<R, librespot_core::Error>
where
    F: FnOnce(&Session) -> R,
{
    let container = SESSION
        .get()
        .ok_or_else(|| librespot_core::Error::internal("Session container not initialized"))?;

    let guard = container.read().unwrap();

    let session = guard
        .as_ref()
        .ok_or_else(|| librespot_core::Error::internal("Session not created"))?;

    Ok(f(session))
}

pub async fn with_session_async<F, R>(f: F) -> Result<R, librespot_core::Error>
where
    for<'s> F: FnOnce(&'s librespot_core::Session) -> Pin<Box<dyn Future<Output = R> + 's>>,
{
    let container = SESSION
        .get()
        .ok_or_else(|| librespot_core::Error::internal("Session container not initialized"))?;

    let guard = container.read().unwrap();

    let session = guard
        .as_ref()
        .ok_or_else(|| librespot_core::Error::internal("Session not created"))?;

    Ok(f(session).await)
}
