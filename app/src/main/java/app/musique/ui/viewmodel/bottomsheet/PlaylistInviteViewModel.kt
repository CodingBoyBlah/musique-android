package app.musique.ui.viewmodel.bottomsheet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.data.repository.PlaylistEditor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface PlaylistInviteUiState {
    data object Loading : PlaylistInviteUiState
    data class Ready(val link: String) : PlaylistInviteUiState
    data class Error(val message: String?) : PlaylistInviteUiState
}

@HiltViewModel
class PlaylistInviteViewModel @Inject constructor(
    private val editor: PlaylistEditor,
) : ViewModel() {
    private val _state = MutableStateFlow<PlaylistInviteUiState>(PlaylistInviteUiState.Loading)
    val state: StateFlow<PlaylistInviteUiState> = _state

    private var currentId: String? = null

    fun load(playlistId: String, force: Boolean = false) {
        if (!force && currentId == playlistId && _state.value is PlaylistInviteUiState.Ready) return
        currentId = playlistId
        _state.value = PlaylistInviteUiState.Loading
        viewModelScope.launch {
            runCatching { editor.inviteLink(playlistId) }
                .onSuccess { _state.value = PlaylistInviteUiState.Ready(it) }
                .onFailure { _state.value = PlaylistInviteUiState.Error(it.message) }
        }
    }
}
