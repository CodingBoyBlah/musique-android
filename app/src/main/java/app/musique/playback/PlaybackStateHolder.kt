package app.musique.playback

import app.musique.core.model.PlayableAudio
import app.musique.core.connect.ConnectPlayback
import app.musique.core.connect.ConnectTarget
import app.musique.core.connect.metadataScope
import app.musique.playback.model.PlaybackOwner
import app.musique.playback.model.PlayState
import app.musique.playback.model.PlaybackState
import app.musique.playback.model.PositionInfo
import app.musique.playback.model.RepeatMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.toDuration

@Singleton
class PlaybackStateHolder @Inject constructor() {
    val playbackIntent = PlaybackIntent()

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val _position = MutableStateFlow(Duration.ZERO)
    val position: StateFlow<Duration> = _position.asStateFlow()

    /**
     * Mini-player visibility is a user decision, not a property of playback metadata.
     */
    private val _playerDismissed = MutableStateFlow(false)
    val playerDismissed: StateFlow<Boolean> = _playerDismissed.asStateFlow()

    /** Called by the swipe-down gesture. Playback state (including artwork) is left intact. */
    fun dismissPlayer() {
        _playerDismissed.value = true
    }

    /** Called only for explicit user playback actions or a genuinely new track. */
    fun restorePlayer() {
        _playerDismissed.value = false
    }

    /** Set by the player: throws away buffered audio before a seek, skip or load. */
    @Volatile
    var discardOutput: (() -> Unit)? = null

    fun discardPendingOutput() {
        if (localPlaybackAllowed) discardOutput?.invoke()
    }

    /** Set by the player: the position the listener hears, from the audio output's own clock. */
    @Volatile
    var heardPosition: (() -> Long?)? = null

    private val mutex = Mutex()
    private val localGeneration = java.util.concurrent.atomic.AtomicLong()

    /** Wall-clock time of the latest native buffer transition, for snapshot freshness. */
    @Volatile
    private var lastBufferEventAtMs = 0L

    val localPlaybackAllowed: Boolean get() = state.value.owner == PlaybackOwner.LOCAL

    /** While a local load is buffering the next tap cancels playback, as in Media3. */
    fun shouldPauseOnToggle(): Boolean {
        val playback = state.value
        if (playback.owner != PlaybackOwner.LOCAL) return playback.isPlaying
        return playbackIntent.canPlay &&
            (playback.isPlaying || (playback.currentAudio != null && playback.isBuffering))
    }

    fun captureLocalEvent(): Long? = state.value.takeIf { it.owner == PlaybackOwner.LOCAL }?.localGeneration

    /**
     * Captures the local playback generation for an incoming native engine event.
     * Promotes `UNKNOWN -> LOCAL` so early native playback events on startup or
     * right after login are never silently dropped, while still rejecting events
     * whenever a REMOTE Connect device owns playback.
     */
    fun ensureLocalEvent(): Long? {
        val current = _state.value
        if (current.owner == PlaybackOwner.LOCAL) return current.localGeneration
        if (current.owner == PlaybackOwner.REMOTE) return null
        var gen = 0L
        _state.update { old ->
            if (old.owner == PlaybackOwner.REMOTE) return@update old
            if (old.owner == PlaybackOwner.LOCAL) {
                gen = old.localGeneration
                old
            } else {
                gen = localGeneration.incrementAndGet()
                old.copy(
                    owner = PlaybackOwner.LOCAL,
                    isActiveDevice = true,
                    localGeneration = gen,
                )
            }
        }
        return if (gen != 0L) gen else null
    }

    fun acceptsLocalEvent(generation: Long?): Boolean = generation != null && captureLocalEvent() == generation

    /** Native decoder setters must never mutate another device's presentation. */
    private inline fun updateLocal(transform: (PlaybackState) -> PlaybackState) {
        _state.update { if (it.owner == PlaybackOwner.LOCAL) transform(it) else it }
    }

    fun connectUnavailable() {
        _state.update { PlaybackState() }
        _position.value = Duration.ZERO
    }

