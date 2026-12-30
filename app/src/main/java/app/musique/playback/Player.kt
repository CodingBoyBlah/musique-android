package app.musique.playback

import android.app.Application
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
import app.musique.core.model.getCover
import app.musique.core.model.toPlayableAudio
import app.musique.core.spirc.SpircWrapper
import app.musique.data.repository.SettingsRepository
import app.musique.playback.callbacks.PlayerEventCallback
import app.musique.playback.model.PlaybackOwner
import app.musique.playback.model.RepeatMode
import app.musique.services.PlaybackService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@UnstableApi
class Player @Inject constructor(
    private val application: Application,
    val stateHolder: PlaybackStateHolder,
    val spirc: SpircWrapper,
    val json: Json,
    private val settingsRepository: SettingsRepository,
) : SimpleBasePlayer(application.mainLooper) {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    var engine: AudioEngine =
        AudioEngine(
            application.applicationContext,
            object : PlayerEventCallback {
                override fun onTrackChange(spotify_uri: String, json_str: String) {
                    val generation = stateHolder.ensureLocalEvent() ?: return
                    val audio = decodeAudio(spotify_uri, json_str) ?: return
                    scope.launch {
                        if (stateHolder.acceptsLocalEvent(generation)) stateHolder.setAudio(audio)
                    }
                }

                override fun onPositionUpdate(
                    spotify_uri: String,
                    position_ms: Long,
                    json_raw: String
                ) {
                    val generation = stateHolder.ensureLocalEvent() ?: return
                    val heardMs = engine.anchorPosition(position_ms)
                    val sampledAt = System.currentTimeMillis()
                    // The native dispatcher is ordered. Decode off the UI thread and only
                    // when needed, without holding up the clock for a metadata fetch.
                    val audio = if (json_raw.isNotEmpty() && stateHolder.needsLocalMetadata(spotify_uri)) {
                        decodeAudio(spotify_uri, json_raw)
                    } else null
                    scope.launch {
                        if (!stateHolder.acceptsLocalEvent(generation)) return@launch
                        stateHolder.setLocalPosition(spotify_uri, heardMs, sampledAt, audio)
                    }
                }

                override fun onPlayingStatus(playing: Boolean) {
                    Log.i("PlaybackTrace", "librespot playing=$playing (intent canPlay=${stateHolder.playbackIntent.canPlay} local=${stateHolder.localPlaybackAllowed})")
                    val generation = stateHolder.ensureLocalEvent() ?: run { engine.pause(); return }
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
                    val generation = stateHolder.ensureLocalEvent() ?: return
                    scope.launch {
                        if (!stateHolder.acceptsLocalEvent(generation)) return@launch
                        stateHolder.setShuffleEnabled(shuffle)
                        invalidateState()
                        // Persist the runtime state without sending another Connect command.
                        settingsRepository.setShuffle(shuffle)
                    }
                }

                override fun onRepeatChanged(context: Boolean, track: Boolean) {
                    val generation = stateHolder.ensureLocalEvent() ?: return
                    scope.launch {
                        if (!stateHolder.acceptsLocalEvent(generation)) return@launch
                        stateHolder.setRepeatMode(RepeatMode.fromSettings(context, track))
                        invalidateState()
                        settingsRepository.setRepeatMode(context, track)
                    }
                }
            }, stateHolder
        )


    private fun decodeAudio(uri: String, raw: String): PlayableAudio? = try {
        when {
            uri.startsWith("spotify:episode:") -> json.decodeFromString<Episode>(raw).toPlayableAudio()
            uri.startsWith("spotify:track:") -> json.decodeFromString<Track>(raw).toPlayableAudio()
            else -> null
        }
    } catch (error: Exception) {
        Log.w("Player", "Could not decode playback metadata", error)
        null
    }

    private fun isForeignPauseAfterPlay(): Boolean {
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
                    // Stop the speaker now. AudioEngine paces and retains any in-flight PCM
                    // while the decoder processes the pause command.
                    engine.pause()
                    stateHolder.setPlaying(false)
                    if (intent.userPaused) audioFocusManager.updateAudioFocus(false, STATE_READY)
                    invalidateState()
                } else {
                    engine.resume()
                }
            }
        }
        scope.launch {
            var outputPlaying = false
            var lastNotifiedSignature: Any? = null
            var lastNotifiedPosMs = Long.MIN_VALUE
            var lastNotifiedPosAtMs = 0L
            combine(stateHolder.state, spirc.rebuildingPlayback) { state, restoring ->
                state to restoring
            }.collect { (state, restoring) ->
                if (state.owner != PlaybackOwner.LOCAL) {
                    engine.pause()
                    if (state.owner == PlaybackOwner.REMOTE) engine.discardPending()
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

                val signature = listOf(
                    state.owner,
                    state.currentAudio?.uri,
                    state.currentAudio?.name,
                    state.currentAudio?.duration,
                    state.isPlaying,
                    state.isBuffering,
                    state.shuffleEnabled,
                    state.repeatMode,
                    state.playbackSpeed,
                    restoring?.currentAudio?.uri,
                    restoring?.isPlaying,
                )
                val posMs = state.position.active.inWholeMilliseconds
                val posAtMs = state.position.lastSync
                val positionChanged = if (lastNotifiedPosMs == Long.MIN_VALUE) {
                    true
                } else if (state.isPlaying && !state.isBuffering) {
                    val elapsedMs = (posAtMs - lastNotifiedPosAtMs).coerceAtLeast(0L)
                    val expectedMs = lastNotifiedPosMs + (elapsedMs * state.playbackSpeed).toLong()
                    kotlin.math.abs(posMs - expectedMs) > 800L
                } else {
                    posMs != lastNotifiedPosMs
                }
                if (signature != lastNotifiedSignature || positionChanged) {
                    lastNotifiedSignature = signature
                    lastNotifiedPosMs = posMs
                    lastNotifiedPosAtMs = posAtMs
                    invalidateState()
                }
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
            .setAudioAttributes(PlaybackService.AUDIO_ATTRIBUTES)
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
        val albumTitle = audio.sourceTrack?.album?.name ?: audio.showName
        val primaryArtist = audio.artists?.firstOrNull()?.name ?: audio.showName
        val durationMs = audio.duration.takeIf { it > 0L }
        val coverUrl = (audio.getCover(CoverSize.LARGE) ?: audio.covers.firstOrNull())
            ?.uri
            ?.takeIf { it.isNotBlank() }
            ?.let(::resolveArtworkUrl)

        val mediaMetadata = MediaMetadata.Builder()
            .setTitle(audio.name)
            .setDisplayTitle(audio.name)
            .setArtist(subtitle)
            .setSubtitle(subtitle)
            .setAlbumTitle(albumTitle)
            .setAlbumArtist(primaryArtist)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(if (audio.isEpisode()) MediaMetadata.MEDIA_TYPE_PODCAST else MediaMetadata.MEDIA_TYPE_MUSIC)
            .apply {
                if (durationMs != null) setDurationMs(durationMs)
                if (coverUrl != null) setArtworkUri(coverUrl.toUri())
            }
            .build()

        val mediaItem = MediaItem.Builder()
            .setMediaId(audio.id)
            .setUri(audio.uri)
            .setMediaMetadata(mediaMetadata)
            .build()

        // Expose a 3-slot virtual playlist [prev, current, next] with index=1 so Media3's
        // hasPreviousMediaItem() and hasNextMediaItem() stay true. Android SystemUI, Lock Screen,
        // Bluetooth AVRCP, and Xiaomi HyperIsland require this to enable Skip Previous / Next.
        val currentItemData = MediaItemData.Builder(audio.uri)
            .setMediaItem(mediaItem)
            .setDurationUs(if (durationMs != null) durationMs * 1000L else C.TIME_UNSET)
            .setDefaultPositionUs(0L)
            .setIsSeekable(durationMs != null)
            .setMediaMetadata(mediaMetadata)
            .build()

        val playlist = listOf(
            virtualNavItem(VIRTUAL_PREV_UID),
            currentItemData,
            virtualNavItem(VIRTUAL_NEXT_UID),
        )

        val buffering = restoring != null || (!ps.isPlaying && ps.isBuffering)
        val playbackState = if (buffering) STATE_BUFFERING else STATE_READY
        val playWhenReady = restoring != null || (intent.canPlay && (ps.isPlaying || buffering))
        val speed = ps.playbackSpeed.coerceIn(0.25f, 3.0f)

        val posMs = (
            if (ps === actual) stateHolder.estimatePosition().inWholeMilliseconds
            else ps.position.active.inWholeMilliseconds
        ).coerceAtLeast(0L).let { pos ->
            if (durationMs != null) pos.coerceAtMost(durationMs) else pos
        }

        // Use a live extrapolating PositionSupplier while actively playing so SystemUI and
        // Xiaomi HyperIsland animate progress smoothly at 60fps without snapping or freezing.
        val isActivelyAdvancing = playWhenReady && playbackState == STATE_READY && !buffering &&
            !(restoring != null && intent.focusPaused)
        val positionSupplier = if (isActivelyAdvancing) {
            PositionSupplier.getExtrapolating(posMs, speed)
        } else {
            PositionSupplier.getConstant(posMs)
        }

        return State.Builder()
            .setAudioAttributes(PlaybackService.AUDIO_ATTRIBUTES)
            .setShuffleModeEnabled(ps.shuffleEnabled)
            .setRepeatMode(ps.repeatMode.toMediaRepeatMode())
            .setPlaybackState(playbackState)
            .setAvailableCommands(determineCommands())
            .setPlayWhenReady(playWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(if (restoring != null && intent.focusPaused) {
                PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            } else PLAYBACK_SUPPRESSION_REASON_NONE)
            .setPlaybackParameters(PlaybackParameters(speed))
            .setCurrentMediaItemIndex(CURRENT_VIRTUAL_INDEX)
            .setContentPositionMs(positionSupplier)
            .setIsLoading(buffering)
            .setPlaylist(playlist)
            .build()
    }

    private fun virtualNavItem(uid: String): MediaItemData =
        MediaItemData.Builder(uid)
            .setMediaItem(
                MediaItem.Builder()
                    .setMediaId(uid)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .build()
                    )
                    .build()
            )
            .setIsSeekable(false)
            .build()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        Log.i("PlaybackTrace", "media session playWhenReady=$playWhenReady")
        // Only system controllers come through here (the app's own buttons talk to
        // spirc directly), and none of them may drive a device that isn't this phone.
        if (!stateHolder.localPlaybackAllowed && (playWhenReady || spirc.rebuildingPlayback.value == null ||
                stateHolder.state.value.owner == PlaybackOwner.REMOTE)
        ) {
            return Futures.immediateVoidFuture()
        }
        if (!playWhenReady) {
            engine.pause()
            spirc.playerPause()
            invalidateState()
            return Futures.immediateVoidFuture()
        }
        val currentMedia3State =
            if (stateHolder.state.value.currentAudio == null) STATE_IDLE else STATE_READY

        if (currentMedia3State != STATE_IDLE && awaitingAudioFocus(currentMedia3State)) {
            spirc.pauseForAudioFocus()
            invalidateState()
            return Futures.immediateVoidFuture()
        }
        if (spirc.playerPlay()) {
            engine.resume()
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int
    ): ListenableFuture<*> {
        if (!stateHolder.localPlaybackAllowed) return Futures.immediateVoidFuture()
        when (seekCommand) {
            COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, COMMAND_SEEK_TO_PREVIOUS -> {
                spirc.playerPrevious()
                invalidateState()
            }
            COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_NEXT -> {
                spirc.playerNext()
                invalidateState()
            }
            COMMAND_SEEK_TO_MEDIA_ITEM -> {
                when {
                    mediaItemIndex < CURRENT_VIRTUAL_INDEX -> {
                        spirc.playerPrevious()
                        invalidateState()
                    }
                    mediaItemIndex > CURRENT_VIRTUAL_INDEX -> {
                        spirc.playerNext()
                        invalidateState()
                    }
                    else -> seekCurrentImmediate(positionMs)
                }
            }
            COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            COMMAND_SEEK_TO_DEFAULT_POSITION -> {
                seekCurrentImmediate(positionMs)
            }
        }
        return Futures.immediateVoidFuture()
    }

    private fun seekCurrentImmediate(positionMs: Long) {
        val target = (if (positionMs == C.TIME_UNSET) 0L else positionMs).coerceAtLeast(0L)
        stateHolder.seekImmediate(target)
        invalidateState()
        scope.launch {
            spirc.seekTo(target)
            invalidateState()
        }
    }

    override fun handleStop(): ListenableFuture<*> {
        // A stop is the session going away (notification dismissed, app swiped),
        // never a reason to pause what another device is playing.
        if (!stateHolder.localPlaybackAllowed) return Futures.immediateVoidFuture()
        spirc.playerPause()
        engine.pause()
        audioFocusManager.updateAudioFocus(false, STATE_IDLE)
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        if (!stateHolder.localPlaybackAllowed) return Futures.immediateVoidFuture()
        val mode = RepeatMode.entries.firstOrNull { it.toMediaRepeatMode() == repeatMode }
            ?: return Futures.immediateVoidFuture()
        if (spirc.repeat(mode.repeat, mode.repeatTrack)) {
            scope.launch {
                stateHolder.setRepeatMode(mode)
                invalidateState()
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        if (stateHolder.localPlaybackAllowed && spirc.shuffle(shuffleModeEnabled)) {
            stateHolder.setShuffleEnabled(shuffleModeEnabled)
            invalidateState()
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
        // The native playback engine prepares its decoder on load or warmResume.
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        val chosen = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
        val uri = chosen?.localConfiguration?.uri?.toString()
        val currentUri = stateHolder.state.value.currentAudio?.uri
        if (uri != null && uri == currentUri) {
            if (startPositionMs != C.TIME_UNSET && startPositionMs > 0L) {
                seekCurrentImmediate(startPositionMs)
            }
        } else if (uri != null && uri.startsWith("spotify:")) {
            spirc.load(app.musique.core.model.OutifyUri.fromUriString(uri))
        }
        invalidateState()
        return Futures.immediateVoidFuture()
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
            return Player.Commands.Builder()
                .add(COMMAND_GET_CURRENT_MEDIA_ITEM)
                .add(COMMAND_GET_TIMELINE)
                .add(COMMAND_GET_METADATA)
                .add(COMMAND_GET_AUDIO_ATTRIBUTES)
                .apply {
                    if (spirc.rebuildingPlayback.value != null && stateHolder.state.value.owner != PlaybackOwner.REMOTE) {
                        add(COMMAND_PLAY_PAUSE)
                    }
                }.build()
        }
        val builder = Player.Commands.Builder()
            .add(COMMAND_PLAY_PAUSE)
            .add(COMMAND_PREPARE)
            .add(COMMAND_SET_MEDIA_ITEM)
            .add(COMMAND_GET_CURRENT_MEDIA_ITEM)
            .add(COMMAND_GET_TIMELINE)
            .add(COMMAND_GET_METADATA)
            .add(COMMAND_GET_AUDIO_ATTRIBUTES)
            .add(COMMAND_SEEK_TO_DEFAULT_POSITION)
            .add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_NEXT)
            .add(COMMAND_SEEK_TO_PREVIOUS)
            .add(COMMAND_SEEK_TO_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .add(COMMAND_SET_REPEAT_MODE)
            .add(COMMAND_SET_SHUFFLE_MODE)
            .add(COMMAND_SET_SPEED_AND_PITCH)
            .add(COMMAND_STOP)

        return builder.build()
    }
}

/** Resolves Spotify image IDs and full HTTP/HTTPS artwork URLs without double-prefixing. */
internal fun resolveArtworkUrl(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        trimmed
    } else {
        ALBUM_COVER_URL + trimmed
    }
}

internal const val CURRENT_VIRTUAL_INDEX = 1
private const val VIRTUAL_PREV_UID = "__musique_virtual_prev__"
private const val VIRTUAL_NEXT_UID = "__musique_virtual_next__"

/** How long after a Play a pause from another device is treated as a focus reaction, not intent. */
private const val FOREIGN_PAUSE_WINDOW_MS = 3_000L
