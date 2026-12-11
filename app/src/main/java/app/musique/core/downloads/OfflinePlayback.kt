package app.musique.core.downloads

import android.content.Context
import android.os.Looper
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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
        val items = orderedUris.ifEmpty { downloads.downloadedItemsOf(contextUri) }
        return play(items.ifEmpty { listOfNotNull(selectedUri) }, selectedUri, shuffle)
    }

    fun play(
        uris: List<String>,
        startUri: String? = null,
        shuffle: Boolean = false,
        positionMs: Long = 0L,
    ): Boolean {
        val downloaded = downloads.downloaded.value
        if (startUri != null && startUri !in downloaded) return unavailable()
        val playable = uris.filter { it in downloaded }.ifEmpty { listOfNotNull(startUri) }
        if (playable.isEmpty()) return unavailable()
        fun open(): Boolean {
            start()
            // Media notification startup is asynchronous on a cold launch. Register audio first.
            player.get()
            spirc.setOfflineTransportActive(true)
            isActive = true
            queue = if (shuffle) playable.shuffled() else playable
            index = queue.indexOf(startUri).coerceAtLeast(0)
            holder.playbackIntent.playByUser()
            holder.restorePlayer()
            claimLocal(queue[index])
            if (load(true, positionMs)) return true
            stop()
            return unavailable()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) return open()
        scope.launch { open() }
        return true
    }

    private fun unavailable(): Boolean {
        onMain { Toast.makeText(context, R.string.downloads_not_on_disk, Toast.LENGTH_SHORT).show() }
        return false
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else scope.launch { action() }
    }

    private fun load(startPlaying: Boolean, positionMs: Long): Boolean {
        val uri = queue.getOrNull(index) ?: return false
        holder.discardPendingOutput()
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
                if (holder.estimatePosition().inWholeMilliseconds > 3_000 || index == 0) seek(0)
                else {
                    index--
                    load(playing, 0)
                }
            }
            "seek_to" -> seek(positionMs)
            else -> null
        }
    }

    fun resumeDecoder(): Boolean {
        val uri = queue.getOrNull(index) ?: return false
        claimLocal(uri)
        playing = DownloadsNative.offlinePlay()
        return playing
    }

    private fun pauseDecoder(): Boolean {
        playing = false
        return DownloadsNative.offlinePause()
    }

    private fun advance(): Boolean {
        val next = (index + 1 until queue.size).firstOrNull { queue[it] in downloads.downloaded.value }
        if (next == null) {
            pauseDecoder()
            scope.launch { holder.setPlaying(false) }
            return false
        }
        index = next
        return load(playing, 0)
    }

    private fun seek(positionMs: Long): Boolean {
        holder.discardPendingOutput()
        return DownloadsNative.offlineSeek(positionMs)
    }

    fun stop() {
        if (!isActive) return
        isActive = false
        playing = false
        DownloadsNative.offlineStop()
        spirc.setOfflineTransportActive(false)
        holder.connectUnavailable()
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
                if (!isActive || event.uri != queue.getOrNull(index)) return@collect
                when (event.type) {
                    "end", "unavailable" -> advance()
                    "preload" -> queue.getOrNull(index + 1)?.let(DownloadsNative::offlinePreload)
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
                    lastLocalContext = spirc.connectPlayback.snapshot.value?.contextUri
                    lastLocalPosition = holder.estimatePosition().inWholeMilliseconds
                    lastIntent = holder.playbackIntent.state.value.generation
                }
            }
        }
        scope.launch {
            // Continue the current local song from disk after a connection loss.
            downloads.isOnline.collect { online ->
                val intent = holder.playbackIntent.state.value
                val uri = lastLocalUri
                if (!online && !isActive && intent.canPlay && intent.generation == lastIntent &&
                    uri != null && uri in downloads.downloaded.value
                ) {
                    val items = lastLocalContext?.let(downloads::downloadedItemsOf).orEmpty()
                    play(items.ifEmpty { listOf(uri) }, uri, positionMs = lastLocalPosition)
                }
            }
        }
        scope.launch {
            AuthStateEventBus.events.collect { event ->
                if (event == AuthStateEvent.PlaybackLoggedOut) {
                    stop()
                    lastLocalUri = null
                }
            }
        }
    }

    private companion object {
        const val OFFLINE = "musique-offline"
    }
}