    /**
     * Hydrates the UI immediately on cold app launch with the last played item and exact
     * timestamp so Frame 1 shows the exact track and pressing Play starts instantaneously.
     */
    fun restorePersisted(
        audio: PlayableAudio,
        positionMs: Long,
        shuffle: Boolean,
        repeatMode: RepeatMode,
        playbackSpeed: Float,
    ) {
        val now = System.currentTimeMillis()
        val pos = positionMs.coerceAtLeast(0L).toDuration(DurationUnit.MILLISECONDS)
        val dur = audio.duration.coerceAtLeast(0L).toDuration(DurationUnit.MILLISECONDS)
        _state.update { old ->
            // Never overwrite an already-live local or remote playback session.
            if (old.currentAudio != null && (old.isPlaying || old.owner == PlaybackOwner.REMOTE)) {
                return@update old
            }
            PlaybackState(
                owner = PlaybackOwner.LOCAL,
                localGeneration = if (old.owner == PlaybackOwner.LOCAL && old.localGeneration > 0) {
                    old.localGeneration
                } else {
                    localGeneration.incrementAndGet()
                },
                state = PlayState.READY,
                currentAudio = audio,
                position = PositionInfo(active = pos, duration = dur, lastSync = now),
                playbackSpeed = playbackSpeed,
                repeatMode = repeatMode,
                shuffleEnabled = shuffle,
                isPlaying = false,
                isBuffering = false,
                isActiveDevice = true,
            )
        }
        _position.value = pos
    }

    fun applyConnectPlayback(snapshot: ConnectPlayback) {
        val previousUri = _state.value.currentAudio?.uri
        if (snapshot.uri.isNotBlank() && previousUri != snapshot.uri) restorePlayer()

        if (snapshot.isLocal) {
            _state.update { old ->
                // Decoder metadata wins; an unresolved snapshot placeholder must still advance
                // when a track selected during a handoff reaches the local player.
                val sameTrack = old.owner == PlaybackOwner.LOCAL &&
                    old.currentAudio?.uri == snapshot.uri
                if (sameTrack) {
                    if (!snapshot.buffering && snapshot.sampledAtMs >= lastBufferEventAtMs) {
                        old.copy(isBuffering = false, state = PlayState.READY)
                    } else old
                } else if (old.owner == PlaybackOwner.LOCAL && old.currentAudio?.let {
                    !it.isMetadataPlaceholder()
                } == true) old else PlaybackState(
                    owner = PlaybackOwner.LOCAL, isActiveDevice = true,
                    localGeneration = if (old.owner == PlaybackOwner.LOCAL) old.localGeneration else localGeneration.incrementAndGet(),
                    currentAudio = placeholder(snapshot),
                    isPlaying = snapshot.playing && playbackIntent.canPlay,
                    isBuffering = snapshot.buffering,
                    state = if (snapshot.buffering) PlayState.BUFFERING else PlayState.READY,
                    position = PositionInfo(snapshot.positionMs.toDuration(DurationUnit.MILLISECONDS),
                        snapshot.durationMs.toDuration(DurationUnit.MILLISECONDS), snapshot.sampledAtMs),
                    shuffleEnabled = snapshot.shuffle,
                    repeatMode = RepeatMode.fromSettings(snapshot.repeatContext, snapshot.repeatTrack),
                )
            }
            return
        }
        if (!snapshot.isRemote) {
            // Keep local playback / persisted resume state intact when Connect is inactive or offline.
            if (_state.value.owner == PlaybackOwner.REMOTE) {
                connectUnavailable()
            }
            return
        }
        _state.update { old ->
            val audio = old.currentAudio?.takeIf {
                old.remoteTarget?.metadataScope() == snapshot.target.metadataScope() && it.uri == snapshot.uri
            } ?: placeholder(snapshot)
            PlaybackState(
                owner = PlaybackOwner.REMOTE, remoteTarget = snapshot.target, deviceName = app.musique.core.connect.MusiqueDevices.displayName(snapshot.deviceName),
                currentAudio = audio, isPlaying = snapshot.playing, isBuffering = snapshot.buffering,
                state = if (snapshot.buffering) PlayState.BUFFERING else PlayState.READY,
                position = app.musique.playback.model.PositionInfo(
                    snapshot.positionMs.toDuration(DurationUnit.MILLISECONDS),
                    snapshot.durationMs.toDuration(DurationUnit.MILLISECONDS), snapshot.sampledAtMs),
                playbackSpeed = snapshot.speed.toFloat(), volume = snapshot.volume ?: 0,
                remoteContextUri = snapshot.contextUri.takeIf { it.isNotBlank() },
                shuffleEnabled = snapshot.shuffle,
                repeatMode = RepeatMode.fromSettings(snapshot.repeatContext, snapshot.repeatTrack),
            )
        }
        _position.value = snapshot.positionMs.toDuration(DurationUnit.MILLISECONDS)
    }

