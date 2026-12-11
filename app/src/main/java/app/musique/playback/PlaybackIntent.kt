package app.musique.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** User intent survives player/service recreation and is not inferred from native events. */
class PlaybackIntent {
    data class PauseState(
        val userPaused: Boolean = false,
        val focusPaused: Boolean = false,
        val generation: Long = 0,
        val focusResumePending: Boolean = false,
    ) {
        val canPlay: Boolean get() = !userPaused && !focusPaused
    }

    private val _state = MutableStateFlow(PauseState())
    val state = _state.asStateFlow()
    val canPlay: Boolean get() = _state.value.canPlay

    /** Monotonic ms of the last explicit Play, so a pause another device sends right after it can be told apart. */
    @Volatile
    var lastPlayByUserAt: Long = 0L
        private set

    @Synchronized
    fun playByUser() {
        lastPlayByUserAt = System.nanoTime() / 1_000_000 // monotonic, and plain JVM so unit tests run
        _state.value = PauseState(generation = _state.value.generation + 1)
    }

    @Synchronized
    fun pauseByUser() {
        _state.update { it.copy(userPaused = true, generation = it.generation + 1, focusResumePending = false) }
    }

    @Synchronized
    fun pauseForAudioFocus() {
        _state.update { it.copy(focusPaused = true, focusResumePending = false) }
    }

    /** Only an interrupted playback, never an explicit user pause, may auto-resume. */
    @Synchronized
    fun resumeAfterAudioFocus(deferResume: Boolean = false): Boolean {
        val previous = _state.value
        val resume = previous.focusPaused && !previous.userPaused
        _state.value = previous.copy(focusPaused = false, focusResumePending = previous.focusResumePending || (resume && deferResume))
        return resume
    }

    @Synchronized
    fun consumeFocusResume(): Boolean {
        val previous = _state.value
        if (!previous.focusResumePending) return false
        _state.value = previous.copy(focusResumePending = false)
        return previous.canPlay
    }

    @Synchronized
    fun clearAudioFocus() {
        _state.update { it.copy(focusPaused = false, focusResumePending = false) }
    }
}
