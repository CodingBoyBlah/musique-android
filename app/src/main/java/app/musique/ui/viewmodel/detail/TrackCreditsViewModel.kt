package app.musique.ui.viewmodel.detail

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.catalog.CatalogClient
import app.musique.core.catalog.TrackCredits
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface CreditsUiState {
    data object Loading : CreditsUiState
    data class Error(val message: String) : CreditsUiState
    data class Ready(val credits: TrackCredits) : CreditsUiState
}

/** A song's credits page (Spotify's track-credits-view). */
@HiltViewModel
class TrackCreditsViewModel @Inject constructor(
    private val catalog: CatalogClient,
) : ViewModel() {
    private val _state = MutableStateFlow<CreditsUiState>(CreditsUiState.Loading)
    val state: StateFlow<CreditsUiState> = _state
    private var trackUri: String? = null

    fun load(uri: String, force: Boolean = false) {
        if (!force && trackUri == uri && _state.value is CreditsUiState.Ready) return
        trackUri = uri
        _state.value = CreditsUiState.Loading
        viewModelScope.launch {
            _state.value = try {
                CreditsUiState.Ready(catalog.credits(uri))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("TrackCreditsViewModel", "Could not load credits", error)
                CreditsUiState.Error(error.message ?: "")
            }
        }
    }

    fun retry() {
        trackUri?.let { load(it, force = true) }
    }
}
