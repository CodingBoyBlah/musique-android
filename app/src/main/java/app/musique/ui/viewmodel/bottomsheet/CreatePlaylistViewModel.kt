package app.musique.ui.viewmodel.bottomsheet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.data.repository.PlaylistEditor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CreatePlaylistViewModel @Inject constructor(
    private val editor: PlaylistEditor,
) : ViewModel() {

    private val _result = MutableSharedFlow<Result<String>>(extraBufferCapacity = 1)
    val result: SharedFlow<Result<String>> = _result

    /** Creates the playlist at the top of the library, filled with [trackUris] when given. */
    fun createPlaylist(
        name: String,
        description: String?,
        isPublic: Boolean,
        isCollaborative: Boolean,
        trackUris: List<String> = emptyList(),
    ) {
        viewModelScope.launch {
            _result.tryEmit(
                runCatching {
                    editor.create(
                        name = name,
                        description = description.orEmpty(),
                        isPublic = isPublic && !isCollaborative,
                        collaborative = isCollaborative,
                        trackUris = trackUris,
                    )
                }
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
            _result.tryEmit(
                runCatching {
                    editor.updateDetails(
                        playlistId = playlistId,
                        name = name,
                        description = description.orEmpty(),
                        isPublic = isPublic && !isCollaborative,
                        collaborative = isCollaborative,
                    )
                    playlistId
                }
            )
        }
    }
}
