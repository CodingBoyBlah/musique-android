package app.musique.core.downloads

import android.content.Context
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import app.musique.R
import app.musique.core.AuthStateEvent
import app.musique.core.AuthStateEventBus
import app.musique.core.connect.ConnectPlayback
import app.musique.core.connect.ConnectTarget
import app.musique.core.model.OutifyUri
import app.musique.core.spirc.SpircWrapper
import app.musique.data.repository.CollectionSession
import app.musique.playback.PlaybackStateHolder
import app.musique.playback.Player
import app.musique.playback.model.PlaybackOwner
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** Owns the queue and local playback while Connect is unavailable or offline mode is enabled. */
@OptIn(UnstableApi::class)
@Singleton
class OfflinePlayback @Inject constructor(
    @ApplicationContext private val context: Context,
    private val holder: PlaybackStateHolder,
    private val spirc: SpircWrapper,
    private val downloads: DownloadManager,
    private val player: Lazy<Player>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var queue = emptyList<String>()
    private var index = 0
    private var playing = false
    private var started = false
    private var lastLocalUri: String? = null
    private var lastLocalContext: String? = null
    private var lastLocalPosition = 0L
    private var lastIntent = -1L
    private var contextUri: String? = null
    private var streamQueue: StreamQueue? = null
    private var waitingForIndex: Int? = null
    private var handoff: Job? = null
    private val failed = mutableSetOf<String>()

    @Serializable
    private data class StreamQueue(val context: String, val current: String?, val next: List<String>)

    @Volatile
    var isActive = false
        private set

    val requested: Boolean
        get() = downloads.offlineMode.value || !downloads.hasConnection || !spirc.isUsable

    /** The wrapper receives null when it should use its normal Connect load path. */
    fun routeLoad(
        context: OutifyUri?,
        startUri: String? = null,
        orderedUris: List<String> = emptyList(),
        shuffle: Boolean = false,
    ): Boolean? {
        if (!requested) return null
        val contextUri = (context ?: OutifyUri.Liked).toUriString()
        val selectedUri = startUri ?: contextUri.takeIf { DownloadManager.isDownloadable(it) }
        val items = orderedUris.ifEmpty { downloads.itemsOf(contextUri) }
        return play(items.ifEmpty { listOfNotNull(selectedUri) }, selectedUri, shuffle, contextUri = contextUri)
    }

    fun play(
        uris: List<String>,
        startUri: String? = null,
        shuffle: Boolean = false,
        positionMs: Long = 0L,
        contextUri: String? = null,
    ): Boolean {
        if (startUri != null && !canPlayOffline(startUri)) return unavailable()
        val selected = startUri ?: uris.firstOrNull(::canPlayOffline) ?: return unavailable()
        fun open(): Boolean {
            start()
            queue = if (shuffle) uris.shuffled() else uris
            if (selected !in queue) queue = listOf(selected) + queue
            index = queue.indexOf(selected)
            this.contextUri = contextUri
            holder.playbackIntent.playByUser()
            holder.restorePlayer()
            begin(selected)
            if (load(true, positionMs)) {
                recoverToConnect()
                return true
            }
            stop()
            return unavailable()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) return open()
        scope.launch { open() }
        return true
    }

    private fun canPlayOffline(uri: String): Boolean =
        uri in downloads.downloaded.value || DownloadsNative.canPlayOffline(uri)

    private fun begin(uri: String) {
        player.get()
        DownloadsNative.offlineBegin()
        spirc.setOfflineTransportActive(true)
        isActive = true
        waitingForIndex = null
        failed.clear()
        claimLocal(uri)
    }

    private fun unavailable(): Boolean {
        onMain { Toast.makeText(context, R.string.downloads_not_on_disk, Toast.LENGTH_SHORT).show() }
        return false
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else scope.launch { action() }
    }

    private fun load(startPlaying: Boolean, positionMs: Long, keepOutput: Boolean = false): Boolean {
        val uri = queue.getOrNull(index) ?: return false
        if (!keepOutput) holder.discardPendingOutput()
        holder.setBuffering(true)
        val accepted = DownloadsNative.offlineLoad(uri, startPlaying, positionMs)
        playing = accepted && startPlaying
        return accepted
    }

    fun route(action: String, positionMs: Long = 0L): Boolean? {
        if (!isActive) return null
        return when (action) {
            "resume" -> {
                holder.playbackIntent.playByUser()
                resumeDecoder()
            }
            "pause" -> {
                holder.playbackIntent.pauseByUser()
                pauseDecoder()
            }
            "skip_next" -> advance()
            "skip_prev" -> {
                val previous = (0 until index).lastOrNull { queue[it] !in failed && canPlayOffline(queue[it]) }
                if (holder.estimatePosition().inWholeMilliseconds > 3_000 || previous == null) seek(0)
                else {
                    index = previous
                    load(playing, 0)
                }
            }
            "seek_to" -> seek(positionMs)
            else -> null
        }
    }

    fun resumeDecoder(): Boolean {
        if (waitingForIndex != null) {
            recoverToConnect()
            return false
        }
        val uri = queue.getOrNull(index) ?: return false
        claimLocal(uri)
        playing = DownloadsNative.offlinePlay()
        return playing
    }

    private fun pauseDecoder(): Boolean {
        playing = false
        return DownloadsNative.offlinePause()
    }

    private fun advance(keepOutput: Boolean = false): Boolean =
        loadAvailable(index + 1, 0, playing && holder.playbackIntent.canPlay, keepOutput)

    private fun loadAvailable(from: Int, position: Long, resume: Boolean, keepOutput: Boolean): Boolean {
        for (candidate in from until queue.size) {
            if (queue[candidate] in failed || !canPlayOffline(queue[candidate])) continue
            index = candidate
            if (load(resume, if (candidate == from) position else 0, keepOutput)) {
                waitingForIndex = null
                recoverToConnect()
                return true
            }
        }
        waitingForIndex = from
        playing = false
        holder.setBuffering(false)
        scope.launch { holder.setPlaying(false) }
        recoverToConnect()
        return false
    }

    private fun seek(positionMs: Long): Boolean {
        holder.discardPendingOutput()
        return DownloadsNative.offlineSeek(positionMs)
    }

    fun stop() {
        if (!isActive) return
        isActive = false
        playing = false
        waitingForIndex = null
        DownloadsNative.offlineStop()
        spirc.setOfflineTransportActive(false)
        holder.connectUnavailable()
    }

    internal fun retainLocalPlayback(): Boolean =
        !downloads.hasConnection && holder.localPlaybackAllowed &&
            (holder.state.value.isPlaying || lastLocalUri != null || isActive)

    /** A streaming decoder may keep going on buffered data after the Dealer drops. */
    private fun fallback(eventUri: String, ended: Boolean) {
        val intent = holder.playbackIntent.state.value
        val uri = lastLocalUri ?: return
        if (isActive || !requested || !holder.localPlaybackAllowed || !intent.canPlay || intent.generation != lastIntent) return
        if (eventUri != uri && eventUri != holder.state.value.currentAudio?.uri) return

        val position = if (holder.state.value.isPlaying) outputPosition() else lastLocalPosition
        val snapshot = streamQueue?.takeIf { it.current == uri }
        contextUri = snapshot?.context?.takeIf { it.isNotBlank() } ?: lastLocalContext
        val upcoming = upcoming(uri, snapshot)
        queue = listOf(uri) + upcoming
        index = 0
        begin(uri)
        val from = if (ended) 1 else 0
        Log.i("PlaybackTrace", "offline_handoff ended=$ended upcoming=${upcoming.size}")
        loadAvailable(from, if (ended) 0 else position, resume = true, keepOutput = true)
    }

    private fun upcoming(uri: String, snapshot: StreamQueue?): List<String> {
        val ordered = snapshot?.next.orEmpty().filter { DownloadManager.isDownloadable(it) }
        val contextUri = snapshot?.context?.takeIf { it.isNotBlank() } ?: lastLocalContext
        val collection = contextUri?.let(downloads::itemsOf).orEmpty()
        return ordered.ifEmpty { collection.indexOf(uri).takeIf { it >= 0 }?.let { collection.drop(it + 1) }.orEmpty() }
    }

    private fun recoverToConnect() {
        if (!isActive || requested || handoff?.isActive == true) return
        handoff = scope.launch {
            repeat(3) {
                if (!isActive || requested) return@launch
                val activeQueue = queue
                val next = waitingForIndex
                val candidate = next ?: index
                val finished = candidate >= activeQueue.size
                val uri = activeQueue.getOrNull(if (finished) index else candidate) ?: return@launch
                val context = contextUri?.takeIf { it.isNotBlank() && it != "spotify:web-api" } ?: uri
                val position = when {
                    finished -> holder.state.value.currentAudio?.duration ?: outputPosition()
                    next == null -> outputPosition()
                    next == 0 -> lastLocalPosition
                    else -> 0
                }
                val prepared = withContext(Dispatchers.IO) { DownloadsNative.prepareConnect(context, uri, position) }
                if (!isActive || requested) return@launch
                if (prepared && queue === activeQueue && candidate == (waitingForIndex ?: index) && next == waitingForIndex) {
                    val currentPosition = if (next == null) outputPosition() else null
                    val resume = !finished && holder.playbackIntent.canPlay && (playing || next != null)
                    if (spirc.finishOfflinePlayback(currentPosition, resume)) {
                        isActive = false
                        playing = false
                        waitingForIndex = null
                        Log.i("PlaybackTrace", "connect_handoff position_ms=${currentPosition ?: position}")
                        return@launch
                    }
                }
                delay(1_500)
            }
        }
    }

    private fun outputPosition(): Long {
        val position = holder.estimatePosition().inWholeMilliseconds
        val duration = holder.state.value.currentAudio?.duration ?: 0
        val tail = if (playing) player.get().engine.pendingOutputMs() else 0
        return (position + tail).coerceIn(0, if (duration > 0) duration else Long.MAX_VALUE)
    }

    private fun claimLocal(uri: String) {
        if (holder.localPlaybackAllowed) return
        val target = ConnectTarget(CollectionSession(OFFLINE, OFFLINE), 0, 0, 0, OFFLINE, "")
        holder.applyConnectPlayback(
            ConnectPlayback(
                target = target, localDeviceId = OFFLINE, deviceName = "", uri = uri,
                durationMs = 0, positionMs = 0, sampledAtMs = System.currentTimeMillis(), speed = 1.0,
                playing = playing, buffering = true, shuffle = false, repeatContext = false, repeatTrack = false,
            )
        )
    }

    fun start() {
        if (started) return
        started = true
        scope.launch {
            OfflineEvents.events.collect { event ->
                when (event.type) {
                    "stream_queue" -> {
                        if (!isActive) streamQueue = runCatching { Json.decodeFromString<StreamQueue>(event.uri) }.getOrNull()
                        return@collect
                    }
                    "stream_end", "stream_stopped", "stream_unavailable" -> {
                        fallback(event.uri, ended = event.type == "stream_end")
                        return@collect
                    }
                    "stream_preload" -> {
                        if (!downloads.hasConnection && !isActive) {
                            val next = upcoming(event.uri, streamQueue?.takeIf { it.current == event.uri })
                            withContext(Dispatchers.IO) { next.firstOrNull(::canPlayOffline)?.let(DownloadsNative::offlinePreload) }
                        }
                        return@collect
                    }
                }
                if (!isActive || event.uri != queue.getOrNull(index)) return@collect
                when (event.type) {
                    "end" -> advance(keepOutput = true)
                    "unavailable" -> {
                        failed.add(event.uri)
                        advance(keepOutput = true)
                    }
                    "preload" -> queue.asSequence().drop(index + 1)
                        .firstOrNull { it !in failed && canPlayOffline(it) }
                        ?.let(DownloadsNative::offlinePreload)
                    "track" -> holder.setBuffering(false)
                }
            }
        }
        scope.launch {
            holder.playbackIntent.state.map { it.canPlay }.distinctUntilChanged().collect { canPlay ->
                if (isActive && !canPlay && playing) pauseDecoder()
            }
        }
        scope.launch {
            holder.state.collect { state ->
                if (isActive && !holder.localPlaybackAllowed) {
                    queue.getOrNull(index)?.let(::claimLocal)
                } else if (!isActive && state.owner == PlaybackOwner.LOCAL && state.isPlaying) {
                    lastLocalUri = state.currentAudio?.uri
                    spirc.connectPlayback.snapshot.value?.contextUri?.takeIf { it.isNotBlank() }?.let { lastLocalContext = it }
                    lastLocalPosition = holder.estimatePosition().inWholeMilliseconds
                    lastIntent = holder.playbackIntent.state.value.generation
                } else if (!isActive && !state.isPlaying && !downloads.hasConnection) {
                    lastLocalUri?.let { fallback(it, ended = false) }
                }
            }
        }
        scope.launch {
            combine(downloads.isOnline, spirc.isUsableFlow) { online, ready -> online && ready }.collect { ready ->
                if (ready) recoverToConnect()
                else if (downloads.offlineMode.value || !holder.state.value.isPlaying ||
                    (!downloads.hasConnection && !spirc.isUsable)
                ) {
                    lastLocalUri?.let { fallback(it, ended = false) }
                }
            }
        }
        scope.launch {
            AuthStateEventBus.events.collect { event ->
                if (event == AuthStateEvent.PlaybackLoggedOut) {
                    stop()
                    lastLocalUri = null
                    lastLocalContext = null
                    streamQueue = null
                }
            }
        }
    }

    private companion object {
        const val OFFLINE = "musique-offline"
    }
}
