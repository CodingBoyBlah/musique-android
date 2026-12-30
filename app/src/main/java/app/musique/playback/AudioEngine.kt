package app.musique.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import app.musique.playback.callbacks.PlayerEventCallback
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max

private const val TAG = "AudioEngine"

/**
 * Output buffer length. The old 1024 frame (~23 ms) buffer underran whenever the decoder thread was
 * descheduled for a moment (UI work, GC, a slow read), which is the crackle and stutter people hear.
 * ExoPlayer keeps about 250 ms; this is enough headroom without making pause feel late.
 */
private const val OUTPUT_BUFFER_MS = 120

/**
 * PCM that arrives while output is paused is kept, never dropped. librespot keeps decoding for a
 * moment after a pause (its Pause command is queued behind Connect), and dropping those frames made
 * the decoder run ahead with nothing playing: resume jumped forward, sometimes into the next song.
 */
private const val HOLDOVER_MS = 10_000

enum class PcmFormat {
    S16,
}

/**
 * Plays the received PCM audio using modern AudioAttributes/AudioFormat API.
 */
@UnstableApi
class AudioEngine(
    val context: Context,
    eventCallback: PlayerEventCallback,
    private val stateHolder: PlaybackStateHolder,
) {
    @Volatile
    private var audioTrack: AudioTrack? = null
    private var currentSampleRate = -1
    private var currentChannels = -1
    private var currentFormat: PcmFormat? = null

    @Volatile
    private var outputPaused = false
    @Volatile
    private var outputVolume = 1f

    private val pcmBuffer = ByteBuffer.allocateDirect(4 * 8192)

    private val sonic = SonicAudioProcessor()
    private var sonicSampleRate = -1
    private var sonicChannels = -1
    private var sonicCommittedSpeed = 1f

    private val writeLock = ReentrantLock()
    private val outputResumed = writeLock.newCondition()

    /** Audio decoded while paused, written ahead of new frames on resume. */
    private var holdover = ByteArray(0)
    @Volatile private var holdoverLen = 0

    /** Set by seek/skip/load so stale audio still buffered for the old position is thrown away. */
    @Volatile
    private var discardRequested = false

    @Volatile
    private var released = false

    /*
     * Audio clock for lyrics and the scrubber. librespot reports the decoder position every few
     * seconds; at each report we pin "track time" to the AudioTrack's playback head, then advance it
     * by the frames the track actually plays. That follows start latency, underruns and pauses
     * exactly, which the old wall-clock extrapolation could not.
     */
    @Volatile
    private var anchorTrackMs = 0L
    @Volatile
    private var anchorHead = 0L
    @Volatile
    private var anchorValid = false
    private val timestampLock = Any()
    private val audioTimestamp = android.media.AudioTimestamp()
    @Volatile
    private var cachedLatencyTrack: AudioTrack? = null
    @Volatile
    private var cachedLatencyFrames = 0L
    @Volatile
    private var cachedLatencyAtNs = 0L

    /** Frames handed to the current AudioTrack since it was created or last flushed. */
    @Volatile
    private var framesWritten = 0L
    private var frameBytes = 4

    /** The decoder thread is native and starts at normal priority; promote it once. */
    private val promotedThread = ThreadLocal.withInitial { false }

    init {
        // Registers this class as the PCM callback.
        // Rust stores the GlobalRef and calls the onPcm method
        registerPcmCallback(this, pcmBuffer)

        // Registers callbacks to handle librespot events
        registerPlayerEventListener(eventCallback)
    }

    private fun ensureAudioTrack(sampleRate: Int, channels: Int, format: PcmFormat): Boolean {
        writeLock.withLock {
            val existing = audioTrack
            val sameFormat = sampleRate == currentSampleRate
                && channels == currentChannels
                && format == currentFormat
            if (existing != null && sameFormat
                && existing.state == AudioTrack.STATE_INITIALIZED
            ) {
                if (!outputPaused && existing.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    existing.play()
                    if (outputPaused) existing.pause()
                }
                return true
            }

            if (sameFormat) releaseOutputTrackLocked() else releaseAudioTrack()

            val channelMask = when (channels) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                2 -> AudioFormat.CHANNEL_OUT_STEREO
                else -> {
                    // fallback to stereo for unknown channel counts
                    Log.w(TAG, "Unsupported channel count $channels, falling back to stereo")
                    AudioFormat.CHANNEL_OUT_STEREO
                }
            }

            val encoding = when (format) {
                PcmFormat.S16 -> AudioFormat.ENCODING_PCM_16BIT
            }

            val minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
            if (minBufferSize <= 0) {
                Log.e(TAG, "Invalid min buffer size: $minBufferSize")
                return false
            }

            val bytesPerSample = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                else -> 2
            }
            val frameSize = bytesPerSample * max(1, channels)
            val bufferSize = max(minBufferSize * 2, frameSize * sampleRate / 1000 * OUTPUT_BUFFER_MS)

            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()

                val formatBuilder = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(encoding)
                    .setChannelMask(channelMask)
                    .build()

                val newTrack = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(formatBuilder)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    // One session for the app, so the equalizer stays attached across tracks.
                    .setSessionId(AudioSession.id(context))
                    .build()

                if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
                    Log.e(TAG, "Failed to initialize AudioTrack: state=${newTrack.state}")
                    newTrack.release()
                    return false
                }

                newTrack.setVolume(outputVolume)
                audioTrack = newTrack
                if (!outputPaused) {
                    newTrack.play()
                    if (outputPaused) newTrack.pause()
                }
                anchorValid = false
                framesWritten = 0L
                frameBytes = frameSize
                currentSampleRate = sampleRate
                currentChannels = channels
                currentFormat = format

                Log.d(
                    TAG,
                    "AudioTrack created: sampleRate=$sampleRate, channels=$channels, encoding=$encoding, buffer=$bufferSize"
                )
                return true
            } catch (t: Throwable) {
                releaseOutputTrackLocked()
                Log.e(TAG, "Exception while creating AudioTrack", t)
                return false
            }
        }
    }

    fun releaseAudioTrack() {
        writeLock.withLock {
            resetSonic()
            holdoverLen = 0
            releaseOutputTrackLocked()
            currentSampleRate = -1
            currentChannels = -1
            currentFormat = null
        }
    }

    /** Release the hardware track while keeping unwritten PCM and processor state. */
    private fun releaseOutputTrackLocked() {
        val track = audioTrack ?: return
        audioTrack = null
        anchorValid = false
        framesWritten = 0L
        try {
            if (track.playState != AudioTrack.PLAYSTATE_STOPPED) track.stop()
        } catch (ignored: Exception) {
        } finally {
            try {
                track.release()
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * Releases native resources — frees JNI GlobalRefs for PCM callback
     * and player event listener.
     */
    fun releaseNative() {
        released = true
        wakeWriter()
        unregisterPcmCallback()
        unregisterPlayerEventListener()
    }

    fun pause() {
        outputPaused = true
        // Pausing interrupts a blocking write (its unwritten tail goes to the holdover). The track is
        // NOT flushed: what it already holds plays first on resume, so nothing is skipped.
        try {
            audioTrack?.pause()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "pause() failed", e)
        }
    }

    fun resume() {
        if (!wantsOutput()) return
        val wasPaused = outputPaused
        outputPaused = false
        val track = audioTrack
        if (track != null && track.state == AudioTrack.STATE_INITIALIZED &&
            track.playState == AudioTrack.PLAYSTATE_PAUSED
        ) {
            try {
                track.play()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "resume() track.play() failed", e)
            }
        }
        if (wasPaused) {
            wakeWriter()
        }
    }

    /** Never make the main thread wait behind a blocking AudioTrack write. */
    private fun wakeWriter() {
        if (!writeLock.tryLock()) return
        try {
            outputResumed.signalAll()
        } finally {
            writeLock.unlock()
        }
    }

    /**
     * Throw away audio that is buffered for the old position. Called before a seek, skip or load;
     * applied by the decoder thread on its next frame so the caller never waits on a write.
     */
    fun discardPending() {
        discardRequested = true
        anchorValid = false
        wakeWriter()
    }

    private fun wantsOutput(): Boolean =
        stateHolder.localPlaybackAllowed && stateHolder.playbackIntent.canPlay

    /**
     * A late native event can pause output after the user already pressed play. If the user's intent
     * and the player state both say "playing", output follows them instead of staying silent.
     */
    private fun healPausedOutput() {
        if (outputPaused && wantsOutput() && stateHolder.state.value.isPlaying) {
            Log.w(TAG, "output was paused while playback is wanted; resuming output")
            outputPaused = false
        }
    }

    private fun applyDiscardLocked() {
        if (!discardRequested) return
        discardRequested = false
        holdoverLen = 0
        resetSonic()
        audioTrack?.let {
            try {
                it.pause()
                it.flush()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "discard failed", e)
            }
        }
        anchorValid = false
        framesWritten = 0L
    }

    /** Keeps [size] bytes from [src]; waits (never drops) while the holdover is full and paused. */
    private fun holdLocked(src: ByteBuffer, size: Int, sampleRate: Int, channels: Int) {
        val bytesPerSecond = sampleRate.toLong() * channels * 2
        if (bytesPerSecond <= 0) return
        val maxBytes = (bytesPerSecond * HOLDOVER_MS / 1000).toInt()
        // A paused AudioTrack no longer paces the decoder. Give each packet its normal
        // playout time, then return to the decoder so it can process its Pause command.
        // Otherwise it can decode seconds of music in the time Connect takes to reply.
        var remainingNs = size * 1_000_000_000L / bytesPerSecond
        while (remainingNs > 0 && outputPaused && !discardRequested && !released) {
            remainingNs = outputResumed.awaitNanos(remainingNs)
        }
        while (outputPaused && !discardRequested && !released && holdoverLen + size > maxBytes) {
            outputResumed.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            healPausedOutput()
        }
        if (discardRequested || released) return
        if (holdoverLen + size > holdover.size) {
            holdover = holdover.copyOf(maxOf(holdoverLen + size, minOf(maxBytes, holdover.size * 2 + size)))
        }
        src.get(holdover, holdoverLen, size)
        holdoverLen += size
    }

    /** Writes the holdover before any newer PCM. Interrupted tails stay at the front. */
    private fun drainHoldoverLocked() {
        var offset = 0
        while (offset < holdoverLen) {
            if (outputPaused || discardRequested || released) break
            val written = writeWithTrackRecovery { track ->
                val chunk = minOf(holdoverLen - offset, currentSampleRate / 50 * frameBytes)
                track.write(holdover, offset, chunk, AudioTrack.WRITE_BLOCKING)
            }
            if (written < 0 && !outputPaused) {
                // The output stayed broken after a rebuild: drop the stale holdover rather than
                // wedging every later chunk behind it (silent "playing").
                Log.w("PlaybackTrace", "reason=holdover_dropped origin=audio_output code=$written")
                offset = holdoverLen
                break
            }
            if (written <= 0) break
            offset += written
        }
        if (offset > 0) {
            System.arraycopy(holdover, offset, holdover, 0, holdoverLen - offset)
            holdoverLen -= offset
        }
    }

    private fun resetSonic() {
        sonic.reset()
        sonicSampleRate = -1
        sonicChannels = -1
        sonicCommittedSpeed = 1f
    }

    fun setVolume(volume: Float) {
        outputVolume = volume.coerceIn(0.0f, AudioTrack.getMaxVolume())
        audioTrack?.setVolume(outputVolume)
    }

    fun flush() {
        writeLock.withLock {
            holdoverLen = 0
            drainSonic()
            audioTrack?.let {
                try {
                    it.flush()
                    anchorValid = false
                    framesWritten = 0L
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "flush() failed", e)
                }
            }
        }
    }

    /**
     * Marks this class as the one to receive onPcm data
     */
    private external fun registerPcmCallback(callbackPtr: AudioEngine?, buffer: ByteBuffer)

    /**
     * Called from rust trampoline when the PCMBuffer is filled with PCM.
     */
    fun onPcmReady(size: Int, sampleRate: Int, channels: Int) {
        if (!promotedThread.get()!!) {
            promotedThread.set(true)
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            } catch (e: Exception) {
                Log.w(TAG, "could not raise the decoder thread priority", e)
            }
        }
        writeLock.withLock {
            // Another device owns playback: the local decoder output is not ours to play.
            if (!stateHolder.localPlaybackAllowed) return
            applyDiscardLocked()
            healPausedOutput()
            pcmBuffer.order(ByteOrder.nativeOrder())

            val cap = pcmBuffer.capacity()
            if (size > cap) {
                Log.w(TAG, "pcm size $size > buffer capacity $cap; dropping frame")
                return
            }

            pcmBuffer.position(0)
            pcmBuffer.limit(size)

            try {
                if (!ensureAudioTrack(sampleRate, channels, PcmFormat.S16)) {
                    Log.w(TAG, "ensureAudioTrack failed - dropping frame")
                    return
                }

                if (holdoverLen > 0) drainHoldoverLocked()
                if (discardRequested || released) return

                val speed = stateHolder.state.value.playbackSpeed.coerceAtLeast(0.1f)
                if (speed == 1f) {
                    writeToTrack(pcmBuffer, size)
                } else {
                    prepareSonic(sampleRate, channels, speed)
                    sonic.queueInput(pcmBuffer)
                    drainSonicOutput()
                }
            } catch (ise: IllegalStateException) {
                Log.e(TAG, "AudioTrack write failed", ise)
            } finally {
                pcmBuffer.position(0)
                pcmBuffer.limit(pcmBuffer.capacity())
            }
        }
    }

    private fun prepareSonic(sampleRate: Int, channels: Int, speed: Float) {
        val formatChanged = sampleRate != sonicSampleRate || channels != sonicChannels
        val speedChanged = speed != sonicCommittedSpeed
        if (!formatChanged && !speedChanged) return

        drainSonic()

        if (formatChanged) {
            try {
                sonic.reset()
                val inputFormat = AudioProcessor.AudioFormat(
                    sampleRate, channels, C.ENCODING_PCM_16BIT
                )
                sonic.configure(inputFormat)
                sonicSampleRate = sampleRate
                sonicChannels = channels
            } catch (e: AudioProcessor.UnhandledAudioFormatException) {
                Log.e(TAG, "Sonic configure failed", e)
                sonicSampleRate = -1
                sonicChannels = -1
                sonicCommittedSpeed = 1f
                return
            }
        }

        sonic.setSpeed(speed)
        sonicCommittedSpeed = speed
        sonic.flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    private fun drainSonicOutput() {
        var output = sonic.getOutput()
        while (output.hasRemaining()) {
            writeToTrack(output, output.remaining())
            output = sonic.getOutput()
        }
    }

    private fun drainSonic() {
        if (sonicSampleRate < 0) return
        sonic.queueEndOfStream()
        if (audioTrack != null) drainSonicOutput()
        sonic.flush(AudioProcessor.StreamMetadata.DEFAULT)
        sonicCommittedSpeed = 1f
    }

    private inline fun writeWithTrackRecovery(write: (AudioTrack) -> Int): Int {
        val format = currentFormat ?: return AudioTrack.ERROR_INVALID_OPERATION
        val initialTrack = audioTrack ?: return AudioTrack.ERROR_INVALID_OPERATION
        val written = write(initialTrack)
        if (written >= 0) {
            framesWritten += written / frameBytes
            return written
        }
        if (outputPaused && written == AudioTrack.ERROR_INVALID_OPERATION) return 0

        releaseOutputTrackLocked()
        val retry = if (!outputPaused && !released && !discardRequested && wantsOutput()
            && ensureAudioTrack(currentSampleRate, currentChannels, format)
        ) {
            audioTrack?.takeUnless { outputPaused }?.let(write)
        } else null
        Log.w("PlaybackTrace", "reason=audio_track_write_error origin=audio_output code=$written retry=$retry")
        if (retry != null && retry >= 0) {
            framesWritten += retry / frameBytes
            return retry
        }
        if (retry != null && !(outputPaused && retry == AudioTrack.ERROR_INVALID_OPERATION)) {
            releaseOutputTrackLocked()
        }
        return if (outputPaused) 0 else written
    }

    private fun writeToTrack(buffer: ByteBuffer, size: Int) {
        var remaining = size
        while (remaining > 0 && !discardRequested && !released) {
            // A rapid pause/resume may interrupt a write and clear outputPaused before
            // it returns. Never put a newer frame ahead of the interrupted tail.
            if (outputPaused || holdoverLen > 0 || audioTrack?.playState == AudioTrack.PLAYSTATE_PAUSED) {
                holdLocked(buffer, remaining, currentSampleRate, currentChannels)
                return
            }
            val written = writeWithTrackRecovery { track -> track.write(buffer, remaining, AudioTrack.WRITE_BLOCKING) }
            if (written < 0) return
            if (written == 0) {
                holdLocked(buffer, remaining, currentSampleRate, currentChannels)
                return
            }
            remaining -= written
        }
    }

    /**
     * Audio already written but not yet heard. librespot reports the decoder's position, which runs
     * ahead of the speaker by this much, so callers subtract it to keep lyrics and progress in sync.
     */
    fun pendingOutputMs(): Long {
        val track = audioTrack ?: return 0L
        val rate = currentSampleRate.takeIf { it > 0 } ?: return 0L
        return try {
            val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            val held = holdoverLen.toLong() / frameBytes
            ((framesWritten - head + held) * 1000 / rate).coerceIn(0L, OUTPUT_BUFFER_MS * 3L + HOLDOVER_MS)
        } catch (e: IllegalStateException) {
            0L
        }
    }

    private fun headFrames(track: AudioTrack): Long =
        track.playbackHeadPosition.toLong() and 0xFFFFFFFFL

    /**
     * Frames the mixer has consumed but the listener has not heard yet (the HAL / Bluetooth path),
     * from AudioTrack's presentation timestamp. Cached for 500ms so UI position ticks do not spam
     * Binder IPC. Returns 0 when the device does not report one.
     */
    private fun outputLatencyFrames(track: AudioTrack, head: Long, rate: Int): Long {
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) return 0L
        val nowNs = System.nanoTime()
        if (cachedLatencyTrack === track && (nowNs - cachedLatencyAtNs) < 500_000_000L) {
            return cachedLatencyFrames
        }
        return synchronized(timestampLock) {
            val checkNs = System.nanoTime()
            if (cachedLatencyTrack === track && (checkNs - cachedLatencyAtNs) < 500_000_000L) {
                return@synchronized cachedLatencyFrames
            }
            val latency = try {
                if (!track.getTimestamp(audioTimestamp)) 0L else {
                    val elapsedNs = checkNs - audioTimestamp.nanoTime
                    val presented = audioTimestamp.framePosition + elapsedNs * rate / 1_000_000_000L
                    (head - presented).takeIf { it in 0..(rate / 2) } ?: 0L
                }
            } catch (e: Exception) {
                0L
            }
            cachedLatencyTrack = track
            cachedLatencyFrames = latency
            cachedLatencyAtNs = checkNs
            latency
        }
    }

    /**
     * Pins the audio clock to a librespot position report. [decoderPositionMs] is where the decoder
     * is, i.e. the end of what has been written to the track.
     */
    fun anchorPosition(decoderPositionMs: Long): Long {
        val track = audioTrack
        val rate = currentSampleRate
        if (discardRequested || track == null || rate <= 0) {
            anchorValid = false
            return decoderPositionMs
        }
        return try {
            val head = headFrames(track)
            val held = holdoverLen.toLong() / frameBytes
            val pendingMs = ((framesWritten + held - head).coerceAtLeast(0L)) * 1000 / rate
            val heard = (decoderPositionMs - pendingMs).coerceAtLeast(0L)
            anchorTrackMs = heard
            anchorHead = head
            anchorValid = true
            (heard - outputLatencyFrames(track, head, rate) * 1000 / rate).coerceAtLeast(0L)
        } catch (e: IllegalStateException) {
            anchorValid = false
            decoderPositionMs
        }
    }

    /** What the listener hears right now, or null when the clock is not pinned (fall back to wall time). */
    fun heardPositionMs(): Long? {
        if (!anchorValid) return null
        val track = audioTrack ?: return null
        val rate = currentSampleRate.takeIf { it > 0 } ?: return null
        return try {
            val head = headFrames(track)
            if (head < anchorHead) return null
            val ms = anchorTrackMs + (head - anchorHead) * 1000 / rate -
                outputLatencyFrames(track, head, rate) * 1000 / rate
            ms.coerceAtLeast(0L)
        } catch (e: IllegalStateException) {
            null
        }
    }

    /**
     * Registers PlayerEvent listener to FFI.
     * FFI stores the GlobalRef of the callback
     */
    external fun registerPlayerEventListener(callback: PlayerEventCallback);

    /**
     * Unregisters the PCM callback, freeing its JNI GlobalRef
     */
    private external fun unregisterPcmCallback()

    /**
     * Unregisters the player event listener, freeing its JNI GlobalRef
     */
    private external fun unregisterPlayerEventListener()
}
