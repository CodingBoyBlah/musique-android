package app.musique.data.repository

import android.util.Log
import app.musique.core.collection.CollectionSetItemDto
import app.musique.core.collection.CollectionSetsClient
import app.musique.core.collection.ContextBanDto
import app.musique.core.collection.canonicalPlaylistContextUri
import app.musique.core.connect.ConnectPlayback
import app.musique.core.connect.ConnectPlaybackMonitor
import app.musique.core.spirc.SpircWrapper
import app.musique.playback.PlaybackStateHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "HiddenTracksRepo"
private const val MAX_CONSECUTIVE_SKIPS = 32
internal const val USER_LOAD_SETTLE_MS = 2_000L

internal data class TrackedPlaybackSnapshot(
    val contextUri: String,
    val uri: String,
    val settledPlayByUserAt: Long,
)

internal class HiddenAutoSkipTracker(
    private val maxConsecutiveSkips: Int = MAX_CONSECUTIVE_SKIPS,
    private val settleWindowMs: Long = USER_LOAD_SETTLE_MS,
) {
    private val lock = Any()
    private var previousTrack: TrackedPlaybackSnapshot? = null
    private var lastSeenPlayByUserAt: Long = 0L
    private var activeUserLoadAt: Long? = null
    private var consecutiveSkips: Int = 0
    private var lastSkippedSignature: String? = null
    private var manuallySkippedContextAndUri: Pair<String, String>? = null
    private var manuallySkippedTrackKey: String? = null

    fun recordManualSkip(
        canonContextUri: String,
        snap: ConnectPlayback,
        playByUserAt: Long,
    ) {
        synchronized(lock) {
            lastSkippedSignature = skipSignature(canonContextUri, snap)
            manuallySkippedContextAndUri = canonContextUri to snap.uri
            manuallySkippedTrackKey = snap.target.trackKey
            lastSeenPlayByUserAt = playByUserAt
            activeUserLoadAt = null
            previousTrack = TrackedPlaybackSnapshot(
                contextUri = canonContextUri,
                uri = snap.uri,
                settledPlayByUserAt = playByUserAt,
            )
            consecutiveSkips = 0
        }
    }

    fun evaluate(
        snap: ConnectPlayback?,
        playByUserAt: Long,
        nowMonotonicMs: Long,
        isHidden: (canonContextUri: String, trackUri: String) -> Boolean,
        hasNextContextTrack: Boolean,
    ): Boolean {
        synchronized(lock) {
            if (playByUserAt != lastSeenPlayByUserAt) {
                if (playByUserAt > 0L) {
                    activeUserLoadAt = playByUserAt
                }
                lastSeenPlayByUserAt = playByUserAt
            }

            val rawCtx = snap?.contextUri
            if (snap == null || !snap.isLocal || rawCtx.isNullOrBlank() || snap.uri.isBlank()) {
                previousTrack = null
                consecutiveSkips = 0
                lastSkippedSignature = null
                manuallySkippedContextAndUri = null
                manuallySkippedTrackKey = null
                return false
            }

            if (!snap.playing) {
                if (!snap.buffering) {
                    consecutiveSkips = 0
                }
                return false
            }

            val canonCtx = canonicalPlaylistContextUri(rawCtx)
            if (manuallySkippedContextAndUri != (canonCtx to snap.uri)) {
                manuallySkippedContextAndUri = null
                manuallySkippedTrackKey = null
            }

            val prev = previousTrack
            if (prev != null && prev.contextUri == canonCtx && prev.uri == snap.uri) {
                val pendingLoad = activeUserLoadAt
                val settledPlayAt = if (pendingLoad != null && (nowMonotonicMs - pendingLoad) < settleWindowMs) {
                    prev.settledPlayByUserAt
                } else {
                    activeUserLoadAt = null
                    playByUserAt
                }
                previousTrack = prev.copy(settledPlayByUserAt = settledPlayAt)
                if (!isHidden(canonCtx, snap.uri)) {
                    consecutiveSkips = 0
                    lastSkippedSignature = null
                }
                return false
            }

            val userInitiatedLoad = activeUserLoadAt != null ||
                (prev != null && playByUserAt != prev.settledPlayByUserAt)
            activeUserLoadAt = null

            if (prev == null || prev.contextUri != canonCtx) {
                consecutiveSkips = 0
                lastSkippedSignature = null
            }

            val advancedInSamePlaylist = prev != null &&
                prev.contextUri == canonCtx &&
                canonCtx.startsWith("spotify:playlist:") &&
                prev.uri != snap.uri

            previousTrack = TrackedPlaybackSnapshot(
                contextUri = canonCtx,
                uri = snap.uri,
                settledPlayByUserAt = playByUserAt,
            )

            val signature = skipSignature(canonCtx, snap)
            val alreadySkipped = signature == lastSkippedSignature ||
                manuallySkippedContextAndUri == (canonCtx to snap.uri) ||
                (manuallySkippedTrackKey?.isNotEmpty() == true && manuallySkippedTrackKey == snap.target.trackKey)

            val isContextTrack = snap.trackProvider.isEmpty() || snap.trackProvider == "context"
            val hidden = isHidden(canonCtx, snap.uri)
            if (!hidden) {
                consecutiveSkips = 0
                lastSkippedSignature = null
                return false
            }

            if (
                !advancedInSamePlaylist ||
                userInitiatedLoad ||
                snap.repeatTrack ||
                !isContextTrack ||
                !hasNextContextTrack ||
                alreadySkipped ||
                consecutiveSkips >= maxConsecutiveSkips
            ) {
                return false
            }

            lastSkippedSignature = signature
            consecutiveSkips++
            return true
        }
    }

    private fun skipSignature(canonContextUri: String, snap: ConnectPlayback): String =
        "${snap.target.trackKey}|$canonContextUri|${snap.uri}"
}

