package app.musique.core.connect

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import app.musique.core.model.Device
import app.musique.core.spirc.Spirc

/**
 * Tells the automatic pauses that hit Musique on MIUI from a person's.
 *
 * MIUI lets one media session play at a time. The official Spotify app mirrors whatever plays on
 * the account in a session of its own, so whenever it wakes (at random) or Musique starts a song,
 * the two sessions trade places: system UI pauses Musique, or pauses the Spotify app, which then
 * sends Musique a Connect pause. The Connect half is dropped natively (librespot-connect,
 * `LOCAL_PEER`); this decides about the media session half.
 */
object SpotifyAppGuard {
    /** Right after playback starts or the song changes, both sessions are trading places. */
    private const val START_WINDOW_MS = 4_000L
    /** After the Spotify app on this phone stirs in Connect, its session flips soon after. */
    private const val PEER_WINDOW_MS = 8_000L
    /** A headset or Bluetooth button press, which always means it. */
    private const val MEDIA_BUTTON_WINDOW_MS = 1_500L

    @Volatile private var lastLocalStartAt = 0L
    /** MIUI keeps flipping the two sessions while the Spotify app is up: each ignored pause extends the cover. */
    @Volatile private var lastIgnoredAt = 0L
    @Volatile private var lastMediaButtonAt = 0L
    @Volatile private var peerId: String? = null

    fun onLocalStart() {
        lastLocalStartAt = SystemClock.elapsedRealtime()
    }

    fun onMediaButton() {
        lastMediaButtonAt = SystemClock.elapsedRealtime()
    }

    /** Why a pause through the media session is automatic, or null when a person asked for it. */
    fun automaticPauseReason(context: Context): String? {
        val now = SystemClock.elapsedRealtime()
        if (now - lastMediaButtonAt < MEDIA_BUTTON_WINDOW_MS) return null
        val reason = when {
            now - lastLocalStartAt < START_WINDOW_MS -> "playback just started"
            now - lastIgnoredAt < PEER_WINDOW_MS -> "still trading places with the Spotify app"
            runCatching { Spirc.localPeerActivityAt() }.getOrDefault(0L).let {
                it > 0 && System.currentTimeMillis() - it < PEER_WINDOW_MS
            } -> "the Spotify app on this phone just woke"
            context.getSystemService(PowerManager::class.java)?.isInteractive == false -> "the screen is off"
            else -> null
        }
        if (reason != null) lastIgnoredAt = now
        return reason
    }

    /** Lets the native player recognise the Spotify app on this phone by name as soon as it appears. */
    fun announcePhoneName(context: Context) {
        val marks = listOfNotNull(
            runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull(),
            // the name the Spotify app registers under on many phones ("Anshuman's Redmi 15")
            runCatching { Settings.Secure.getString(context.contentResolver, "bluetooth_name") }.getOrNull(),
            android.os.Build.MODEL,
        ).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        runCatching { Spirc.setLocalPhoneName(marks.joinToString(separator = "\n")) }
        android.util.Log.i("PlaybackTrace", "the Spotify app on this phone goes by one of $marks")
    }

    /**
     * Finds the official Spotify app on this phone in the device list - a smartphone named like
     * this phone ("Anshuman's Redmi 15") - and tells the native player to ignore its pauses.
     */
    fun updatePeer(context: Context, devices: List<Device>, localDeviceId: String?) {
        val phoneName = runCatching {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val id = devices.firstOrNull {
            it.id != null && it.id != localDeviceId && it.type == "Smartphone" && it.name.equals(phoneName, ignoreCase = true)
        }?.id ?: return
        if (id == peerId) return
        peerId = id
        runCatching { Spirc.setLocalPeer(id) }
        android.util.Log.i("PlaybackTrace", "the Spotify app on this phone is Connect device ${id.take(8)}")
    }
}
