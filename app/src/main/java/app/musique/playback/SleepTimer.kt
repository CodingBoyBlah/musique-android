package app.musique.playback

import android.util.Log
import app.musique.core.spirc.SpircWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** What the sleep timer waits for. */
sealed interface SleepTimerState {
    /** Pauses at [endsAtMs] (wall clock). */
    data class At(val endsAtMs: Long) : SleepTimerState

    /** Pauses when the current song ends. */
    data object EndOfTrack : SleepTimerState
}

/**
 * Spotify's sleep timer: pause after a while or at the end of the song, wherever the music plays
 * (this phone or the device it controls). Lives for the process, like the Spotify app's.
 */
@Singleton
class SleepTimer @Inject constructor(
    private val spirc: SpircWrapper,
    private val playbackStateHolder: PlaybackStateHolder,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private val _state = MutableStateFlow<SleepTimerState?>(null)
    val state: StateFlow<SleepTimerState?> = _state.asStateFlow()

    fun start(minutes: Int) {
        val endsAt = System.currentTimeMillis() + minutes * 60_000L
        arm(SleepTimerState.At(endsAt)) {
            delay(endsAt - System.currentTimeMillis())
        }
    }

    fun startEndOfTrack() {
        arm(SleepTimerState.EndOfTrack) {
            // The next song starting is the end of this one.
            playbackStateHolder.state.map { it.currentAudio?.uri }.distinctUntilChanged().drop(1).first()
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _state.value = null
    }

    private fun arm(state: SleepTimerState, waitFor: suspend () -> Unit) {
        job?.cancel()
        _state.value = state
        job = scope.launch {
            waitFor()
            Log.i("SleepTimer", "sleep timer ran out, pausing")
            spirc.playerPause()
            _state.value = null
            job = null
        }
    }
}