internal class HiddenTracksStateStore(
    private val fetchContextBans: suspend () -> List<ContextBanDto>,
    private val fetchIgnoredInRecs: suspend () -> List<CollectionSetItemDto>,
    private val writeContextBan: suspend (trackUri: String, contextUri: String, banned: Boolean) -> Unit,
    private val writeIgnoredInRecs: suspend (playlistUri: String, ignored: Boolean) -> Unit,
) {
    private val refreshMutex = Mutex()
    private val stateMutex = Mutex()
    private val pendingWrites = AtomicInteger(0)
    private val writeEpoch = AtomicLong(0L)

    @Volatile
    private var loaded = false

    private val _hiddenByContext = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val hiddenByContext: StateFlow<Map<String, Set<String>>> = _hiddenByContext.asStateFlow()

    private val _ignoredInRecs = MutableStateFlow<Set<String>>(emptySet())
    val ignoredInRecs: StateFlow<Set<String>> = _ignoredInRecs.asStateFlow()

    val isLoaded: Boolean get() = loaded

    fun isHidden(contextUri: String?, trackUri: String): Boolean {
        val canon = contextUri?.takeIf { it.isNotBlank() }?.let(::canonicalPlaylistContextUri) ?: return false
        return _hiddenByContext.value[canon]?.contains(trackUri) == true
    }

    suspend fun refresh(force: Boolean = false) {
        if (loaded && !force) return
        refreshMutex.withLock {
            if (loaded && !force) return
            val epochBefore = stateMutex.withLock {
                if (pendingWrites.get() > 0) return
                writeEpoch.get()
            }
            val bansResult = runSuspendCatching { fetchContextBans() }
            val ignoredResult = runSuspendCatching { fetchIgnoredInRecs() }

            stateMutex.withLock {
                if (pendingWrites.get() > 0 || writeEpoch.get() != epochBefore) {
                    return
                }

                bansResult.onSuccess { items ->
                    val grouped = LinkedHashMap<String, MutableSet<String>>()
                    for (item in items) {
                        val ctx = canonicalPlaylistContextUri(item.contextUri)
                        if (ctx.isNotEmpty() && item.uri.isNotEmpty()) {
                            grouped.getOrPut(ctx) { LinkedHashSet() }.add(item.uri)
                        }
                    }
                    _hiddenByContext.value = grouped
                }

                ignoredResult.onSuccess { items ->
                    _ignoredInRecs.value = items
                        .map { canonicalPlaylistContextUri(it.uri) }
                        .filter { it.isNotEmpty() }
                        .toSet()
                }

                if (bansResult.isSuccess || ignoredResult.isSuccess) {
                    loaded = true
                }
            }
        }
    }

    suspend fun setTrackHidden(
        canonContextUri: String,
        trackUri: String,
        hidden: Boolean,
    ): Result<Unit> {
        pendingWrites.incrementAndGet()
        return try {
            stateMutex.withLock {
                writeEpoch.incrementAndGet()
                applyHiddenTrackChange(canonContextUri, trackUri, hidden)
            }
            val banResult = runSuspendCatching { writeContextBan(trackUri, canonContextUri, hidden) }
            if (banResult.isFailure) {
                withContext(NonCancellable) {
                    stateMutex.withLock {
                        writeEpoch.incrementAndGet()
                        applyHiddenTrackChange(canonContextUri, trackUri, !hidden)
                    }
                }
            }
            banResult
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    writeEpoch.incrementAndGet()
                    applyHiddenTrackChange(canonContextUri, trackUri, !hidden)
                }
            }
            throw cancelled
        } finally {
            pendingWrites.decrementAndGet()
        }
    }

    suspend fun setPlaylistExcludedFromTaste(
        canonPlaylistUri: String,
        excluded: Boolean,
    ): Result<Unit> {
        pendingWrites.incrementAndGet()
        return try {
            stateMutex.withLock {
                writeEpoch.incrementAndGet()
                applyExcludedFromTasteChange(canonPlaylistUri, excluded)
            }
            val result = runSuspendCatching { writeIgnoredInRecs(canonPlaylistUri, excluded) }
            if (result.isFailure) {
                withContext(NonCancellable) {
                    stateMutex.withLock {
                        writeEpoch.incrementAndGet()
                        applyExcludedFromTasteChange(canonPlaylistUri, !excluded)
                    }
                }
            }
            result
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    writeEpoch.incrementAndGet()
                    applyExcludedFromTasteChange(canonPlaylistUri, !excluded)
                }
            }
            throw cancelled
        } finally {
            pendingWrites.decrementAndGet()
        }
    }

    private fun applyHiddenTrackChange(canon: String, trackUri: String, hidden: Boolean) {
        _hiddenByContext.update { current ->
            val updatedSet = current[canon].orEmpty().toMutableSet()
            if (hidden) updatedSet.add(trackUri) else updatedSet.remove(trackUri)
            current.toMutableMap().apply {
                if (updatedSet.isEmpty()) remove(canon) else put(canon, updatedSet)
            }
        }
    }

    private fun applyExcludedFromTasteChange(canon: String, excluded: Boolean) {
        _ignoredInRecs.update { current ->
            if (excluded) current + canon else current - canon
        }
    }
}

