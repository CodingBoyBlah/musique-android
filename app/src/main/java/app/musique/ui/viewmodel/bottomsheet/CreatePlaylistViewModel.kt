package app.musique.ui.viewmodel.bottomsheet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.PlaylistSaveException
import app.musique.data.repository.PlaylistEditor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CreatePlaylistViewModel @Inject constructor(
    private val editor: PlaylistEditor,
) : ViewModel() {

    data class SavedPlaylist(
        val id: String,
        val addedRequestedSongs: Boolean = true,
        val name: String = "",
        val isCollaborative: Boolean = false,
    )

    private val _result = Channel<Result<SavedPlaylist>>(Channel.BUFFERED)
    val result = _result.receiveAsFlow()
    private var pendingLibrarySave: Pair<String, String>? = null

    suspend fun nextPlaylistName(format: (Int) -> String): String {
        return format(editor.ownedLibraryPlaylistCount() + 1)
    }

    /** Creates the playlist at the top of the library, filled with [trackUris] when given. */
    fun createPlaylist(
        requestId: String,
        name: String,
        description: String?,
        isPublic: Boolean,
        isCollaborative: Boolean,
        trackUris: List<String> = emptyList(),
    ) {
        viewModelScope.launch {
            _result.send(
                runCatching {
                    val existingId = pendingLibrarySave?.takeIf { it.first == requestId }?.second
                    val id = editor.create(
                        name = name,
                        description = description.orEmpty(),
                        isPublic = isPublic && !isCollaborative,
                        collaborative = isCollaborative,
                        existingId = existingId,
                    )
                    val addedSongs = runCatching { editor.addTracks(id, trackUris); true }.getOrElse {
                        if (it is CancellationException) throw it
                        false
                    }
                    pendingLibrarySave = null
                    SavedPlaylist(
                        id = id,
                        addedRequestedSongs = addedSongs,
                        name = name,
                        isCollaborative = isCollaborative,
                    )
                }.onFailure { if (it is PlaylistSaveException) pendingLibrarySave = requestId to it.playlistId }
            )
        }
    }

    fun modifyPlaylist(
        playlistId: String,
        name: String,
        description: String?,
        isPublic: Boolean,
        isCollaborative: Boolean
    ) {
        viewModelScope.launch {
            _result.send(
                runCatching {
                    editor.updateDetails(
                        playlistId = playlistId,
                        name = name,
                        description = description.orEmpty(),
                        isPublic = isPublic && !isCollaborative,
                        collaborative = isCollaborative,
                    )
                    SavedPlaylist(
                        id = playlistId,
                        name = name,
                        isCollaborative = isCollaborative,
                    )
                }
            )
        }
    }
}
