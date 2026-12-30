package app.musique.playback

import android.content.Context
import android.util.Log
import app.musique.core.model.PlayableAudio
import app.musique.core.spirc.QueueTrackDto
import app.musique.core.spirc.Spirc
import app.musique.playback.model.PlaybackOwner
import app.musique.playback.model.RepeatMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PlaybackPersistence"
private const val FILE_NAME = "last_playback_state.json"
private const val PERIODIC_SAVE_MS = 15_000L

@Serializable
data class PersistedPlaybackState(
    val audio: PlayableAudio,
    val positionMs: Long = 0L,
    val contextUri: String = "",
    val prevTracks: List<QueueTrackDto> = emptyList(),
    val nextTracks: List<QueueTrackDto> = emptyList(),
    val shuffle: Boolean = false,
    val repeatContext: Boolean = false,
    val repeatTrack: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val savedAtMs: Long = 0L,
)

/**
 * Atomically persists the exact last played item, timestamp, queue, and modes
 * to `filesDir/last_playback_state.json` and restores + pre-arms the native
 * Rust 4-second playout ring on cold startup for instant (<15 ms) playback.
 */
@Singleton
class PlaybackPersistence @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json,
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fileLock = Any()

    @Volatile
    private var activeContextUri: String = ""

    @Volatile
    private var observerStarted = false

    @Volatile
    var lastRestored: PersistedPlaybackState? = null
        private set

    private val stateFile: File
        get() = File(context.filesDir, FILE_NAME)

    fun setContextUri(uri: String?) {
        if (!uri.isNullOrBlank()) {
            activeContextUri = uri
        }
    }

    /** Loads the last persisted playback snapshot from disk, or null if absent/corrupt. */
    fun load(): PersistedPlaybackState? = synchronized(fileLock) {
        val file = stateFile
        if (!file.isFile) return null
        return try {
            val raw = file.readText()
            if (raw.isBlank()) return null
            val parsed = json.decodeFromString<PersistedPlaybackState>(raw)
            if (parsed.audio.uri.isBlank()) null else parsed
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse persisted playback state", e)
            null
        }
    }

    /** Deletes persisted playback state (called on sign-out). */
    fun clear() {
        lastRestored = null
        activeContextUri = ""
        synchronized(fileLock) {
            runCatching { stateFile.delete() }
            runCatching { File(context.filesDir, "$FILE_NAME.tmp").delete() }
        }
    }

    /**
     * Immediately restores the UI state on cold startup and tells the native
     * Rust engine to restore the queue and pre-decode 4 seconds of PCM at the
     * exact saved timestamp from `resume_cache` / offline downloads.
     */
    fun restoreOnStartup(stateHolder: PlaybackStateHolder, nativeReady: Boolean): PersistedPlaybackState? {
        val saved = load() ?: return null
        lastRestored = saved
        if (saved.contextUri.isNotBlank()) {
            activeContextUri = saved.contextUri
        }
        val durationMs = saved.audio.duration.coerceAtLeast(0L)
        val clampedPos = if (durationMs > 0L) saved.positionMs.coerceIn(0L, durationMs) else saved.positionMs.coerceAtLeast(0L)

        // Hydrate UI immediately (Frame 1 shows exact song, artwork, and timestamp).
        stateHolder.restorePersisted(
            audio = saved.audio,
            positionMs = clampedPos,
            shuffle = saved.shuffle,
            repeatMode = RepeatMode.fromSettings(saved.repeatContext, saved.repeatTrack),
            playbackSpeed = saved.playbackSpeed.coerceIn(0.5f, 3.0f),
        )

        if (nativeReady) {
            warmNativeFromSaved(saved, clampedPos)
        }
        Log.i(TAG, "Restored persisted track ${saved.audio.name} (${saved.audio.uri}) at ${clampedPos}ms")
        return saved
    }

    fun warmNativeFromSaved(saved: PersistedPlaybackState, positionMs: Long = saved.positionMs) {
        runCatching {
            val prevJson = json.encodeToString(saved.prevTracks)
            val nextJson = json.encodeToString(saved.nextTracks)
            Spirc.restoreQueue(
                contextUri = saved.contextUri,
                currentUri = saved.audio.uri,
                prevJson = prevJson,
                nextJson = nextJson,
                shuffle = saved.shuffle,
                repeatContext = saved.repeatContext,
                repeatTrack = saved.repeatTrack,
            )
            Spirc.warmResume(saved.audio.uri, positionMs.coerceAtLeast(0L))
        }.onFailure {
            Log.w(TAG, "warmNativeFromSaved failed", it)
        }
    }

    /** Begins observing [stateHolder] to continuously persist exact playback progress. */
    fun startObserving(stateHolder: PlaybackStateHolder) {
        if (observerStarted) return
        observerStarted = true

        // Save immediately on track, play/pause, shuffle, repeat, or speed transitions.
        ioScope.launch {
            stateHolder.state
                .map {
                    listOf(
                        it.owner,
                        it.currentAudio?.uri,
                        it.currentAudio?.name,
                        it.isPlaying,
                        it.shuffleEnabled,
                        it.repeatMode,
                        it.playbackSpeed,
                    )
                }
                .distinctUntilChanged()
                .collect {
                    flushAsync(stateHolder)
                }
        }

        // Save exact timestamp periodically while playing without re-serializing the full queue.
        ioScope.launch {
            while (isActive) {
                delay(PERIODIC_SAVE_MS)
                val st = stateHolder.state.value
                if (st.owner == PlaybackOwner.LOCAL && st.currentAudio != null && st.isPlaying) {
                    saveSnapshotBlocking(stateHolder, refreshQueue = false)
                }
            }
        }
    }

    /** Non-blocking flush for normal UI/lifecycle transitions. */
    fun flushAsync(stateHolder: PlaybackStateHolder) {
        ioScope.launch {
            saveSnapshotBlocking(stateHolder, refreshQueue = true)
        }
    }

    /** Synchronous atomic flush safe for `onStop`, `onTaskRemoved`, and `onDestroy`. */
    fun flushBlocking(stateHolder: PlaybackStateHolder) {
        saveSnapshotBlocking(stateHolder, refreshQueue = true)
    }

    private fun saveSnapshotBlocking(stateHolder: PlaybackStateHolder, refreshQueue: Boolean = true) {
        val st = stateHolder.state.value
        if (st.owner != PlaybackOwner.LOCAL) return
        val audio = st.currentAudio ?: return
        // Never overwrite rich metadata with an unresolved URI placeholder.
        if (audio.sourceTrack == null && audio.sourceEpisode == null && audio.name == audio.uri) return

        val nativePos = runCatching { Spirc.heardPositionMs() }.getOrDefault(-1L)
        val estPos = stateHolder.estimatePosition().inWholeMilliseconds
        val rawPos = if (nativePos > 0L) nativePos else estPos
        val durationMs = audio.duration.coerceAtLeast(0L)
        val clampedPos = if (durationMs > 0L) rawPos.coerceIn(0L, durationMs) else rawPos.coerceAtLeast(0L)

        val cached = lastRestored?.takeIf { !refreshQueue && it.audio.uri == audio.uri }
        val prevTracks = cached?.prevTracks ?: runCatching {
            val raw = Spirc.previousTracks()
            if (raw.isNullOrBlank() || raw == "[]") emptyList()
            else json.decodeFromString<List<QueueTrackDto>>(raw)
        }.getOrElse { lastRestored?.prevTracks ?: emptyList() }

        val nextTracks = cached?.nextTracks ?: runCatching {
            val raw = Spirc.nextTracks()
            if (raw.isNullOrBlank() || raw == "[]") emptyList()
            else json.decodeFromString<List<QueueTrackDto>>(raw)
        }.getOrElse { lastRestored?.nextTracks ?: emptyList() }

        val snapshot = PersistedPlaybackState(
            audio = audio,
            positionMs = clampedPos,
            contextUri = activeContextUri,
            prevTracks = prevTracks.takeLast(30),
            nextTracks = nextTracks.take(80),
            shuffle = st.shuffleEnabled,
            repeatContext = st.repeatMode.repeat,
            repeatTrack = st.repeatMode.repeatTrack,
            playbackSpeed = st.playbackSpeed,
            savedAtMs = System.currentTimeMillis(),
        )
        lastRestored = snapshot
        writeAtomic(snapshot)
    }

    private fun writeAtomic(snapshot: PersistedPlaybackState) = synchronized(fileLock) {
        try {
            val encoded = json.encodeToString(snapshot)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(encoded)
            if (!tmp.renameTo(stateFile)) {
                stateFile.writeText(encoded)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist playback state", e)
        }
    }
}