    private fun placeholder(snapshot: ConnectPlayback): PlayableAudio? = snapshot.uri.takeIf { it.isNotBlank() }?.let { uri ->
        PlayableAudio(id = uri.substringAfterLast(':'), uri = uri, name = uri,
            covers = emptyList(), duration = snapshot.durationMs)
    }

    fun setRemoteAudio(target: ConnectTarget, audio: PlayableAudio) {
        _state.update { if (it.owner == PlaybackOwner.REMOTE && it.remoteTarget == target
            && it.currentAudio?.uri == audio.uri) it.copy(currentAudio = audio) else it }
    }

    fun setLocalSnapshotAudio(uri: String, audio: PlayableAudio) {
        if (audio.uri != uri) return
        updateLocal { current ->
            if (current.currentAudio?.uri.let { it == null || it == uri }) current.copy(currentAudio = audio)
            else current
        }
    }

    /** Position events carry metadata too, including when TrackChanged arrived during a handoff. */
    fun needsLocalMetadata(uri: String): Boolean {
        val current = state.value
        return current.owner == PlaybackOwner.LOCAL &&
            (current.currentAudio?.uri != uri || current.currentAudio.isMetadataPlaceholder())
    }

    private fun PlayableAudio?.isMetadataPlaceholder(): Boolean = this == null ||
        (sourceTrack == null && sourceEpisode == null)

