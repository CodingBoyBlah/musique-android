package app.musique.data.repository

import android.util.Log
import app.musique.core.collection.CollectionSetsClient
import app.musique.core.collection.canonicalPlaylistContextUri
import app.musique.core.connect.ConnectPlaybackMonitor
import app.musique.core.spirc.SpircWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "HiddenTracksRepo"
private const val MAX_CONSECUTIVE_SKIPS = 32

/**
 * Syncs Spotify's per-playlist hidden tracks (`playcontextbans`) and taste-profile playlist
 * exclusions (`ignoreinrecs`), and skips hidden tracks automatically during playback.
 */
@Singleton
class HiddenTracksRepository @Inject constructor(
    private val client: CollectionSetsClient,
    private val connectPlaybackMonitor: ConnectPlaybackMonitor,
    private val spirc: SpircWrapper,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    private val started = AtomicBoolean(false)

    @Volatile
    private var loaded = false

    private val _hiddenByContext = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val hiddenByContext: StateFlow<Map<String, Set<String>>> = _hiddenByContext.asStateFlow()

    private val _ignoredInRecs = MutableStateFlow<Set<String>>(emptySet())
    val ignoredInRecs: StateFlow<Set<String>> = _ignoredInRecs.asStateFlow()

    /** Start background sync and playback-skip guard once; safe to call repeatedly. */
    fun ensureInitialized() {
        if (started.compareAndSet(false, true)) {
            observePlaybackForHiddenSkips()
        }
        if (!loaded) {
            scope.launch { refresh() }
        }
    }

    fun hiddenTracksFor(contextUri: String): Flow<Set<String>> {
        val canon = canonicalPlaylistContextUri(contextUri)
        return hiddenByContext
            .map { it[canon].orEmpty() }
            .distinctUntilChanged()
    }

    fun isHidden(contextUri: String?, trackUri: String): Boolean {
        val canon = contextUri?.takeIf { it.isNotBlank() }?.let(::canonicalPlaylistContextUri) ?: return false
        return _hiddenByContext.value[canon]?.contains(trackUri) == true
    }

    fun isExcludedFromTaste(playlistUri: String): Flow<Boolean> {
        val canon = canonicalPlaylistContextUri(playlistUri)
        return ignoredInRecs
            .map { canon in it }
            .distinctUntilChanged()
    }

    suspend fun refresh(force: Boolean = false) {
        if (loaded && !force) return
        refreshMutex.withLock {
            if (loaded && !force) return
            val bansResult = runCatching { client.contextBans() }
            val ignoredResult = runCatching { client.ignoredInRecs() }

            bansResult.onSuccess { items ->
                val grouped = LinkedHashMap<String, MutableSet<String>>()
                for (item in items) {
                    val ctx = canonicalPlaylistContextUri(item.contextUri)
                    if (ctx.isNotEmpty() && item.uri.isNotEmpty()) {
                        grouped.getOrPut(ctx) { LinkedHashSet() }.add(item.uri)
                    }
                }
                _hiddenByContext.value = grouped
            }.onFailure { err ->
                Log.w(TAG, "Failed to sync playcontextbans", err)
            }

            ignoredResult.onSuccess { items ->
                _ignoredInRecs.value = items
                    .map { canonicalPlaylistContextUri(it.uri) }
                    .filter { it.isNotEmpty() }
                    .toSet()
            }.onFailure { err ->
                Log.w(TAG, "Failed to sync ignoreinrecs", err)
            }

            if (bansResult.isSuccess || ignoredResult.isSuccess) {
                loaded = true
            }
        }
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

        val previous = _hiddenByContext.value[canon].orEmpty()
        _hiddenByContext.update { current ->
            val updatedSet = current[canon].orEmpty().toMutableSet()
            if (hidden) updatedSet.add(trackUri) else updatedSet.remove(trackUri)
            current.toMutableMap().apply {
                if (updatedSet.isEmpty()) remove(canon) else put(canon, updatedSet)
            }
        }

        val result = runCatching { client.setContextBan(trackUri, canon, hidden) }
        if (result.isFailure) {
            _hiddenByContext.update { current ->
                current.toMutableMap().apply {
                    if (previous.isEmpty()) remove(canon) else put(canon, previous)
                }
            }
            return result
        }

        if (hidden) {
            val snap = connectPlaybackMonitor.snapshot.value
            val playingCtx = snap?.contextUri?.let(::canonicalPlaylistContextUri)
            if (snap != null && snap.isLocal && snap.playing && playingCtx == canon && snap.uri == trackUri) {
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

        val previous = _ignoredInRecs.value
        _ignoredInRecs.update { current ->
            if (excluded) current + canon else current - canon
        }

        val result = runCatching { client.setIgnoredInRecs(canon, excluded) }
        if (result.isFailure) {
            _ignoredInRecs.value = previous
        }
        return result
    }

    private fun observePlaybackForHiddenSkips() {
        scope.launch {
            var lastSkippedSignature: String? = null
            var consecutiveSkips = 0
            var lastContext: String? = null
            connectPlaybackMonitor.snapshot.collect { snap ->
                val rawCtx = snap?.contextUri
                if (snap == null || !snap.isLocal || !snap.playing || rawCtx.isNullOrBlank() || snap.uri.isBlank()) {
                    consecutiveSkips = 0
                    if (snap == null || !snap.playing) lastSkippedSignature = null
                    return@collect
                }
                val canonCtx = canonicalPlaylistContextUri(rawCtx)
                if (canonCtx != lastContext) {
                    lastContext = canonCtx
                    consecutiveSkips = 0
                    lastSkippedSignature = null
                }

                if (isHidden(canonCtx, snap.uri)) {
                    val signature = "${snap.target.trackKey}|$canonCtx|${snap.uri}"
                    if (signature != lastSkippedSignature && consecutiveSkips < MAX_CONSECUTIVE_SKIPS) {
                        lastSkippedSignature = signature
                        consecutiveSkips++
                        Log.i(TAG, "Skipping hidden track ${snap.uri} in $canonCtx")
                        spirc.playerNext()
                    }
                } else {
                    consecutiveSkips = 0
                    lastSkippedSignature = null
                }
            }
        }
    }
}
