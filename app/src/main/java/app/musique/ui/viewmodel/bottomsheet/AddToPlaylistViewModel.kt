package app.musique.ui.viewmodel.bottomsheet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.SpClient
import app.musique.core.model.CoverSize
import app.musique.core.model.Playlist
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.data.dao.PlaylistDao
import app.musique.data.database.playlist.canModify
import app.musique.data.database.playlist.toDomain
import app.musique.data.metadata.Metadata
import app.musique.data.repository.PlaylistEditor
import app.musique.ui.notifications.InAppNotificationController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AddToPlaylistViewModel @Inject constructor(
    private val playlistDao: PlaylistDao,
    private val spClient: SpClient,
    private val metadata: Metadata,
    private val editor: PlaylistEditor,
) : ViewModel() {
    private val usernameFlow = flow {
        emit(spClient.username() ?: "no-username")
    }.flowOn(Dispatchers.IO).stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        ""
    )

    private val artworkCache = HashMap<String, String?>()

    /** Signed-in username, to tell your own playlists from followed ones. */
    val username = usernameFlow

    /** "Remove from Your Library", or "Delete playlist" for your own. */
    fun removeFromLibrary(playlist: Playlist, deleting: Boolean) {
        viewModelScope.launch {
            runCatching { editor.setInLibrary(playlist.id, false) }
                .onSuccess { toast(if (deleting) "Playlist deleted" else "Removed from Your Library") }
                .onFailure { toast(it.message ?: "Couldn't update Your Library") }
        }
    }

    /** Playlists you can add to, liked-library ones only, most recently changed first. */
    private val playlistsWithArtwork = combine(
        playlistDao.getPlaylistsWithItemsFlow(),
        usernameFlow,
        metadata.observeLikedPlaylistUris(),
        editor.newLibraryPlaylists,
    ) { playlists, username, libraryUris, newPlaylists ->
        val inLibrary = libraryUris.toSet() + newPlaylists.keys
        playlists
            .filter { it.canModify(username) && !it.playlist.isDeletedByOwner }
            .filter { inLibrary.isEmpty() || it.playlist.uri in inLibrary }
            .sortedByDescending { it.playlist.timestamp }
            .map { entity ->
                val playlist = entity.toDomain()
                val key = "${playlist.id}:${playlist.attributes.pictureId}:${playlist.contents.firstOrNull()?.id}"
                val artwork = artworkCache.getOrPut(key) { playlist.getCover(metadata, CoverSize.MEDIUM) }
                PlaylistUi(playlist = playlist, artworkUrl = artwork)
            }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            emptyList()
        )

    val ownedPlaylists = playlistsWithArtwork

    /** Adds [tracks] (all of them, duplicates included) to the end of [playlist]. */
    fun addToPlaylist(tracks: List<Track>, playlist: Playlist, notify: Boolean = true) {
        val uris = tracks.map { it.uri }
        viewModelScope.launch {
            runCatching { editor.addTracks(playlist.id, uris) }
                .onSuccess {
                    if (notify) toast("Added to ${playlist.attributes.name}")
                }
                .onFailure { toast(it.message ?: "Couldn't add to ${playlist.attributes.name}") }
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
    fun applySelection(track: Track, add: List<Playlist>, remove: List<Playlist>) {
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
                remove.isEmpty() && add.size == 1 -> "Added to ${add.first().attributes.name}"
                remove.isEmpty() -> "Added to ${add.size} playlists"
                add.isEmpty() && remove.size == 1 -> "Removed from ${remove.first().attributes.name}"
                add.isEmpty() -> "Removed from ${remove.size} playlists"
                else -> "Saved changes to ${add.size + remove.size} playlists"
            }
            toast(message)
        }
    }

    private fun toast(message: String) {
        InAppNotificationController.show(message, durationMillis = 2000L)
    }

    data class PlaylistUi(
        val playlist: Playlist,
        val artworkUrl: String?
    )
}
