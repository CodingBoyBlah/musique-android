package app.musique.playback

import android.app.Application
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.audio.AudioFocusManager
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.core.model.CoverSize
import app.musique.core.model.Episode
import app.musique.core.model.Track
import app.musique.core.model.PlayableAudio
import app.musique.core.model.asInt
import app.musique.core.model.getCover
import app.musique.core.model.toPlayableAudio
import app.musique.core.spirc.SpircWrapper
import app.musique.data.repository.SettingsRepository
import app.musique.playback.callbacks.PlayerEventCallback
import app.musique.playback.model.PlaybackOwner
import app.musique.playback.model.RepeatMode
import app.musique.services.PlaybackService
import coil3.Bitmap
import coil3.ImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.DurationUnit
import kotlin.time.toDuration

@Singleton
@UnstableApi
class Player @Inject constructor(
    private val application: Application,
    val stateHolder: PlaybackStateHolder,
    val spirc: SpircWrapper,
    val json: Json,
    val imageLoader: ImageLoader,
    private val settingsRepository: SettingsRepository,
) : SimpleBasePlayer(application.mainLooper) {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    @Volatile
    var currentArtworkBitmap: Bitmap? = null

    @Volatile
    private var currentArtworkBytes: ByteArray? = null

    @Volatile
    private var currentArtworkUri: String? = null

    private var artworkJob: Job? = null

    var engine: AudioEngine =
        AudioEngine(
            application.applicationContext,
            object : PlayerEventCallback {
                override fun onTrackChange(spotify_uri: String, json_str: String) {
                    app.musique.core.connect.SpotifyAppGuard.onLocalStart()
                    val generation = stateHolder.captureLocalEvent()
                    scope.launch {
                        if (!stateHolder.acceptsLocalEvent(generation)) return@launch
                        val audio = if (spotify_uri.startsWith("spotify:episode:")) {
                            val episode: Episode = try {
                                json.decodeFromString(json_str)
                            } catch (e: Exception) {
                                Log.w("Player", "Failed to decode episode JSON", e)
                                return@launch
                            }
                            episode.toPlayableAudio()
                        } else {
                            val track: Track = try {
                                json.decodeFromString(json_str)
                            } catch (e: Exception) {
                                Log.w("Player", "Failed to decode track JSON", e)
                                return@launch
                            }
                            track.toPlayableAudio()
                        }
                        stateHolder.setAudio(audio)
                    }
                }

                override fun onPositionUpdate(
                    spotify_uri: String,
                    position_ms: Long,
                    json_raw: String
                ) {
                    val generation = stateHolder.captureLocalEvent()
                    // Report what is coming out of the speaker, not what the decoder just produced,
                    // stamped now rather than when the main thread gets to it.
                    val heardMs = engine.anchorPosition(position_ms)
                    val sampledAt = System.currentTimeMillis()
                    scope.launch {
                        if (!stateHolder.acceptsLocalEvent(generation)) return@launch
                        stateHolder.seekTo(heardMs.toDuration(DurationUnit.MILLISECONDS), sampledAt)

                        if (spotify_uri.startsWith("spotify:episode:") && stateHolder.needsLocalMetadata(spotify_uri)) {
                            val episode: Episode? = try {
                                json.decodeFromString(json_raw)
                            } catch (e: Exception) {
                                Log.w(
                                    "Player",
                                    "Failed to decode episode JSON in position update",
                                    e
                                )
                                null
                            }
                            episode?.let { stateHolder.setAudio(it.toPlayableAudio()) }
                        } else if (spotify_uri.startsWith("spotify:track:") && stateHolder.needsLocalMetadata(spotify_uri)) {
                            val track: Track? = try {
                                json.decodeFromString(json_raw)
                            } catch (e: Exception) {
                                Log.w("Player", "Failed to decode track JSON in position update", e)
                                null
                            }
                            track?.let { stateHolder.setAudio(it.toPlayableAudio()) }
                        }

                        invalidateState()
                    }
                }

                override fun onPlayingStatus(playing: Boolean) {
                    if (playing && stateHolder.localPlaybackAllowed) app.musique.core.connect.SpotifyAppGuard.onLocalStart()
                    Log.i("PlaybackTrace", "librespot playing=$playing (intent canPlay=${stateHolder.playbackIntent.canPlay} local=${stateHolder.localPlaybackAllowed})")
                    val generation = stateHolder.captureLocalEvent()
                    if (!stateHolder.localPlaybackAllowed) { engine.pause(); return }
                    if (!playing && isForeignPauseAfterPlay()) {
                        // Keep the output running from its buffer; librespot resumes a moment later.
                        Log.i("Player", "ignoring a pause from another device right after Play")
                        scope.launch { spirc.resumeAfterForeignPause() }
                        return
                    }
                    if (!playing || !stateHolder.playbackIntent.canPlay) engine.pause()
                    scope.launch {
                        if (!stateHolder.acceptsLocalEvent(generation)) return@launch
                        if (playing && stateHolder.playbackIntent.canPlay) {
                            if (awaitingAudioFocus(STATE_READY)) {
                                engine.pause()
                                spirc.pauseForAudioFocus()
                            } else {
                                engine.resume()
                                stateHolder.setPlaying(true)
                            }
                        } else {
                            stateHolder.setPlaying(false)
                            if (playing) {
                                // A queued event or a Connect transfer cannot undo a local pause.
                                spirc.enforcePause()
                            }
                        }
                        invalidateState()
                    }
                }

                override fun onShuffleChanged(shuffle: Boolean) {
                    val generation = stateHolder.captureLocalEvent()
                    scope.launch {
                        if (!stateHolder.acceptsLocalEvent(generation)) return@launch
                        stateHolder.setShuffleEnabled(shuffle)
                        invalidateState()
                        // Persist the runtime state without sending another Connect command.
                        settingsRepository.setShuffle(shuffle)
                    }
                }

                override fun onRepeatChanged(context: Boolean, track: Boolean) {
                    val generation = stateHolder.captureLocalEvent()
                    scope.launch {
                        if (!stateHolder.acceptsLocalEvent(generation)) return@launch
                        stateHolder.setRepeatMode(RepeatMode.fromSettings(context, track))
                        invalidateState()
                        settingsRepository.setRepeatMode(context, track)
                    }
                }
            }, stateHolder
        )


    /**
     * A pause the user did not ask for (their intent still says play), arriving within a few
     * seconds of their Play: another Connect device reacting to losing audio focus to us.
     */
    private fun isForeignPauseAfterPlay(): Boolean = withinPlayWindow()

    /**
     * MIUI lets one media session play at a time. When Musique starts, the official
     * Spotify app's session flips to "playing" too (it mirrors the active Connect
     * device), and systemui pauses whichever started first, which is us. A user does
     * not pause from the lock screen in the instant after pressing Play.
     */
    private fun isSystemPauseAfterPlay(): Boolean = withinPlayWindow()

    private fun withinPlayWindow(): Boolean {
        val intent = stateHolder.playbackIntent
        if (!intent.canPlay) return false
        val playAt = intent.lastPlayByUserAt
        if (playAt == 0L) return false
        return System.nanoTime() / 1_000_000 - playAt <= FOREIGN_PAUSE_WINDOW_MS
    }

    private val audioFocusManager = AudioFocusManager(
        application.applicationContext,
        application.mainLooper,
        object : AudioFocusManager.PlayerControl {
            override fun setVolumeMultiplier(volume: Float) {
                Log.i("Player", "Volume changed to $volume")
                engine.setVolume(volume)
            }

            override fun executePlayerCommand(command: Int) {
                Log.i("PlaybackTrace", "audio focus command=$command intent=${stateHolder.playbackIntent.state.value}")
                if (command == AudioFocusManager.PLAYER_COMMAND_PLAY_WHEN_READY) {
                    spirc.resumeAfterAudioFocus()
                    return
                }
                when (command) {
                    AudioFocusManager.PLAYER_COMMAND_WAIT_FOR_CALLBACK,
                    AudioFocusManager.PLAYER_COMMAND_DO_NOT_PLAY -> {
                        engine.pause()
                        spirc.pauseForAudioFocus()
                        scope.launch {
                            stateHolder.setPlaying(false)
                            invalidateState()
                        }
                    }
                }
            }
        }
    )

    private fun awaitingAudioFocus(playbackState: Int): Boolean =
        when (audioFocusManager.updateAudioFocus(true, playbackState)) {
            AudioFocusManager.PLAYER_COMMAND_WAIT_FOR_CALLBACK -> true
            AudioFocusManager.PLAYER_COMMAND_DO_NOT_PLAY -> {
                // A synchronous request denial is distinct from the manager's loss callback.
                Log.w("PlaybackTrace", "reason=focus_denied origin=audio_focus intent=${stateHolder.playbackIntent.state.value}")
                false
            }
            else -> false
        }

    init {
        stateHolder.discardOutput = { engine.discardPending() }
        stateHolder.heardPosition = { engine.heardPositionMs() }
        audioFocusManager.setAudioAttributes(PlaybackService.AUDIO_ATTRIBUTES)
        scope.launch {
            stateHolder.playbackIntent.state.collect { intent ->
                if (!stateHolder.localPlaybackAllowed) {
                    engine.pause()
                    invalidateState()
                    return@collect
                }
                if (!intent.canPlay) {
                    if (intent.focusPaused) {
                        engine.pause()
                    } else {
                        // A user pause: librespot stops decoding first and its Paused event pauses
                        // the output. Pausing the output before that let the decoder run ahead and
                        // block with librespot's own Pause still queued behind it.
                        val generation = intent.generation
                        launch {
                            kotlinx.coroutines.delay(USER_PAUSE_OUTPUT_FALLBACK_MS)
                            val now = stateHolder.playbackIntent.state.value
                            if (!now.canPlay && now.generation == generation) engine.pause()
                        }
                    }
                    stateHolder.setPlaying(false)
                    if (intent.userPaused) audioFocusManager.updateAudioFocus(false, STATE_READY)
                    invalidateState()
                } else {
                    engine.resume()
                }
            }
        }
        scope.launch {
            var audio: PlayableAudio? = null
            var outputPlaying = false
            combine(stateHolder.state, spirc.rebuildingPlayback) { state, restoring ->
                state to restoring
            }.collect { (state, restoring) ->
                if (state.owner != PlaybackOwner.LOCAL) {
                    engine.pause()
                    val intent = stateHolder.playbackIntent.state.value
                    if (state.owner == PlaybackOwner.REMOTE ||
                        (restoring == null && !intent.focusPaused && !intent.focusResumePending)
                    ) {
                        audioFocusManager.updateAudioFocus(false, STATE_IDLE)
                    }
                }
                val shouldPlay = stateHolder.localPlaybackAllowed && state.isPlaying && stateHolder.playbackIntent.canPlay
                if (shouldPlay && !outputPlaying) {
                    if (awaitingAudioFocus(STATE_READY)) spirc.pauseForAudioFocus()
                    else engine.resume()
                }
                outputPlaying = shouldPlay
                if (audio != state.currentAudio) {
                    audio = state.currentAudio
                    updateArtwork(audio)
                }
                invalidateState()
            }
        }
    }

    private fun updateArtwork(audio: PlayableAudio?) {
        artworkJob?.cancel()
        val cover = audio?.covers?.firstOrNull { it.size == CoverSize.LARGE.asInt() }
            ?: audio?.covers?.firstOrNull()
        val url = cover?.let { ALBUM_COVER_URL + it.uri }
        currentArtworkUri = url
        currentArtworkBitmap = null
        currentArtworkBytes = null
        if (url == null) return
        artworkJob = scope.launch {
            try {
                val (bitmap, bytes) = withContext(Dispatchers.IO) {
                    val result = imageLoader.execute(ImageRequest.Builder(application).data(url).allowHardware(false).build())
                    val original = result.image?.toBitmap()
                    val bitmap = original?.let {
                        val ratio = minOf(1f, 1024f / maxOf(it.width, it.height))
                        if (ratio < 1f) it.scale((it.width * ratio).toInt(), (it.height * ratio).toInt()) else it
                    }
                    val bytes = bitmap?.let {
                        ByteArrayOutputStream().use { stream ->
                            it.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
                            stream.toByteArray()
                        }
                    }
                    bitmap to bytes
                }
                if (stateHolder.state.value.currentAudio != audio) return@launch
                currentArtworkBitmap = bitmap
                currentArtworkBytes = bytes
                invalidateState()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Player", "artwork load failed", error)
            }
        }
    }

    override fun getState(): State {
        val actual = stateHolder.state.value
        val intent = stateHolder.playbackIntent.state.value
        val restoring = spirc.rebuildingPlayback.value?.takeIf {
            actual.owner != PlaybackOwner.REMOTE && !actual.isPlaying && !intent.userPaused
        }
        val ps = if (actual.currentAudio == null) restoring ?: actual else actual
        // Another device playing is not this phone playing. Showing it as a playing
        // media session made MIUI (which allows one playing session) and the official
        // Spotify app's own session pause it, and that pause went straight to the
        // laptop. The app's own screens still control the other device.
        val audio = ps.currentAudio?.takeIf { ps.owner == PlaybackOwner.LOCAL } ?: return State.Builder()
            .setPlaybackState(STATE_IDLE)
            .setShuffleModeEnabled(ps.shuffleEnabled)
            .setRepeatMode(ps.repeatMode.toMediaRepeatMode())
            .setAvailableCommands(determineCommands())
            .setPlayWhenReady(false, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaylist(emptyList())
            .build()

        val subtitle = audio.artists?.joinToString { it.name }
            ?: audio.showName
            ?: application.getString(R.string.player_unknown_source)

        val mediaMetadata = MediaMetadata.Builder()
            .setTitle(audio.name)
            .setDisplayTitle(audio.name)
            .setArtist(subtitle)
            .setMediaType(if (audio.isEpisode()) MediaMetadata.MEDIA_TYPE_PODCAST else MediaMetadata.MEDIA_TYPE_MUSIC)
            .apply {
                currentArtworkUri?.let { setArtworkUri(it.toUri()) }
                currentArtworkBytes?.let { bytes ->
                    setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
            .build()

        val mediaItem = MediaItem.Builder()
            .setMediaId(audio.id)
            .setUri(audio.uri)
            .setMediaMetadata(mediaMetadata)
            .build()

        val playlist = listOf(
            MediaItemData.Builder(audio.id)
                .setMediaItem(mediaItem)
                .setDurationUs(audio.duration * 1000L)
                .setDefaultPositionUs(0)
                .setIsSeekable(true)
                .setMediaMetadata(mediaItem.mediaMetadata)
                .build()
        )

        val buffering = restoring != null || (!ps.isPlaying && ps.isBuffering)
        val playbackState = if (buffering) STATE_BUFFERING else STATE_READY

        return State.Builder()
            .setAudioAttributes(PlaybackService.AUDIO_ATTRIBUTES)
            .setShuffleModeEnabled(ps.shuffleEnabled)
            .setRepeatMode(ps.repeatMode.toMediaRepeatMode())
            .setPlaybackState(playbackState)
            .setAvailableCommands(determineCommands())
            .setPlayWhenReady(restoring != null || (intent.canPlay && (ps.isPlaying || buffering)), PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(if (restoring != null && intent.focusPaused) {
                PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            } else PLAYBACK_SUPPRESSION_REASON_NONE)
            .setPlaybackParameters(PlaybackParameters(ps.playbackSpeed))
            .setCurrentMediaItemIndex(if (playlist.isNotEmpty()) 0 else C.INDEX_UNSET)
            .setContentPositionMs(ps.position.active.inWholeMilliseconds)
            .setIsLoading(buffering)
            .setPlaylist(playlist)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        Log.i("PlaybackTrace", "media session playWhenReady=$playWhenReady")
        // Only system controllers come through here (the app's own buttons talk to
        // spirc directly), and none of them may drive a device that isn't this phone.
        if (!stateHolder.localPlaybackAllowed && (playWhenReady || spirc.rebuildingPlayback.value == null ||
                stateHolder.state.value.owner == PlaybackOwner.REMOTE)
        ) {
            return Futures.immediateVoidFuture()
        }
        if (!playWhenReady && isSystemPauseAfterPlay()) {
            Log.i("Player", "ignoring a system pause right after Play")
            return Futures.immediateVoidFuture()
        }
        if (!playWhenReady) {
            // The output pauses on librespot's Paused event (or the fallback in the intent collector).
            spirc.playerPause()
            audioFocusManager.updateAudioFocus(false, STATE_READY)
            return Futures.immediateVoidFuture()
        }
        val currentMedia3State =
            if (stateHolder.state.value.currentAudio == null) STATE_IDLE else STATE_READY

        if (!spirc.playerPlay()) return Futures.immediateVoidFuture()
        if (currentMedia3State != STATE_IDLE && awaitingAudioFocus(currentMedia3State)) spirc.pauseForAudioFocus()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int
    ): ListenableFuture<*> {
//        spirc.seekTo(mediaItemIndex, positionMs)
        when (seekCommand) {
            COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> spirc.playerPrevious()
            COMMAND_SEEK_TO_PREVIOUS -> spirc.playerPrevious()

            COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> spirc.playerNext()
            COMMAND_SEEK_TO_NEXT -> spirc.playerNext()

            COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> scope.launch {
                spirc.seekTo(positionMs)
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        // A stop is the session going away (notification dismissed, app swiped),
        // never a reason to pause what another device is playing.
        if (!stateHolder.localPlaybackAllowed) return Futures.immediateVoidFuture()
        spirc.playerPause()
        engine.pause()
        audioFocusManager.updateAudioFocus(false, STATE_IDLE)
        return Futures.immediateVoidFuture()
    }

    // TODO: Handle repeat mode
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
//        spirc.setRepeatMode(when (repeatMode) {
//            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
//            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
//            else -> RepeatMode.NONE
//        })
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        scope.launch(Dispatchers.IO) {
            spirc.shuffle(shuffleModeEnabled)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        setSpeed(playbackParameters.speed)
        return Futures.immediateVoidFuture()
    }

    fun setSpeed(speed: Float) {
        if (!stateHolder.localPlaybackAllowed) return
        scope.launch {
            stateHolder.setSpeed(speed)
            invalidateState()
        }
    }

    override fun handlePrepare(): ListenableFuture<*> {
        // Nothing to do: spirc commands are gated on the runtime state, so a
        // prepare arriving during a rebuild is simply dropped.
        return super.handlePrepare()
    }

    public override fun handleRelease(): ListenableFuture<*> {
        scope.cancel()
        engine.pause()
        engine.releaseAudioTrack()
        engine.releaseNative()

        audioFocusManager.release()
        return Futures.immediateVoidFuture()
    }

    private fun determineCommands(): Player.Commands {
        if (!stateHolder.localPlaybackAllowed) {
            val allowed = spirc.connectPlayback.snapshot.value?.allowed.orEmpty()
            return Player.Commands.Builder()
                .add(COMMAND_GET_CURRENT_MEDIA_ITEM).add(COMMAND_GET_METADATA)
                .apply {
                    if ("resume" in allowed || "pause" in allowed || spirc.rebuildingPlayback.value != null) {
                        add(COMMAND_PLAY_PAUSE)
                    }
                    if ("seek_to" in allowed) add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                    if ("skip_next" in allowed) { add(COMMAND_SEEK_TO_NEXT); add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) }
                    if ("skip_prev" in allowed) { add(COMMAND_SEEK_TO_PREVIOUS); add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) }
                }.build()
        }
        val builder = Player.Commands.Builder()
            .add(COMMAND_PLAY_PAUSE)
            .add(COMMAND_PREPARE)
            .add(COMMAND_GET_CURRENT_MEDIA_ITEM)
            .add(COMMAND_GET_METADATA)
            .add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_NEXT)
            .add(COMMAND_SEEK_TO_PREVIOUS)
            .add(COMMAND_SEEK_TO_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .add(COMMAND_SET_REPEAT_MODE)
            .add(COMMAND_SET_SHUFFLE_MODE)
            .add(COMMAND_STOP)

        return builder.build()
    }
}

/** How long after a Play a pause from another device is treated as a focus reaction, not intent. */
private const val FOREIGN_PAUSE_WINDOW_MS = 3_000L

/** If librespot never confirms a user pause, the output pauses on its own after this long. */
private const val USER_PAUSE_OUTPUT_FALLBACK_MS = 1_200L
