package app.musique.core.downloads

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Download state for list rows (the green arrow), readable from any composable without a view
 * model. Mirrors [DownloadManager] once it starts.
 */
object DownloadIndicators {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _states = MutableStateFlow<Map<String, ItemDownloadState>>(emptyMap())

    /** Per song / episode: queued, downloading, downloaded or failed. Absent = not downloaded. */
    val states: StateFlow<Map<String, ItemDownloadState>> = _states.asStateFlow()

    internal fun bind(manager: DownloadManager) {
        scope.launch {
            combine(manager.downloaded, manager.pending) { downloaded, pending ->
                buildMap {
                    putAll(pending)
                    downloaded.forEach { put(it, ItemDownloadState.Downloaded) }
                }
            }.collect { _states.value = it }
        }
    }
}

/** Offline player events from native, for [OfflinePlayback]. */
internal object OfflineEvents {
    data class Event(val type: String, val uri: String)

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    fun emit(type: String, uri: String) {
        _events.tryEmit(Event(type, uri))
    }
}
