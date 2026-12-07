package app.musique.ui.viewmodel.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.SpClient
import app.musique.core.library.LibraryClient
import app.musique.core.model.Episode
import app.musique.core.model.PlayableAudio
import app.musique.core.spirc.SpircWrapper
import app.musique.data.metadata.Metadata
import app.musique.data.repository.LikedRepository
import app.musique.playback.PlaybackStateHolder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class EpisodeUiState(
    val isLoading: Boolean = true,
    val episode: Episode? = null,
    val showUri: String? = null,
    val fullyPlayed: Boolean = false,
    val resumePositionMs: Long = 0,
    val isSaved: Boolean = false,
    /** In your "marked as played" set (Spotify shows it as played even with a partial resume point). */
    val markedPlayed: Boolean = false,
    val error: String? = null,
)

@HiltViewModel
class EpisodeDetailViewModel @Inject constructor(
    private val metadata: Metadata,
    private val spClient: SpClient,
    private val spirc: SpircWrapper,
    private val playbackStateHolder: PlaybackStateHolder,
    private val likedRepository: LikedRepository,
    private val library: LibraryClient,
) : ViewModel() {

    private val _state = MutableStateFlow(EpisodeUiState())
    val state: StateFlow<EpisodeUiState> = _state

    private var loadedUri: String? = null

    val currentAudio: StateFlow<PlayableAudio?> = playbackStateHolder.state
        .map { it.currentAudio }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val isPlaying: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.isPlaying }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun load(uri: String, force: Boolean = false) {
        if (!force && uri == loadedUri) return
        loadedUri = uri
        viewModelScope.launch {
            _state.update { it.copy(isLoading = it.episode == null, error = null) }
            val episode = runCatching { withContext(Dispatchers.IO) { metadata.getEpisodeMetadata(uri) } }.getOrNull()
            if (episode == null) {
                _state.update { it.copy(isLoading = false, error = "Episode not found") }
                return@launch
            }
            val saved = runCatching { likedRepository.isLikedEpisode(episode.id) }.getOrDefault(false)
            _state.update {
                it.copy(
                    isLoading = false,
                    episode = episode,
                    fullyPlayed = episode.fullyPlayed,
                    resumePositionMs = episode.resumePositionMs,
                    showUri = episode.showUri.ifBlank { null },
                    isSaved = saved,
                )
            }
            launch {
                val marked = runCatching { library.loadFinished() }.getOrNull()?.contains(episode.uri) == true
                _state.update { it.copy(markedPlayed = marked, fullyPlayed = it.fullyPlayed || marked) }
            }
            fetchEpisodeDetails(spClient, episode.id)?.let { details ->
                _state.update {
                    it.copy(
                        showUri = details.showUri.ifBlank { it.showUri },
                        fullyPlayed = details.fullyPlayed || it.markedPlayed,
                        resumePositionMs = details.resumePositionMs,
                    )
                }
            }
        }
    }

    fun playOrPause() {
        val s = _state.value
        val episode = s.episode ?: return
        if (currentAudio.value?.uri == episode.uri) {
            spirc.playerPlayPause()
            return
        }
        playEpisodeFromResumePoint(viewModelScope, spirc, spClient, playbackStateHolder, episode, s.showUri)
    }

    /** Mark as played, or back to unplayed (Spotify's "Mark as not started" only clears your mark). */
    fun toggleMarkedPlayed() {
        val s = _state.value
        val episode = s.episode ?: return
        val mark = !s.fullyPlayed
        _state.update { it.copy(markedPlayed = mark, fullyPlayed = mark) }
        viewModelScope.launch {
            runCatching { library.setFinished(episode.uri, mark) }.onFailure {
                _state.update { it.copy(markedPlayed = s.markedPlayed, fullyPlayed = s.fullyPlayed) }
            }
        }
    }

    /** Add to / remove from Your Episodes. */
    fun toggleSaved() {
        val s = _state.value
        val episode = s.episode ?: return
        val save = !s.isSaved
        _state.update { it.copy(isSaved = save) }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (save) spClient.saveItems(arrayOf(episode.uri)) else spClient.deleteItems(arrayOf(episode.uri))
                }.getOrDefault(false)
            }
            if (!ok) {
                _state.update { it.copy(isSaved = !save) }
                return@launch
            }
            if (save) likedRepository.addLikedEpisode(episode.id) else likedRepository.removeLikedEpisode(episode.id)
        }
    }
}
