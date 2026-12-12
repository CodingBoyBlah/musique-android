package app.musique.ui.screens.player

import android.util.LruCache
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.model.OutifyUri
import app.musique.core.model.PlayableAudio
import app.musique.core.model.SpotifyUri
import app.musique.core.model.toPlayableAudio
import app.musique.core.spirc.SpircWrapper
import app.musique.data.metadata.Metadata
import app.musique.data.repository.PlaylistEditor
import app.musique.data.repository.SettingsRepository
import app.musique.playback.PlaybackStateHolder
import app.musique.playback.SleepTimer
import app.musique.playback.model.PlaybackOwner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import javax.inject.Inject

internal object QueueNative {
    @JvmStatic external fun snapshot(remote: Boolean): String?
    @JvmStatic external fun update(action: String): Boolean
    @JvmStatic external fun recommendations(context: String, track: String): String?
}

@Serializable
internal data class UpcomingQueueSnapshot(
    @SerialName("current_uri") val currentUri: String,
    @SerialName("current_uid") val currentUid: String,
    @SerialName("context_uri") val contextUri: String,
    val tracks: List<UpcomingTrack>,
)

@Serializable
internal data class UpcomingTrack(val uri: String, val uid: String, val provider: String, val smart: Boolean) {
    val section: QueueSection
        get() = when {
            provider == "autoplay" -> QueueSection.AUTOPLAY
            provider == "queue" && !smart -> QueueSection.MANUAL
            else -> QueueSection.CONTEXT
        }
}

internal enum class QueueSection { MANUAL, CONTEXT, AUTOPLAY }

internal enum class QueueOperationError { EDIT, SMART_SHUFFLE }

