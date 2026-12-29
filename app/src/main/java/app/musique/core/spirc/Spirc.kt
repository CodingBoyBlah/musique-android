package app.musique.core.spirc

import app.musique.playback.model.Bitrate
import app.musique.playback.model.getSpeed

interface SpircInitializationCallback {
    /**
     * Called when Spirc initializes
     */
    fun initialized()

    /**
     * Called when Spirc fails to initialize
     */
    fun failed()
}

interface SpircBufferCallback {
    /**
     * Called when spirc is buffering
     */
    fun started()

    /**
     * Called when spirc stops buffering
     */
    fun stopped()
}

interface SpircDeviceCallback {
    /**
     * Called when this device becomes the active playback device
     */
    fun becameActive()

    /**
     * Called when another device becomes the active playback device
     */
    fun becameInactive()

    /**
     * Called when the stream volume level is changed.
     * u16 volume
     */
    fun volumeChanged(volume: Int)
}

object Spirc {
    /** The Connect device id of the official Spotify app on this phone; its pauses are ignored while this device plays. */
    @JvmStatic
    external fun setLocalPeer(deviceId: String)

    /** This phone's own name, which the official Spotify app on it registers under in Connect. */
    @JvmStatic
    external fun setLocalPhoneName(name: String)

    /** When the official Spotify app on this phone last stirred in Connect (unix ms, 0 if never). */
    @JvmStatic
    external fun localPeerActivityAt(): Long

    /** Also applies to automatic native reconnects; manual transfers remain explicit. */
    @JvmStatic
    external fun setTransferPreferences(autoTransfer: Boolean, smartTransfer: Boolean)

    /**
     * Initializes the SpircRuntime
     * @param deviceName The device name shown in Spotify Connect (default "Musique")
     */
    @JvmStatic
    external fun initializeSpirc(
        callback: SpircInitializationCallback,
        gapless: Boolean,
        normalisation: Boolean,
        bitrateSpeed: Int = Bitrate.KBPS320.getSpeed(),
        crossfadeMillis: Int = 5_000,
        deviceName: String = "Musique"
    ): Boolean

    /**
     * Shuts down the SpircRuntime
     */
    @JvmStatic
    external fun shutdown()

    /**
     * Rebuilds the Connect runtime, applying the given playback settings.
     * @param reason short description used for logging
     * @param autoTransfer whether playback may be transferred back to this device
     * @return `true` if the restart was accepted
     */
    @JvmStatic
    external fun requestRestart(
        reason: String,
        gapless: Boolean,
        normalisation: Boolean,
        bitrateSpeed: Int = Bitrate.KBPS320.getSpeed(),
        crossfadeMillis: Int = 5_000,
        deviceName: String = "Musique",
        autoTransfer: Boolean = true,
    ): Boolean

    /**
     * Snapshot of the restart lifecycle, as `key=value` lines.
     *
     * Only safe to read once the library is loaded, and never throws: the native
     * side returns an empty string instead of aborting.
     *
     * @return the raw snapshot, or an empty string if unavailable
     */
    @JvmStatic
    external fun diagnostics(): String?

    /**
     * Unregisters the buffer callback, freeing its JNI GlobalRef
     */
    @JvmStatic
    external fun unregisterBufferCallback()

    /**
     * Unregisters the device callback, freeing its JNI GlobalRef
     */
    @JvmStatic
    external fun unregisterDeviceCallback()

    /**
     * Sets the buffer callback for spirc
     */
    @JvmStatic
    external fun bufferCallback(callback: SpircBufferCallback): Boolean

    /**
     * Sets the device callback for spirc to notify of active/inactive state changes
     */
    @JvmStatic
    external fun deviceCallback(callback: SpircDeviceCallback): Boolean

    /**
     * Loads a SpotifyURI
     * @param context valid form of URI, that will get loaded. Leave empty for liked tracks
     * @param playingTrackUri from which to start playing in this context. Leave empty for first/random
     * @return `true` if loaded successfully
     */
    @JvmStatic
    external fun load(context: String? = null, playingTrackUri: String? = null): Boolean

    @JvmStatic
    external fun localLoad(uri: String): Boolean

    /**
     * Loads the context URI and starts playing randomly within it
     */
    @JvmStatic
    external fun shuffleLoad(uri: String? = null): Boolean

    /**
     * Adds a SpotifyURI to queue
     * @param spotifyUri valid form of URI, that will get loaded
     * @return `true` if loaded successfully
     */
    @JvmStatic
    external fun addToQueue(spotifyUri: String?): Boolean

