package app.musique.core.spirc

import app.musique.core.downloads.OfflinePlayback
import app.musique.core.downloads.DownloadsNative
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import app.musique.core.RadioResult
import app.musique.core.SpClient
import app.musique.core.connect.ConnectPlaybackMonitor
import app.musique.core.connect.ConnectCommand
import app.musique.core.connect.PlaybackRoute
import app.musique.core.connect.playbackRoute
import app.musique.core.connect.ConnectPlay
import app.musique.core.connect.dispatchPlaybackLoad
import app.musique.core.jam.JamGuestRouter
import app.musique.core.model.DevicesResponse
import app.musique.core.model.OutifyUri
import app.musique.data.repository.SavedQueueRepository
import app.musique.data.repository.SettingsRepository
import app.musique.playback.PlaybackStateHolder
import app.musique.playback.model.PlaybackOwner
import app.musique.playback.model.PlaybackState
import app.musique.services.PlaybackService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.DurationUnit
import kotlin.time.toDuration

private const val TAG = "SpircWrapper"
private const val REBUILD_PRESENTATION_GRACE_MS = 5_000L

@Serializable
data class QueueTrackDto(
    val uri: String,
    @SerialName("is_queue") val isQueue: Boolean
)

@Singleton
class SpircWrapper @Inject constructor(
    @ApplicationContext val context: Context,
    private val playbackStateHolder: PlaybackStateHolder,
    private val spClient: SpClient,
    private val settingsRepository: SettingsRepository,
    private val savedQueueRepository: SavedQueueRepository,
    private val json: Json,
    val connectPlayback: ConnectPlaybackMonitor,
    private val jamGuest: JamGuestRouter,
    private val offlinePlayback: dagger.Lazy<OfflinePlayback>,
    private val playbackPersistence: app.musique.playback.PlaybackPersistence,
) : ISpircWrapper {
    val scope = CoroutineScope(
        Dispatchers.Main.immediate + SupervisorJob()
    )

    private val _isUsable = MutableStateFlow(false)
    private val connectMonitorReady = MutableStateFlow(false)
    private var offlineTransportActive = false

    /**
     * Whether playback commands may be forwarded to the native runtime.
     */
    val isUsable: Boolean
        get() = _isUsable.value

    val isUsableFlow: StateFlow<Boolean> = _isUsable.asStateFlow()

    private val _rebuildingPlayback = MutableStateFlow<PlaybackState?>(null)
    val rebuildingPlayback = _rebuildingPlayback.asStateFlow()
    private var rebuildPresentationJob: Job? = null

    init {
        connectPlayback.start(connectMonitorReady) { offlinePlayback.get().retainLocalPlayback() }
        scope.launch {
            playbackStateHolder.state.map { it.owner to (it.currentAudio != null) }.distinctUntilChanged()
                .collect { (_, hasAudio) ->
                    if (hasAudio) try {
                        startPlaybackService()
                    } catch (error: IllegalStateException) {
                        Log.d(TAG, "Cannot start media session from background", error)
                    }
                }
        }
        scope.launch {
            connectPlayback.error.collect { error ->
                if (error != null) android.widget.Toast.makeText(context, error, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        scope.launch {
            connectPlayback.snapshot.collect { snapshot ->
                if (snapshot?.isRemote == true) reconcileAudioFocus(local = false)
                else if (snapshot?.isLocal == true) reconcileAudioFocus(local = true)
            }
        }
    }

    val usesOfflinePlayback: Boolean get() = offlinePlayback.get().requested

    /** Prevent the Connect decoder and state monitor from taking over local offline audio. */
    @Synchronized
    internal fun setOfflineTransportActive(active: Boolean) {
        if (offlineTransportActive == active) return
        val wasLocal = playbackStateHolder.localPlaybackAllowed
        offlineTransportActive = active
        connectMonitorReady.value = isUsable && !active
        if (active) {
            connectPlayback.stopForOfflinePlayback()
            Spirc.setPlaybackPaused(true)
            if (isUsable && wasLocal) Spirc.playerPause()
        }
    }

    @Synchronized
    internal fun finishOfflinePlayback(positionMs: Long?, resume: Boolean): Boolean {
        if (!isUsable || !offlineTransportActive) return false
        if (positionMs != null && !Spirc.seekTo(positionMs)) return false
        DownloadsNative.offlineStop()
        setOfflineTransportActive(false)
        Spirc.setPlaybackPaused(!resume)
        if (resume) Spirc.playerPlay()
        return true
    }

    private fun dispatchLoad(play: ConnectPlay, loadLocal: () -> Boolean): Boolean {
        if (offlineTransportActive) {
            offlinePlayback.get().stop()
            return loadLocal()
        }
        return dispatchPlaybackLoad(connectPlayback.snapshot.value, play, connectPlayback::submit, loadLocal)
    }

    /** Keep transport logging cheap on the media session thread. */
    private fun tracePlayback(what: String) {
        val intent = playbackStateHolder.playbackIntent.state.value
        val st = playbackStateHolder.state.value
        Log.i("PlaybackTrace", "$what owner=${st.owner} playing=${st.isPlaying} generation=${intent.generation}")
    }

    /** null selects the local branch; false rejects unknown/restricted ownership. */
    private fun routeRemote(action: String, value: Long? = null, uri: String? = null): Boolean? {
        jamGuest.route(action, value, uri, playbackStateHolder.localPlaybackAllowed)?.let { return it }
        val snapshot = connectPlayback.snapshot.value
        return when (val route = playbackRoute(playbackStateHolder.localPlaybackAllowed, snapshot, action, value, uri)) {
            PlaybackRoute.Local -> null
            PlaybackRoute.Unavailable -> {
                Log.w("PlaybackTrace", "remote $action refused: allowed=${snapshot?.allowed} device=${snapshot?.deviceName}")
                false
            }
            is PlaybackRoute.Remote -> {
                if (route.command.target != playbackStateHolder.state.value.remoteTarget) {
                    Log.w("PlaybackTrace", "remote $action dropped: target changed")
                    false
                } else {
                    val sent = connectPlayback.submit(route.command)
                    Log.i("PlaybackTrace", "remote $action to ${snapshot?.deviceName} submitted=$sent")
                    sent
                }
            }
        }
    }

    fun captureRemoteVolume(volume: Int): ConnectCommand? = connectPlayback.capture("volume", volume.toLong())
    fun submitRemote(command: ConnectCommand): Boolean = connectPlayback.submit(command)

    /** Reflects a lifecycle state published by [SpircController]. */
    @Synchronized
    fun onStateChanged(state: SpircState) {
        rebuildPresentationJob?.cancel()
        when (state) {
            SpircState.Rebuilding -> {
                val playback = playbackStateHolder.state.value
                val intent = playbackStateHolder.playbackIntent.state.value
                if (playback.owner == PlaybackOwner.LOCAL && playback.currentAudio != null &&
                    !offlineTransportActive && !intent.userPaused && (playback.isPlaying || playback.isBuffering ||
                        intent.focusPaused || intent.focusResumePending)
                ) {
                    // Keep the media session visible while Connect has no usable ownership snapshot.
                    _rebuildingPlayback.value = playback
                }
            }
            SpircState.Ready -> Unit
            else -> _rebuildingPlayback.value = null
        }
        _isUsable.value = state.isUsable
        connectMonitorReady.value = state.isUsable && !offlineTransportActive
        if (!state.isUsable && !offlineTransportActive) {
            connectPlayback.clear(keepLocalPlayback = state == SpircState.Rebuilding || state == SpircState.Failed)
        }
        if (state == SpircState.Ready && _rebuildingPlayback.value != null) {
            rebuildPresentationJob = scope.launch {
                withTimeoutOrNull(REBUILD_PRESENTATION_GRACE_MS) { connectPlayback.snapshot.first { it != null } }
                _rebuildingPlayback.value = null
            }
        }
    }

    @Synchronized
    private fun playByUser() {
        playbackStateHolder.playbackIntent.playByUser()
        playbackStateHolder.restorePlayer()
        Spirc.setPlaybackPaused(false)
    }

    /** Focus changes must not be mistaken for an explicit Play/Pause action. */
    @Synchronized
    fun pauseForAudioFocus() {
        val owner = playbackStateHolder.state.value.owner
        if (owner == PlaybackOwner.REMOTE || (owner != PlaybackOwner.LOCAL && rebuildingPlayback.value == null)) return
        tracePlayback("reason=audio_focus_pause origin=audio_focus")
        playbackStateHolder.playbackIntent.pauseForAudioFocus()
        Spirc.setPlaybackPaused(true)
        scope.launch { playbackStateHolder.setPlaying(false) }
        if (isUsable && !offlineTransportActive) Spirc.playerPause()
    }

    @Synchronized
    fun resumeAfterAudioFocus(): Boolean {
        if (playbackStateHolder.state.value.owner == PlaybackOwner.REMOTE) {
            reconcileAudioFocus(local = false)
            return false
        }
        val canResumeNow = playbackStateHolder.localPlaybackAllowed && (isUsable || offlineTransportActive)
        if (!playbackStateHolder.playbackIntent.resumeAfterAudioFocus(deferResume = !canResumeNow)) return false
        if (offlineTransportActive) return offlinePlayback.get().resumeDecoder()
        // Deferred until Connect confirms this phone owns playback (reconcileAudioFocus).
        if (!canResumeNow) return false
        Spirc.setPlaybackPaused(false)
        return Spirc.playerPlay()
    }

    @Synchronized
    private fun reconcileAudioFocus(local: Boolean) {
        if (offlineTransportActive) return
        val intent = playbackStateHolder.playbackIntent
        val state = intent.state.value
        if (!local) {
            if (!state.focusPaused && !state.focusResumePending) return
            intent.clearAudioFocus()
            Spirc.setPlaybackPaused(!intent.canPlay)
        } else if (isUsable && playbackStateHolder.localPlaybackAllowed && intent.consumeFocusResume()) {
            Spirc.setPlaybackPaused(false)
            Spirc.playerPlay()
        }
    }

    /**
     * Undoes a pause another Connect device sent right after the user pressed Play. The official
     * Spotify app on the same phone does this: Musique takes audio focus, Spotify loses it and
     * answers by pausing the active Connect device, which is us. Plays without touching the user's
     * intent, so it cannot loop.
     */
    @Synchronized
    fun resumeAfterForeignPause(): Boolean {
        if (!playbackStateHolder.localPlaybackAllowed || !playbackStateHolder.playbackIntent.canPlay) return false
        if (offlineTransportActive) return offlinePlayback.get().resumeDecoder()
        Spirc.setPlaybackPaused(false)
        return isUsable && Spirc.playerPlay()
    }

    @Synchronized
    fun enforcePause() {
        tracePlayback("enforce pause")
        if (!playbackStateHolder.localPlaybackAllowed) return
        if (playbackStateHolder.playbackIntent.canPlay) return
        Spirc.setPlaybackPaused(true)
        if (isUsable) Spirc.playerPause()
    }

    override fun shutdown() {
        // Persist exact timestamp before tearing down native engine.
        playbackPersistence.flushBlocking(playbackStateHolder)
        // Native teardown publishes no callback, so drop the gate here or the
        // wrapper would keep reporting itself as usable.
        _isUsable.value = false
        connectMonitorReady.value = false
        rebuildPresentationJob?.cancel()
        _rebuildingPlayback.value = null
        playbackStateHolder.playbackIntent.clearAudioFocus()
        connectPlayback.clear()
        Spirc.shutdown()
    }

    override suspend fun startRadio(trackUri: OutifyUri, shuffle: Boolean): Boolean {
        val generation = playbackStateHolder.playbackIntent.state.value.generation
        val target = connectPlayback.snapshot.value?.target
        return withContext(Dispatchers.IO) {
            val jsonResult = spClient.getRadioForTrack(trackUri.toUriString()) ?: return@withContext false
            val result: RadioResult = json.decodeFromString(jsonResult)

            if (result.total == 0 || result.mediaItems.isEmpty()) {
                return@withContext false
            }

            val playlistUri = result.mediaItems.first().uri
            val uri = OutifyUri.fromUriString(playlistUri)

            synchronized(this@SpircWrapper) {
                // Fetching a radio can outlive a subsequent user pause or selection.
                if (playbackStateHolder.playbackIntent.state.value.generation != generation
                    || (target != null && connectPlayback.snapshot.value?.target != target)) {
                    return@synchronized false
                }
                if (shuffle) shuffleLoad(playlistUri) else load(uri, trackUri)
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun startPlaybackService() {
        val intent = Intent(context, PlaybackService::class.java)
        context.startService(intent)
    }

    @OptIn(UnstableApi::class)
    private fun startForegroundPlaybackService() {
        val intent = Intent(context, PlaybackService::class.java)
        try {
            // Let Media3 keep the existing transport controls on a normal resume.
            context.startService(intent)
        } catch (e: IllegalStateException) {
            Log.d(TAG, "background service start not allowed, starting in foreground", e)
            intent.putExtra(PlaybackService.EXTRA_REQUIRE_FOREGROUND, true)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private fun makeThisDeviceActive() {
        if (playbackStateHolder.state.value.isActiveDevice) return
        Log.i(TAG, "not the active device, activating before playback")
        if (Spirc.activate()) {
            playbackStateHolder.setActiveDevice(true)
        } else {
            Log.w(TAG, "failed to activate this device")
        }
    }

    /** Logs and rejects a command that arrived while the runtime is unavailable. */
    private fun requireReady(command: String): Boolean {
        if (isUsable) return true

        Log.d(TAG, "dropping $command, spirc is not ready")
        return false
    }

    /**
     * Loads a SpotifyURI
     * @param context valid form of URI, that will get loaded. Leave empty for liked tracks
     * @param playingTrackUri from which to start playing in this context. Leave empty for first/random
     * @return `true` if loaded successfully
     */
    @Synchronized
    override fun load(context: OutifyUri?, playingTrackUri: OutifyUri?): Boolean {
        offlinePlayback.get().routeLoad(context, playingTrackUri?.toUriString())?.let { return it }
        if (!requireReady("load")) return false
        val contextStr = context?.toUriString() ?: OutifyUri.Liked.toUriString()
        return dispatchLoad(ConnectPlay(contextStr, playingTrackUri?.toUriString())) {
            playByUser()
            playbackStateHolder.discardPendingOutput()
            playbackPersistence.setContextUri(contextStr)

            scope.launch {
                savedQueueRepository.setActiveQueueId(null)

                val currentPosition = playbackStateHolder.estimatePosition().inWholeMilliseconds
                settingsRepository.saveLastPlayback(
                    trackUri = playingTrackUri?.toUriString(),
                    contextUri = context?.toUriString(),
                    positionMs = if (currentPosition > 0) currentPosition else null
                )
            }

            makeThisDeviceActive()
            startForegroundPlaybackService()
            Spirc.load(context?.toUriString(), playingTrackUri?.toUriString())
        }
    }

    /**
     * Plays [context] in the exact order shown in the UI using the native Rust queue directly,
     * preserving [context] for Recents while avoiding any post-load reorder race.
     */
    fun loadInOrder(context: OutifyUri, orderedTrackUris: List<String>, startTrackUri: String): Boolean {
        offlinePlayback.get().routeLoad(context, startTrackUri, orderedTrackUris)?.let { return it }
        if (orderedTrackUris.isEmpty()) return load(context)
        if (!requireReady("loadInOrder")) return false
        val contextStr = context.toUriString()
        val shuffle = playbackStateHolder.state.value.shuffleEnabled
        return dispatchLoad(ConnectPlay(contextStr, startTrackUri)) {
            playByUser()
            playbackStateHolder.discardPendingOutput()
            playbackPersistence.setContextUri(contextStr)

            scope.launch {
                savedQueueRepository.setActiveQueueId(null)
                settingsRepository.saveLastPlayback(
                    trackUri = startTrackUri,
                    contextUri = contextStr,
                    positionMs = 0L,
                )
            }

            makeThisDeviceActive()
            startForegroundPlaybackService()
            Spirc.loadInOrder(
                contextUri = contextStr,
                tracks = orderedTrackUris.toTypedArray(),
                startUri = startTrackUri,
                shuffle = shuffle,
                positionMs = 0L,
                startPaused = false,
            )
        }
    }

    override fun setQueue(uris: Array<String>, playingTrackUri: String?): Boolean {
        if (!requireReady("setQueue")) return false
        // Remote queue editing is not implemented; it must not steal playback.
        if (connectPlayback.snapshot.value?.isRemote == true) return false

        makeThisDeviceActive()
        startForegroundPlaybackService()
        playbackStateHolder.discardPendingOutput()
        return Spirc.setQueue(uris, playingTrackUri)
    }

    @Synchronized
    override fun localLoad(uri: String): Boolean {
        offlinePlayback.get().routeLoad(OutifyUri.fromUriString(uri))?.let { return it }
        if (!requireReady("localLoad")) return false
        if (offlineTransportActive) offlinePlayback.get().stop()
        else if (connectPlayback.snapshot.value?.isRemote == true) return false
        playByUser()
        playbackStateHolder.discardPendingOutput()
        playbackPersistence.setContextUri(uri)

        scope.launch {
            savedQueueRepository.setActiveQueueId(null)
        }

        makeThisDeviceActive()
        startForegroundPlaybackService()
        return Spirc.localLoad(uri)
    }

    /**
     * Shuffles the playback
     * @return <code>true</code> if success
     */
    override fun shuffle(enabled: Boolean): Boolean {
        // Another device plays: toggle its shuffle over Connect, like the Spotify app does.
        if (!playbackStateHolder.localPlaybackAllowed) return routeRemote("set_shuffling_context", if (enabled) 1 else 0) == true
        scope.launch {
            savedQueueRepository.setActiveQueueId(null)
            settingsRepository.setShuffle(enabled)
        }

        if (!requireReady("shuffle")) return false
        return Spirc.shuffle(enabled)
    }

    /**
     * Repeats the playback
     * @param repeat whether to even repeat
     * @param repeatTrack whether to repeat current track
     * @return <code>true</code> if success
     */
    override fun repeat(repeat: Boolean, repeatTrack: Boolean): Boolean {
        if (!playbackStateHolder.localPlaybackAllowed) {
            val snapshot = connectPlayback.snapshot.value ?: return false
            // Spotify cycles off -> context -> track; send only the options that change.
            var sent = true
            if (snapshot.repeatTrack != repeatTrack && !repeatTrack) sent = routeRemote("set_repeating_track", 0) == true
            if (snapshot.repeatContext != repeat) sent = routeRemote("set_repeating_context", if (repeat) 1 else 0) == true && sent
            if (snapshot.repeatTrack != repeatTrack && repeatTrack) sent = routeRemote("set_repeating_track", 1) == true && sent
            return sent
        }
        scope.launch {
            settingsRepository.setRepeatMode(repeat, repeatTrack)
        }

        if (!requireReady("repeat")) return false
        return Spirc.repeat(repeat, repeatTrack)
    }

    /**
     * Loads the context URI and starts playing randomly within it
     */
    @Synchronized
    override fun shuffleLoad(uri: String?): Boolean {
        offlinePlayback.get().routeLoad(uri?.let { OutifyUri.fromUriString(it) }, shuffle = true)?.let { return it }
        if (!requireReady("shuffleLoad")) return false
        val contextStr = uri ?: OutifyUri.Liked.toUriString()
        return dispatchLoad(ConnectPlay(contextStr, shuffle = true)) {
            playByUser()
            playbackStateHolder.discardPendingOutput()
            playbackPersistence.setContextUri(contextStr)

            scope.launch {
                savedQueueRepository.setActiveQueueId(null)
                settingsRepository.saveLastPlayback(
                    trackUri = null,
                    contextUri = uri,
                    positionMs = null
                )
            }

            makeThisDeviceActive()
            startForegroundPlaybackService()
            Spirc.shuffleLoad(uri)
        }
    }

    /**
     * Adds a SpotifyURI to queue
     * @param spotifyUri valid form of URI, that will get loaded
     * @return `true` if loaded successfully
     */
    override fun addToQueue(spotifyUri: String?): Boolean {
        jamGuest.route("add_to_queue", uri = spotifyUri, local = playbackStateHolder.localPlaybackAllowed)?.let { return it }
        if (!playbackStateHolder.localPlaybackAllowed) {
            return spotifyUri != null && routeRemote("add_to_queue", uri = spotifyUri) == true
        }
        if (!requireReady("addToQueue")) return false

        // TODO: cache in kotlin, so we can have faster UX
        return Spirc.addToQueue(spotifyUri)
    }

    /**
     * Activates current Spirc session
     * @return `true` if success
     */
    override fun activate(): Boolean {
        if (!requireReady("activate")) return false
        return Spirc.activate()
    }

    /**
     * Transfers current Spirc session
     * @return `true` if success
     */
    override fun transfer(): Boolean {
        if (!requireReady("transfer")) return false
        return Spirc.transfer()
    }

    /**
     * Transfers only if native Connect state says it is safe, including paused
     * remote sessions and Jams. Like other blocking JNI calls, call off the main thread.
     */
    override fun smartTransfer(): Boolean {
        if (!requireReady("smartTransfer")) return false

        return Spirc.automaticTransfer(forceSmart = true)
    }

    /**
     * Sets the volume for the current Spotify Connect session.
     */
    override fun setVolume(volume: Int): Boolean {
        if (!requireReady("setVolume")) return false
        routeRemote("volume", volume.toLong())?.let { return it }
        return Spirc.setVolume(volume)
    }

    /**
     * Checks if Spotify already has an active playback device (including paused
     * sessions). Retries startup failures, then throws rather than treating an
     * unknown device state as safe to take over.
     */
    override suspend fun hasActiveDevice(): Boolean = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                val raw = spClient.getDevices() ?: error("Device lookup returned no response")
                val devices = json.decodeFromString<DevicesResponse>(raw)
                // A hidden/restricted device can own playback without being selectable.
                return@withContext devices.activeDeviceId?.isNotBlank()
                    ?: devices.devices.any { it.isActive }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
            }
            if (attempt < 2) delay(500)
        }
        throw IllegalStateException("Could not check active playback devices", lastError)
    }

    /**
     * Seeks the current track to given position
     * @return `true` if success
     */
    override suspend fun seekTo(positionMs: Long): Boolean {
        if (positionMs < 0) {
            return false
        }
        offlinePlayback.get().route("seek_to", positionMs)?.let { return it }

        val prepared = runCatching { Spirc.isAudioPrepared() }.getOrDefault(false)
        if (!isUsable && !prepared && !requireReady("seekTo")) return false
        routeRemote("seek_to", positionMs)?.let { return it }

        val audio = playbackStateHolder.state.value.currentAudio
        val duration = audio?.duration?.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = positionMs.coerceAtMost(duration)
        // Submit in gesture order. A slow DataStore edit must never delay a seek or
        // let it land on the next song, and a rejected seek must leave output intact.
        if (!Spirc.seekTo(target)) return false
        playbackStateHolder.discardPendingOutput()
        playbackStateHolder.seekTo(target.toDuration(DurationUnit.MILLISECONDS))
        playbackStateHolder.updatePosition(target)
        playbackPersistence.flushAsync(playbackStateHolder)
        scope.launch {
            if (playbackStateHolder.localPlaybackAllowed && playbackStateHolder.state.value.currentAudio?.uri == audio?.uri) {
                settingsRepository.savePlaybackPosition(target)
            }
        }
        return true
    }

    /**
     * Tells the player to start playing
     */
    @Synchronized
    override fun playerPlay(): Boolean {
        tracePlayback("play")
        offlinePlayback.get().route("resume")?.let { accepted ->
            if (accepted) scope.launch { playbackStateHolder.setPlaying(true) }
            return accepted
        }
        // Allow instant cold-start playback as soon as warmResume has pre-armed the ring.
        val prepared = runCatching { Spirc.isAudioPrepared() }.getOrDefault(false)
        if (!isUsable && !prepared && !requireReady("playerPlay")) return false
        // A brief roster gap after activation or a network change must not lose the
        // matching Play for a local Pause. Never activate or transfer on this path.
        val current = playbackStateHolder.state.value
        val retainedLocal = current.owner == PlaybackOwner.LOCAL && current.currentAudio != null &&
            connectPlayback.snapshot.value?.isRemote != true
        if (!retainedLocal) routeRemote("resume")?.let { return it }

        playByUser()
        startForegroundPlaybackService()
        val accepted = Spirc.playerPlay()
        if (accepted) {
            scope.launch { playbackStateHolder.setPlaying(true) }
        } else {
            playbackStateHolder.playbackIntent.pauseByUser()
            Spirc.setPlaybackPaused(true)
        }
        return accepted
    }

    /**
     * Tells the player to pause playing
     */
    @Synchronized
    override fun playerPause(): Boolean {
        tracePlayback("pause")
        offlinePlayback.get().route("pause")?.let { return it }
        val owner = playbackStateHolder.state.value.owner
        val localWithoutSnapshot = connectPlayback.snapshot.value?.isRemote != true &&
            (owner == PlaybackOwner.LOCAL || (owner != PlaybackOwner.REMOTE && rebuildingPlayback.value != null))
        if (!localWithoutSnapshot) routeRemote("pause")?.let { return it }
        // Record intent even during a rebuild, before a delayed Playing event can arrive.
        playbackStateHolder.playbackIntent.pauseByUser()
        Spirc.setPlaybackPaused(true)
        scope.launch {
            playbackStateHolder.setPlaying(false)
            playbackPersistence.flushAsync(playbackStateHolder)
        }
        return (!isUsable && !runCatching { Spirc.isAudioPrepared() }.getOrDefault(false)) || Spirc.playerPause()
    }

    /**
     * Tells the player to toggle play status
     */
    @Synchronized
    override fun playerPlayPause(): Boolean {
        return if (playbackStateHolder.shouldPauseOnToggle()) playerPause() else playerPlay()
    }

    /**
     * Tells the player to skip to the next track
     */
    override fun playerNext(): Boolean {
        offlinePlayback.get().route("skip_next")?.let { return it }
        if (!requireReady("playerNext")) return false
        playbackStateHolder.restorePlayer()
        routeRemote("skip_next")?.let { return it }
        return Spirc.playerNext().also { if (it) playbackStateHolder.discardPendingOutput() }
    }

    /**
     * Tells the player to play the previous track, or return to the start of current track
     */
    override fun playerPrevious(): Boolean {
        offlinePlayback.get().route("skip_prev")?.let { return it }
        if (!requireReady("playerPrevious")) return false
        playbackStateHolder.restorePlayer()
        routeRemote("skip_prev")?.let { return it }
        return Spirc.playerPrevious().also { if (it) playbackStateHolder.discardPendingOutput() }
    }

    /**
     * Gets the previous tracks from queue
     */
    override suspend fun previousTracks(): List<QueueTrackDto> = withContext(Dispatchers.IO) {
        val previousTracksJson = Spirc.previousTracks()
        if (previousTracksJson.isEmpty() || previousTracksJson == "[]") return@withContext emptyList()

        try {
            json.decodeFromString<List<QueueTrackDto>>(previousTracksJson)
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    /**
     * Gets the next tracks from queue
     */
    override suspend fun nextTracks(): List<QueueTrackDto> = withContext(Dispatchers.IO) {
        val nextTracksJson = Spirc.nextTracks()
        if (nextTracksJson.isEmpty() || nextTracksJson == "[]") return@withContext emptyList()

        try {
            json.decodeFromString<List<QueueTrackDto>>(nextTracksJson)
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    /**
     * Adds a track to play next (inserts at the beginning of the queue)
     * @param trackUri the track URI to play next
     * @return `true` if successful
     */
    override suspend fun playNext(trackUri: String): Boolean {
        return try {
            withContext(Dispatchers.IO) {
                val nextTracks: List<QueueTrackDto> = nextTracks()

                val nextUris = nextTracks.map { it.uri }
                val newQueue = arrayOf(trackUri) + nextUris.toTypedArray()

                setQueue(newQueue, trackUri)
            }
        } catch (_: Exception) {
            false
        }
    }
}
