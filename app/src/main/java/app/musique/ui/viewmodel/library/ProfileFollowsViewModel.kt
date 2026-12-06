package app.musique.ui.viewmodel.library

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.ProfileCard
import app.musique.data.repository.SocialRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface FollowsUiState {
    data object Loading : FollowsUiState
    data class Success(val owner: String, val profiles: List<ProfileCard>) : FollowsUiState
    data class Error(val message: String) : FollowsUiState
}

/** A profile's followers or the users and artists it follows. */
@HiltViewModel
class ProfileFollowsViewModel @Inject constructor(
    private val social: SocialRepository,
) : ViewModel() {
    private val _state = MutableStateFlow<FollowsUiState>(FollowsUiState.Loading)
    val state: StateFlow<FollowsUiState> = _state

    private var request: Pair<String, Boolean>? = null

    fun load(profileUri: String, following: Boolean) {
        val user = profileUri.removePrefix("spotify:user:")
        if (request == user to following && _state.value is FollowsUiState.Success) return
        request = user to following
        viewModelScope.launch {
            if (_state.value !is FollowsUiState.Success) _state.value = FollowsUiState.Loading
            runCatching {
                val owner = runCatching { social.profile(user).name }.getOrNull()?.takeIf { it.isNotBlank() } ?: user
                owner to social.followList(user, following)
            }.onSuccess { (owner, profiles) ->
                _state.value = FollowsUiState.Success(owner, profiles)
            }.onFailure {
                Log.w("ProfileFollows", "follow list unavailable", it)
                _state.value = FollowsUiState.Error(it.message ?: "Couldn't load this list")
            }
        }
    }

    fun retry() {
        val (user, following) = request ?: return
        request = null
        load(user, following)
    }
}