    fun setQueue(queue: List<PlayableAudio>, startIndex: Int = 0) {
        val currentAudio = queue.getOrNull(startIndex)
        updateLocal {
            it.copy(
                queue = queue,
                queueIndex = startIndex,
                currentAudio = currentAudio,
                position = PositionInfo.EMPTY.copy(
                    lastSync = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun play() {
        setPlaying(true)
    }

    suspend fun pause() {
        mutex.withLock {
            updateLocal { cur -> cur.copy(
                isPlaying = false,
                position = cur.position.copy(
                    active = computePosition(cur),
                    lastSync = System.currentTimeMillis()
                )
            ) }
        }
    }

    suspend fun setRepeatMode(mode: RepeatMode) {
        mutex.withLock {
            updateLocal { it.copy(repeatMode = mode) }
        }
    }

    fun setShuffleEnabled(enabled: Boolean) {
        updateLocal { it.copy(shuffleEnabled = enabled) }
    }

    suspend fun seekTo(ms: Duration, sampledAtMs: Long = System.currentTimeMillis()) {
        mutex.withLock {
            updateLocal { it.copy(
                position = it.position.copy(
                    active = ms,
                    lastSync = sampledAtMs
                )
            ) }
        }
    }

    /** Non-suspending optimistic seek update for Media3 notification / HyperIsland scrubbing. */
    fun seekImmediate(positionMs: Long, sampledAtMs: Long = System.currentTimeMillis()) {
        val clamped = positionMs.coerceAtLeast(0L).toDuration(DurationUnit.MILLISECONDS)
        updateLocal { cur ->
            val dur = cur.position.duration.takeIf { it > Duration.ZERO }
                ?: cur.currentAudio?.duration?.takeIf { it > 0 }?.toDuration(DurationUnit.MILLISECONDS)
            val target = if (dur != null) clamped.coerceIn(Duration.ZERO, dur) else clamped
            cur.copy(
                position = cur.position.copy(
                    active = target,
                    lastSync = sampledAtMs,
                )
            )
        }
        _position.value = clamped
    }

    suspend fun setState(state: PlayState) {
        mutex.withLock {
            updateLocal { it.copy(
                state = state
            ) }
        }
    }

    fun setAudio(audio: PlayableAudio?) {
        updateLocal { current ->
            if (current.currentAudio == audio) current
            else current.copy(
                currentAudio = audio,
                position = current.position.copy(
                    active = if (current.currentAudio?.uri == audio?.uri) current.position.active else Duration.ZERO,
                    duration = (audio?.duration ?: 0L).toDuration(DurationUnit.MILLISECONDS),
                    lastSync = if (current.currentAudio?.uri == audio?.uri) current.position.lastSync else System.currentTimeMillis(),
                ),
            )
        }
    }

    /** Publish the clock and item together, even if the metadata request is still in flight. */
    fun setLocalPosition(uri: String, positionMs: Long, sampledAtMs: Long, metadata: PlayableAudio?) {
        updateLocal { current ->
            val audio = metadata?.takeIf { it.uri == uri }
                ?: current.currentAudio?.takeIf { it.uri == uri }
                ?: PlayableAudio(id = uri.substringAfterLast(':'), uri = uri, name = uri, covers = emptyList())
            current.copy(
                currentAudio = audio,
                position = PositionInfo(
                    positionMs.coerceAtLeast(0L).toDuration(DurationUnit.MILLISECONDS),
                    audio.duration.toDuration(DurationUnit.MILLISECONDS),
                    sampledAtMs,
                ),
            )
        }
    }

    suspend fun setPlaying(playing: Boolean) {
        mutex.withLock {
            val effectivePlaying = playing && playbackIntent.canPlay
            updateLocal { cur -> cur.copy(
                isPlaying = effectivePlaying,
                position = if (cur.isPlaying != effectivePlaying) {
                    cur.position.copy(
                        active = estimatePosition(cur),
                        lastSync = System.currentTimeMillis(),
                    )
                } else cur.position,
            ) }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        updateLocal { it.copy(playbackSpeed = speed) }
    }

    fun setBuffering(buffering: Boolean) {
        lastBufferEventAtMs = System.currentTimeMillis()
        updateLocal { current ->
            current.copy(
                isBuffering = buffering,
                position = if (current.isBuffering == buffering) current.position else current.position.copy(
                    active = estimatePosition(current),
                    lastSync = lastBufferEventAtMs,
                ),
                state = when {
                    buffering -> PlayState.BUFFERING
                    current.state == PlayState.BUFFERING -> PlayState.READY
                    else -> current.state
                },
            )
        }
    }


    fun setActiveDevice(active: Boolean) {
        _state.update {
            if (active && it.owner != PlaybackOwner.LOCAL) PlaybackState(owner = PlaybackOwner.LOCAL,
                isActiveDevice = true, localGeneration = localGeneration.incrementAndGet())
            else if (active) it.copy(isActiveDevice = true)
            else if (it.owner == PlaybackOwner.LOCAL) PlaybackState()
            else it
        }
    }

    fun setVolume(volume: Int) {
        updateLocal { it.copy(volume = volume) }
    }

    fun setSpeed(speed: Float) {
        updateLocal { it.copy(playbackSpeed = speed) }
    }

    fun reset() {
        _state.update { PlaybackState() }
    }

    private fun computePosition(cur: PlaybackState): Duration {
        if (!cur.isPlaying || cur.isBuffering) return cur.position.active
        val elapsed = System.currentTimeMillis() - cur.position.lastSync

        // multiply by playbackSpeed
        val scaled = (elapsed * cur.playbackSpeed).toLong()
        val position = cur.position.active.plus(scaled.toDuration(DurationUnit.MILLISECONDS))
        val duration = cur.position.duration.takeIf { it > Duration.ZERO }
            ?: cur.currentAudio?.duration?.takeIf { it > 0 }?.toDuration(DurationUnit.MILLISECONDS)
        return if (duration != null) position.coerceIn(Duration.ZERO, duration) else position
    }

    // Non suspending getter for UI
    fun estimatePosition(): Duration = estimatePosition(_state.value)

    private fun estimatePosition(state: PlaybackState): Duration {
        if (state.owner == PlaybackOwner.LOCAL && state.isPlaying && !state.isBuffering) {
            heardPosition?.invoke()?.let { heard ->
                val duration = state.position.duration.takeIf { it > Duration.ZERO }
                    ?: state.currentAudio?.duration?.takeIf { it > 0 }?.toDuration(DurationUnit.MILLISECONDS)
                val d = heard.toDuration(DurationUnit.MILLISECONDS)
                return if (duration != null) d.coerceIn(Duration.ZERO, duration) else d
            }
        }
        return computePosition(state)
    }

    fun updatePosition(positionMs: Long) {
        if (!localPlaybackAllowed) return
        _position.value = positionMs.toDuration(DurationUnit.MILLISECONDS)
    }
}