    /**
     * Loads context of given uris
     */
    @JvmStatic
    external fun setQueue(uris: Array<String>, playingTrackUri: String?): Boolean

    /**
     * Activates current Spirc session
     * @return `true` if success
     */
    @JvmStatic
    external fun activate(): Boolean

    /**
     * Transfers current Spirc session
     * @return `true` if success
     */
    @JvmStatic
    external fun transfer(): Boolean

    /**
     * Applies native automatic-transfer preferences and live Connect safety checks.
     * Blocks until checked; call off the main thread. A false result never activates us.
     * [forceSmart] also permits an explicit smart transfer when auto transfer is off.
     */
    @JvmStatic
    external fun automaticTransfer(forceSmart: Boolean = false): Boolean

    /**
     * Sets the volume for the current Spotify Connect session
     * @param volume 0-65535 (u16 range)
     * @return `true` if success
     */
    @JvmStatic
    external fun setVolume(volume: Int): Boolean

    /**
     * Seeks the current track to given position
     * @return `true` if success
     */
    @JvmStatic
    external fun seekTo(positionMs: Long): Boolean

    /**
     * Shuffles the playback
     * @return <code>true</code> if success
     */
    @JvmStatic
    external fun shuffle(enabled: Boolean): Boolean

    /**
     * Repeats the playback
     * @param repeat whether to even repeat
     * @param repeatTrack whether to repeat current track
     * @return <code>true</code> if success
     */
    @JvmStatic
    external fun repeat(repeat: Boolean, repeatTrack: Boolean): Boolean

    /**
     * Tells the player to start playing
     */
    @JvmStatic
    external fun playerPlay(): Boolean

    /**
     * Tells the player to pause playing
     */
    @JvmStatic
    external fun playerPause(): Boolean

    /** Retained across native rebuilds, including a pause requested while not ready. */
    @JvmStatic
    external fun setPlaybackPaused(paused: Boolean)

    /**
     * Tells the player to toggle play status
     */
    @JvmStatic
    external fun playerPlayPause(): Boolean

    /**
     * Tells the player to skip to the next track
     */
    @JvmStatic
    external fun playerNext(): Boolean

    /**
     * Tells the player to play the previous track, or return to the start of current track
     */
    @JvmStatic
    external fun playerPrevious(): Boolean

    /**
     * Gets the previous tracks from queue
     */
    @JvmStatic
    external fun previousTracks(): String

    /**
     * Gets the next tracks from queue
     */
    @JvmStatic
    external fun nextTracks(): String

    /**
     * Pre-arms [uri] at [positionMs] into the native 4-second playout ring while paused,
     * using `resume_cache` / offline downloads for instant (<15 ms) cold-start playback.
     */
    @JvmStatic
    external fun warmResume(uri: String, positionMs: Long)

    /**
     * Restores the persisted native queue on cold startup without network calls.
     */
    @JvmStatic
    external fun restoreQueue(
        contextUri: String,
        currentUri: String,
        prevJson: String,
        nextJson: String,
        shuffle: Boolean,
        repeatContext: Boolean,
        repeatTrack: Boolean,
    )

    /**
     * Plays an explicit ordered list of track/episode URIs directly inside the native queue.
     */
    @JvmStatic
    external fun loadInOrder(
        contextUri: String,
        tracks: Array<String>,
        startUri: String?,
        shuffle: Boolean,
        positionMs: Long,
        startPaused: Boolean,
    ): Boolean

    /**
     * Resets stale HTTP/AP/Connect connections immediately on Android network transitions.
     */
    @JvmStatic
    external fun onNetworkChanged()

    /**
     * Toggles the optional Spotify Connect device registration without affecting local playback.
     */
    @JvmStatic
    external fun setConnectEnabled(enabled: Boolean)

    /**
     * Applies playback settings live to the native engine without interrupting playback.
     */
    @JvmStatic
    external fun updateSettings(
        gapless: Boolean,
        normalisation: Boolean,
        bitrateSpeed: Int,
        crossfadeMillis: Int,
        deviceName: String,
        connectEnabled: Boolean,
    )

    /**
     * Exact heard position in milliseconds from the native output thread.
     */
    @JvmStatic
    external fun heardPositionMs(): Long

    /**
     * True once audio is pre-armed or active in the native 4-second playout ring.
     */
    @JvmStatic
    external fun isAudioPrepared(): Boolean
}
