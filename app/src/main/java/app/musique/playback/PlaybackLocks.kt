package app.musique.playback

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import app.musique.playback.model.PlaybackOwner
import app.musique.playback.model.PlaybackState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Keeps the CPU and Wi-Fi awake while this phone plays, like ExoPlayer's network wake mode and
 * the Spotify app. Without them a locked phone in a pocket can drop Wi-Fi into power save or
 * doze the decoder thread, and the next song never buffers: playback just stops.
 */
class PlaybackLocks(context: Context) {
    private enum class Demand { HOLD, RELEASE, GRACE }

    private val wakeLock: PowerManager.WakeLock? =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Musique:playback")
            ?.apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION")
    private val wifiLock: WifiManager.WifiLock? =
        (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createWifiLock(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "Musique:playback",
            )
            ?.apply { setReferenceCounted(false) }

    private var held = false

    suspend fun follow(holder: PlaybackStateHolder, rebuilding: StateFlow<PlaybackState?>) {
        combine(holder.state, holder.playbackIntent.state, rebuilding) { playback, intent, restore ->
            when {
                intent.userPaused || playback.owner == PlaybackOwner.REMOTE -> Demand.RELEASE
                restore != null -> Demand.HOLD
                playback.owner == PlaybackOwner.LOCAL &&
                    (playback.isPlaying || (playback.isBuffering && intent.canPlay)) -> Demand.HOLD
                else -> Demand.GRACE
            }
        }.distinctUntilChanged().collectLatest { demand ->
            if (demand == Demand.GRACE) delay(30_000)
            hold(demand == Demand.HOLD)
        }
    }

    @SuppressLint("WakelockTimeout") // The playback lifecycle releases both locks.
    fun hold(playing: Boolean) {
        if (playing == held) return
        held = playing
        try {
            if (playing) {
                wakeLock?.acquire()
                wifiLock?.acquire()
            } else {
                if (wakeLock?.isHeld == true) wakeLock.release()
                if (wifiLock?.isHeld == true) wifiLock.release()
            }
        } catch (error: RuntimeException) {
            Log.w("PlaybackLocks", "Cannot ${if (playing) "hold" else "release"} playback locks", error)
        }
    }
}
