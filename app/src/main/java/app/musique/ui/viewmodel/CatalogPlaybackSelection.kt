package app.musique.ui.viewmodel

import app.musique.core.spirc.SpircWrapper
import app.musique.data.repository.CollectionSessionState
import app.musique.playback.PlaybackStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Hold the latest catalog tap while Connect is starting. */
internal class CatalogPlaybackSelection(
    private val scope: CoroutineScope,
    private val spirc: SpircWrapper,
    private val playback: PlaybackStateHolder,
    private val sessions: CollectionSessionState,
) {
    private var pending: Job? = null

    fun submit(accountId: String?, load: () -> Unit) {
        pending?.cancel()
        if (spirc.usesOfflinePlayback || (accountId != null && ready(accountId))) {
            load()
            return
        }
        if (accountId == null) return

        val intent = playback.playbackIntent.state.value.generation
        pending = scope.launch {
            val settled = withTimeoutOrNull(10_000) {
                combine(spirc.isUsableFlow, spirc.connectPlayback.snapshot, sessions.current) { usable, snapshot, lease ->
                    val session = lease?.session
                    session != null && (session.accountId != accountId || (usable && snapshot?.target?.session == session))
                }.first { it }
            }
            if (settled == true && ready(accountId) && playback.playbackIntent.state.value.generation == intent) {
                load()
            }
        }
    }

    private fun ready(accountId: String): Boolean {
        val session = sessions.current.value?.session ?: return false
        return session.accountId == accountId && spirc.isUsable && spirc.connectPlayback.snapshot.value?.target?.session == session
    }
}
