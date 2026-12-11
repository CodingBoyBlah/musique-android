package app.musique.ui.screens.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.SpClient
import app.musique.core.catalog.ArtistOverview
import app.musique.core.catalog.CatalogClient
import app.musique.core.catalog.TrackCredits
import app.musique.data.metadata.Metadata
import app.musique.data.repository.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class NowPlayingDetailsViewModel @Inject constructor(
    settings: SettingsRepository,
    private val catalog: CatalogClient,
    private val metadata: Metadata,
    private val spClient: SpClient,
) : ViewModel() {
    val localContextUri = settings.lastContextUri

    private val _artist = MutableStateFlow<ArtistOverview?>(null)
    val artist = _artist.asStateFlow()
    private val _credits = MutableStateFlow<Pair<String, TrackCredits>?>(null)
    val credits = _credits.asStateFlow()
    private val _following = MutableStateFlow(false)
    val following = _following.asStateFlow()

    suspend fun loadArtist(uri: String?) {
        _artist.value = null
        if (uri == null) return
        val overview = spotifyOrNull { catalog.artistOverview(uri) } ?: return
        val saved = spotifyOrNull { withContext(Dispatchers.IO) { metadata.isLikedArtist(uri) } }
        _artist.value = overview.copy(saved = saved ?: overview.saved)
    }

    suspend fun loadCredits(uri: String?) {
        _credits.value = uri?.let { target -> spotifyOrNull { target to catalog.credits(target) } }
    }

    fun toggleFollow(uri: String) {
        val current = _artist.value?.takeIf { it.uri == uri } ?: return
        val saved = current.saved ?: return
        if (!_following.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                val success = spotifyOrNull {
                    withContext(Dispatchers.IO) {
                        if (saved) spClient.deleteItems(arrayOf(uri)) else spClient.saveItems(arrayOf(uri))
                    }
                }
                if (success == true && _artist.value?.uri == uri) _artist.value = current.copy(saved = !saved)
            } finally {
                _following.value = false
            }
        }
    }
}

internal suspend fun <T> spotifyOrNull(block: suspend () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