private inline fun <T> runSuspendCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        Result.failure(err)
    }

/**
 * Syncs Spotify's per-playlist hidden tracks (`playcontextbans`) and taste-profile playlist
 * exclusions (`ignoreinrecs`), and skips hidden tracks automatically during playback.
 */
@Singleton
class HiddenTracksRepository @Inject constructor(
    private val client: CollectionSetsClient,
    private val connectPlaybackMonitor: ConnectPlaybackMonitor,
    private val spirc: SpircWrapper,
    private val playbackStateHolder: PlaybackStateHolder,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = HiddenTracksStateStore(
        fetchContextBans = client::contextBans,
        fetchIgnoredInRecs = client::ignoredInRecs,
        writeContextBan = client::setContextBan,
        writeIgnoredInRecs = client::setIgnoredInRecs,
    )
    private val autoSkipTracker = HiddenAutoSkipTracker()
    private val started = AtomicBoolean(false)

    val hiddenByContext: StateFlow<Map<String, Set<String>>> = store.hiddenByContext
    val ignoredInRecs: StateFlow<Set<String>> = store.ignoredInRecs

    /** Start background sync and playback-skip guard once; safe to call repeatedly. */
    fun ensureInitialized() {
        if (started.compareAndSet(false, true)) {
            observePlaybackForHiddenSkips()
        }
        if (!store.isLoaded) {
            scope.launch { refresh() }
        }
    }

    fun hiddenTracksFor(contextUri: String): Flow<Set<String>> {
        val canon = canonicalPlaylistContextUri(contextUri)
        return hiddenByContext
            .map { it[canon].orEmpty() }
            .distinctUntilChanged()
    }

    fun isHidden(contextUri: String?, trackUri: String): Boolean = store.isHidden(contextUri, trackUri)

    fun isExcludedFromTaste(playlistUri: String): Flow<Boolean> {
        val canon = canonicalPlaylistContextUri(playlistUri)
        return ignoredInRecs
            .map { canon in it }
            .distinctUntilChanged()
    }

    suspend fun refresh(force: Boolean = false) {
        store.refresh(force = force)
    }

    suspend fun setTrackHidden(
        contextUri: String,
        trackUri: String,
        hidden: Boolean,
    ): Result<Unit> {
        val canon = canonicalPlaylistContextUri(contextUri)
        if (canon.isEmpty() || trackUri.isBlank()) {
            return Result.failure(IllegalArgumentException("Invalid track or context URI"))
        }

        val result = store.setTrackHidden(canon, trackUri, hidden)
        if (result.isFailure) return result

        if (hidden) {
            val snap = connectPlaybackMonitor.snapshot.value
            val playingCtx = snap?.contextUri?.let(::canonicalPlaylistContextUri)
            if (snap != null && snap.isLocal && snap.playing && playingCtx == canon && snap.uri == trackUri) {
                autoSkipTracker.recordManualSkip(
                    canonContextUri = canon,
                    snap = snap,
                    playByUserAt = playbackStateHolder.playbackIntent.lastPlayByUserAt,
                )
                spirc.playerNext()
            }
        }
        return Result.success(Unit)
    }

    suspend fun setPlaylistExcludedFromTaste(
        playlistUri: String,
        excluded: Boolean,
    ): Result<Unit> {
        val canon = canonicalPlaylistContextUri(playlistUri)
        if (canon.isEmpty()) {
            return Result.failure(IllegalArgumentException("Invalid playlist URI"))
        }
        return store.setPlaylistExcludedFromTaste(canon, excluded)
    }

    private fun observePlaybackForHiddenSkips() {
        scope.launch {
            connectPlaybackMonitor.snapshot.collect { snap ->
                val hasNextContext = when (snap?.hasNextContextTrack) {
                    true -> true
                    false -> false
                    null -> {
                        val rawCtx = snap?.contextUri
                        val canonCtx = rawCtx?.takeIf { it.isNotBlank() }?.let(::canonicalPlaylistContextUri)
                        if (snap != null && snap.isLocal && snap.playing &&
                            canonCtx != null && canonCtx.startsWith("spotify:playlist:") &&
                            snap.uri.isNotBlank() && isHidden(canonCtx, snap.uri)
                        ) {
                            runSuspendCatching {
                                spirc.nextTracks().any { !it.isQueue && !it.uri.startsWith("spotify:delimiter") }
                            }.getOrDefault(false)
                        } else {
                            false
                        }
                    }
                }

                val shouldSkip = autoSkipTracker.evaluate(
                    snap = snap,
                    playByUserAt = playbackStateHolder.playbackIntent.lastPlayByUserAt,
                    nowMonotonicMs = System.nanoTime() / 1_000_000,
                    isHidden = ::isHidden,
                    hasNextContextTrack = hasNextContext,
                )
                if (shouldSkip && snap != null) {
                    val canonCtx = canonicalPlaylistContextUri(snap.contextUri)
                    Log.i(TAG, "Skipping hidden track ${snap.uri} in $canonCtx")
                    spirc.playerNext()
                }
            }
        }
    }
}
