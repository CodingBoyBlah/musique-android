package app.musique.ui.viewmodel.bottomsheet

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.library.LibraryClient
import app.musique.core.library.PlaylistContents
import app.musique.core.model.Playlist
import app.musique.core.model.Track
import app.musique.data.repository.CollectionSessionState
import app.musique.data.repository.PlaylistEditor
import app.musique.ui.notifications.InAppNotificationController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject

@HiltViewModel
class AddToPlaylistViewModel @Inject constructor(
    private val editor: PlaylistEditor,
    private val library: LibraryClient,
    private val sessions: CollectionSessionState,
) : ViewModel() {
    private val contentsGate = Semaphore(4)

    val username = sessions.current.map { it?.session?.accountId.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    /** "Remove from Your Library", or "Delete playlist" for your own. */
    fun removeFromLibrary(playlist: Playlist, deleting: Boolean) {
        viewModelScope.launch {
            runCatching { editor.setInLibrary(playlist.id, false) }
                .onSuccess { toast(if (deleting) "Playlist deleted" else "Removed from Your Library") }
                .onFailure { toast(it.message ?: "Couldn't update Your Library") }
        }
    }

    /** Collected by each open sheet, including sheets opened while the session is connecting. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun playlistsFor(trackUris: Set<String>): Flow<PlaylistPickerState> = sessions.current.flatMapLatest { lease ->
        flow {
            emit(PlaylistPickerState())
            Log.d(TAG, "Opened playlist picker for ${trackUris.size} tracks, sessionReady=${lease != null}")
            if (lease == null) return@flow

            val account = lease.session.accountId
            val entries = try {
                library.editablePlaylists(account)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not load editable playlists", error)
                emit(PlaylistPickerState(loading = false, failed = true))
                return@flow
            }
            sessions.ensureCurrent(lease)
            val remote = entries.map { PlaylistUi(it.uri.substringAfterLast(':'), it.name, it.imageUrl) }
            val pending = editor.newLibraryPlaylists.value.values.filter { it.ownerUsername == account }
                .sortedByDescending { it.timestamp }
                .map { PlaylistUi(it.id, it.name, artworkUrl = null) }
            val playlists = (remote + pending).distinctBy { it.id }
            Log.d(TAG, "Loaded ${playlists.size} editable playlists (${pending.size} recently created)")
            var state = PlaylistPickerState(playlists, loading = false)
            emit(state)

            coroutineScope {
                val checks = playlists.map { playlist ->
                    async { checkContents(playlist.id, trackUris) }
                }
                checks.forEachIndexed { index, check ->
                    val contents = check.await()
                    sessions.ensureCurrent(lease)
                    val updated = state.playlists.toMutableList()
                    updated[index] = updated[index].copy(contents = contents, contentsFailed = contents == null)
                    state = state.copy(playlists = updated, failed = state.failed || contents == null)
                    emit(state)
                }
            }
        }
    }

    private suspend fun checkContents(playlistId: String, trackUris: Set<String>): PlaylistContents? = try {
        contentsGate.withPermit { library.playlistContents(playlistId, trackUris) }.also {
            Log.d(TAG, "Checked $playlistId: length=${it.length}, matched=${it.matchingUris.size}")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Could not check playlist $playlistId", error)
        null
    }

    /** Adds [tracks] (all of them, duplicates included) to the end of [playlist]. */
    fun addToPlaylist(tracks: List<Track>, playlist: Playlist, notify: Boolean = true) =
        addToPlaylist(tracks, PlaylistUi(playlist.id, playlist.attributes.name, artworkUrl = null), notify)

    fun addToPlaylist(tracks: List<Track>, playlist: PlaylistUi, notify: Boolean = true) {
        val uris = tracks.map { it.uri }
        viewModelScope.launch {
            runCatching { editor.addTracks(playlist.id, uris) }
                .onSuccess {
                    if (notify) toast("Added to ${playlist.name}")
                }
                .onFailure { toast(it.message ?: "Couldn't add to ${playlist.name}") }
        }
    }

    fun addTrackToPlaylist(track: Track, playlist: Playlist) {
        addToPlaylist(listOf(track), playlist)
    }

    fun removeFromPlaylist(tracks: List<Track>, playlist: Playlist, notify: Boolean = true) {
        val uris = tracks.map { it.uri }
        viewModelScope.launch {
            runCatching { editor.removeTracks(playlist.id, uris) }
                .onSuccess {
                    if (notify) toast("Removed from ${playlist.attributes.name}")
                }
                .onFailure { toast(it.message ?: "Couldn't remove from ${playlist.attributes.name}") }
        }
    }

    fun removeTrackFromPlaylist(track: Track, playlist: Playlist) {
        removeFromPlaylist(listOf(track), playlist)
    }

    /**
     * Applies the checkmarks of the single-song sheet: adds to newly ticked playlists, removes from
     * unticked ones, then one summary message like Spotify's "Saved to 2 playlists".
     */
    fun applySelection(track: Track, add: List<PlaylistUi>, remove: List<PlaylistUi>) {
        if (add.isEmpty() && remove.isEmpty()) return
        viewModelScope.launch {
            val uris = listOf(track.uri)
            var failure: Exception? = null
            suspend fun applyChange(change: suspend () -> Unit) {
                try {
                    change()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure = error
                }
            }
            add.forEach { applyChange { editor.addTracks(it.id, uris) } }
            remove.forEach { applyChange { editor.removeTracks(it.id, uris) } }
            val message = failure?.let { it.message ?: "Couldn't save playlist changes" } ?: when {
                remove.isEmpty() && add.size == 1 -> "Added to ${add.first().name}"
                remove.isEmpty() -> "Added to ${add.size} playlists"
                add.isEmpty() && remove.size == 1 -> "Removed from ${remove.first().name}"
                add.isEmpty() -> "Removed from ${remove.size} playlists"
                else -> "Saved changes to ${add.size + remove.size} playlists"
            }
            toast(message)
        }
    }

    private fun toast(message: String) {
        InAppNotificationController.show(message, durationMillis = 2000L)
    }

    data class PlaylistPickerState(
        val playlists: List<PlaylistUi> = emptyList(),
        val loading: Boolean = true,
        val failed: Boolean = false,
    )

    data class PlaylistUi(
        val id: String,
        val name: String,
        val artworkUrl: String?,
        val contents: PlaylistContents? = null,
        val contentsFailed: Boolean = false,
    )

    private companion object {
        const val TAG = "AddToPlaylist"
    }
}