@HiltViewModel
class NowPlayingQueueViewModel @Inject constructor(
    private val playback: PlaybackStateHolder,
    private val spirc: SpircWrapper,
    private val settings: SettingsRepository,
    private val metadata: Metadata,
    private val editor: PlaylistEditor,
    private val json: Json,
    sleepTimer: SleepTimer,
) : ViewModel() {
    private val _snapshot = MutableStateFlow<UpcomingQueueSnapshot?>(null)
    internal val snapshot = _snapshot.asStateFlow()
    private val _audio = MutableStateFlow<Map<String, PlayableAudio>>(emptyMap())
    internal val audio = _audio.asStateFlow()
    private val _smartContext = MutableStateFlow<String?>(null)
    internal val smartContext = _smartContext.asStateFlow()
    private val _busy = MutableStateFlow(false)
    internal val busy = _busy.asStateFlow()
    private val _error = MutableStateFlow<QueueOperationError?>(null)
    internal val error = _error.asStateFlow()
    internal val timer = sleepTimer.state
    internal val localPlayback = playback.state.map { it.owner == PlaybackOwner.LOCAL }.distinctUntilChanged()

    private val operations = Mutex()
    private val audioCache = LruCache<String, PlayableAudio>(180)
    private val smartSuggestions = mutableSetOf<String>()
    private var lastSmartRequest: Pair<String, String>? = null
    /** After a failed smart shuffle fill, wait before asking Spotify again (the queue polls every 1.5 s). */
    private var smartRetryAt = 0L

    init {
        viewModelScope.launch {
            combine(
                _snapshot.subscriptionCount.map { it > 0 }.distinctUntilChanged(),
                _smartContext,
                playback.state.map { Triple(it.owner, it.currentAudio?.uri, it.shuffleEnabled) }.distinctUntilChanged(),
            ) { subscribed, smart, state -> Triple(subscribed, smart, state) }.collectLatest { (subscribed, smart, state) ->
                val (owner, currentUri, shuffling) = state
                if (currentUri == null) {
                    publish(null)
                    return@collectLatest
                }
                if (smart != null && (!shuffling || owner != PlaybackOwner.LOCAL)) {
                    operations.withLock { leaveSmartShuffle(owner == PlaybackOwner.LOCAL) }
                }
                if (!subscribed && smart == null) return@collectLatest
                while (isActive) {
                    val current = readSnapshot(owner == PlaybackOwner.REMOTE)
                    publish(current?.takeIf { it.currentUri == currentUri })
                    if (smart != null && current != null) {
                        operations.withLock {
                            if (_smartContext.value == smart) {
                                if (current.contextUri != smart) leaveSmartShuffle(local = true)
                                else if (current.tracks.none { it.smart }) addSmartTracks(current)
                            }
                        }
                    }
                    delay(1_500)
                }
            }
        }
    }

    private var audioUris: List<String> = emptyList()
    private var audioJob: Job? = null

    /** Loads row metadata without collecting [_snapshot], so only UI collectors keep polling alive. */
    private fun publish(snapshot: UpcomingQueueSnapshot?) {
        _snapshot.value = snapshot
        val uris = snapshot?.tracks.orEmpty().map(UpcomingTrack::uri).distinct()
        if (uris == audioUris) return
        audioUris = uris
        audioJob?.cancel()
        audioJob = viewModelScope.launch { loadAudio(uris) }
    }

    internal fun dismissError() { _error.value = null }

    internal fun edit(expected: UpcomingQueueSnapshot, keep: List<Int>) = launchOperation {
        val applied = playback.state.value.owner == PlaybackOwner.LOCAL && update(buildJsonObject {
            put("action", "edit")
            put("expected", json.encodeToJsonElement(UpcomingQueueSnapshot.serializer(), expected))
            putJsonArray("keep") { keep.forEach { add(it) } }
        }.toString())
        if (!applied) _error.value = QueueOperationError.EDIT
        refresh()
    }

    internal fun toggleShuffle() = launchOperation {
        val state = playback.state.value
        if (state.owner == PlaybackOwner.REMOTE) {
            spirc.shuffle(!state.shuffleEnabled)
            return@launchOperation
        }
        when {
            _smartContext.value != null -> {
                leaveSmartShuffle(local = true)
                if (spirc.shuffle(false)) settings.setShuffle(false)
            }
            !state.shuffleEnabled -> if (spirc.shuffle(true)) settings.setShuffle(true)
            else -> {
                val current = readSnapshot(remote = false)
                if (current != null && current.currentUri == state.currentAudio?.uri && addSmartTracks(current)) {
                    _smartContext.value = current.contextUri
                } else {
                    _error.value = QueueOperationError.SMART_SHUFFLE
                }
            }
        }
        refresh()
    }

    private fun launchOperation(block: suspend () -> Unit) {
        if (!_busy.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                _error.value = null
                operations.withLock { block() }
            } finally {
                _busy.value = false
            }
        }
    }

    private suspend fun leaveSmartShuffle(local: Boolean) {
        if (local) update("""{"action":"remove_smart"}""")
        smartSuggestions.clear()
        lastSmartRequest = null
        _smartContext.value = null
    }

    private suspend fun addSmartTracks(current: UpcomingQueueSnapshot): Boolean {
        val attempt = current.contextUri to current.currentUid.ifBlank { current.currentUri }
        if (_smartContext.value != null && lastSmartRequest == attempt) return false
        if (android.os.SystemClock.elapsedRealtime() < smartRetryAt) return false
        lastSmartRequest = attempt
        val exclude = (current.tracks.map(UpcomingTrack::uri) + current.currentUri + smartSuggestions).toHashSet()
        val playlist = OutifyUri.fromUriString(current.contextUri) as? SpotifyUri.Playlist
        val playlistSuggestions = playlist?.let {
            spotifyOrNull { editor.recommendations(it.id, exclude.map { uri -> uri.substringAfterLast(':') }) }
        }.orEmpty().filterNot(exclude::contains)
        val suggestions = playlistSuggestions.ifEmpty {
            val context = current.contextUri.takeIf { it.startsWith("spotify:") } ?: current.currentUri
            spotifyOrNull {
                withContext(Dispatchers.IO) {
                    QueueNative.recommendations(context, current.currentUri)?.let { json.decodeFromString<List<String>>(it) }
                }
            }.orEmpty().filterNot(exclude::contains)
        }
        if (suggestions.isEmpty()) return smartFillFailed()
        val added = update(buildJsonObject {
            put("action", "add_smart")
            put("context_uri", current.contextUri)
            putJsonArray("tracks") { suggestions.forEach { add(it) } }
        }.toString())
        if (!added) return smartFillFailed()
        readSnapshot(remote = false)?.tracks?.filter(UpcomingTrack::smart)?.forEach {
            smartSuggestions.add(it.uri)
        }
        return true
    }

    /** Lets the same track try again later instead of leaving smart shuffle silently empty. */
    private fun smartFillFailed(): Boolean {
        lastSmartRequest = null
        smartRetryAt = android.os.SystemClock.elapsedRealtime() + 30_000L
        return false
    }

    private suspend fun refresh() {
        val state = playback.state.value
        publish(
            readSnapshot(state.owner == PlaybackOwner.REMOTE)
                ?.takeIf { it.currentUri == state.currentAudio?.uri }
        )
    }

    private suspend fun readSnapshot(remote: Boolean): UpcomingQueueSnapshot? = spotifyOrNull {
        withContext(Dispatchers.IO) {
            QueueNative.snapshot(remote)?.let { json.decodeFromString<UpcomingQueueSnapshot>(it) }
        }
    }

    private suspend fun update(action: String): Boolean = spotifyOrNull {
        withContext(Dispatchers.IO) { QueueNative.update(action) }
    } == true

    private suspend fun loadAudio(uris: List<String>) {
        val resolved = uris.mapNotNull { uri -> audioCache.get(uri)?.let { uri to it } }.toMap().toMutableMap()
        _audio.value = resolved.toMap()
        for (batch in uris.filterNot(resolved::containsKey).chunked(16)) {
            val tracks = spotifyOrNull { metadata.getTrackMetadata(batch.filter { it.startsWith("spotify:track:") }) }.orEmpty()
            val episodes = spotifyOrNull { metadata.getEpisodeMetadata(batch.filter { it.startsWith("spotify:episode:") }) }.orEmpty()
            (tracks.map { it.toPlayableAudio() } + episodes.map { it.toPlayableAudio() }).forEach {
                audioCache.put(it.uri, it)
                resolved[it.uri] = it
            }
            _audio.value = resolved.toMap()
        }
    }
}

private suspend fun <T> spotifyOrNull(block: suspend () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
