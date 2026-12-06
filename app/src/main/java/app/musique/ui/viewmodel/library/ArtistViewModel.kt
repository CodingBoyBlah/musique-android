package app.musique.ui.viewmodel.library

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.catalog.ArtistOverview
import app.musique.core.catalog.CatalogClient
import app.musique.core.catalog.CatalogRelease
import app.musique.core.catalog.DiscographyFilter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val PAGE = 50

/** A discography list: the selected filter's releases, newest first, paged 50 at a time. */
data class DiscographyState(
    val filter: DiscographyFilter = DiscographyFilter.All,
    val totals: Map<DiscographyFilter, Int> = emptyMap(),
    val releases: List<CatalogRelease> = emptyList(),
    val total: Int = 0,
    val loading: Boolean = true,
    val error: String? = null,
) {
    val canLoadMore: Boolean get() = !loading && error == null && releases.size < total
}

/** One row of an artist shelf's "Show all" page. */
data class ShelfEntry(
    val uri: String,
    val title: String,
    val subtitle: String?,
    val imageUrl: String?,
    val circular: Boolean,
)

sealed interface ArtistPageState<out T> {
    data object Loading : ArtistPageState<Nothing>
    data class Error(val message: String) : ArtistPageState<Nothing>
    data class Ready<T>(val value: T) : ArtistPageState<T>
}

/** The pages an artist page opens: Discography, About and every shelf's "Show all". */
@HiltViewModel
class ArtistViewModel @Inject constructor(
    private val catalog: CatalogClient,
) : ViewModel() {

    private var artistUri: String? = null

    private val _discography = MutableStateFlow(DiscographyState())
    val discography: StateFlow<DiscographyState> = _discography
    private var discographyJob: Job? = null

    private val _overview = MutableStateFlow<ArtistPageState<ArtistOverview>>(ArtistPageState.Loading)
    val overview: StateFlow<ArtistPageState<ArtistOverview>> = _overview

    private val _shelf = MutableStateFlow<ArtistPageState<List<ShelfEntry>>>(ArtistPageState.Loading)
    val shelf: StateFlow<ArtistPageState<List<ShelfEntry>>> = _shelf
    private var shelfKey: String? = null

    fun loadDiscography(uri: String, filter: DiscographyFilter) {
        if (artistUri == uri && _discography.value.filter == filter && _discography.value.releases.isNotEmpty()) return
        artistUri = uri
        if (_discography.value.totals.isEmpty()) {
            viewModelScope.launch {
                val totals = runCatching { catalog.discographyTotals(uri) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(emptyMap())
                _discography.value = _discography.value.copy(totals = totals)
            }
        }
        selectFilter(filter, force = true)
    }

    fun selectFilter(filter: DiscographyFilter, force: Boolean = false) {
        val uri = artistUri ?: return
        if (!force && filter == _discography.value.filter) return
        discographyJob?.cancel()
        _discography.value = _discography.value.copy(
            filter = filter, releases = emptyList(), total = 0, loading = true, error = null,
        )
        discographyJob = viewModelScope.launch { fetchPage(uri, filter, 0) }
    }

    fun loadMore() {
        val uri = artistUri ?: return
        val state = _discography.value
        if (!state.canLoadMore) return
        _discography.value = state.copy(loading = true)
        discographyJob = viewModelScope.launch { fetchPage(uri, state.filter, state.releases.size) }
    }

    fun retryDiscography() = selectFilter(_discography.value.filter, force = true)

    private suspend fun fetchPage(uri: String, filter: DiscographyFilter, offset: Int) {
        try {
            val page = catalog.discography(uri, filter, offset, PAGE)
            val current = _discography.value
            if (current.filter != filter) return
            val releases = (current.releases + page.items).distinctBy { it.uri }
            _discography.value = current.copy(
                releases = releases,
                // A short page means Spotify has nothing more, whatever totalCount said.
                total = if (page.items.size < PAGE) releases.size else maxOf(page.totalCount, releases.size),
                loading = false,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("ArtistViewModel", "Could not load the discography", error)
            _discography.value = _discography.value.copy(loading = false, error = error.message ?: "")
        }
    }

    fun loadOverview(uri: String) {
        if (artistUri == uri && _overview.value is ArtistPageState.Ready) return
        artistUri = uri
        _overview.value = ArtistPageState.Loading
        viewModelScope.launch {
            _overview.value = try {
                ArtistPageState.Ready(catalog.artistOverview(uri))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ArtistViewModel", "Could not load the artist overview", error)
                ArtistPageState.Error(error.message ?: "")
            }
        }
    }

    fun loadShelf(uri: String, key: String, force: Boolean = false) {
        if (!force && artistUri == uri && shelfKey == key && _shelf.value is ArtistPageState.Ready) return
        artistUri = uri
        shelfKey = key
        _shelf.value = ArtistPageState.Loading
        viewModelScope.launch {
            _shelf.value = try {
                ArtistPageState.Ready(fetchShelf(uri, key))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ArtistViewModel", "Could not load the $key shelf", error)
                ArtistPageState.Error(error.message ?: "")
            }
        }
    }

    private suspend fun fetchShelf(uri: String, key: String): List<ShelfEntry> = when (key) {
        "related" -> catalog.related(uri).map { ShelfEntry(it.uri, it.name, null, it.imageUrl, circular = true) }
        "appears_on" -> catalog.appearsOn(uri).map { release ->
            ShelfEntry(
                uri = release.uri,
                title = release.name,
                subtitle = listOfNotNull(release.date?.year?.toString(), release.artists.firstOrNull()?.name)
                    .joinToString(" • "),
                imageUrl = release.coverUrl,
                circular = false,
            )
        }
        "featuring" -> catalog.featuring(uri).map { ShelfEntry(it.uri, it.name, it.subtitle, it.imageUrl, false) }
        "discovered_on" -> catalog.discoveredOn(uri).map { ShelfEntry(it.uri, it.name, it.subtitle, it.imageUrl, false) }
        "playlists" -> catalog.playlists(uri).map { ShelfEntry(it.uri, it.name, it.subtitle, it.imageUrl, false) }
        else -> emptyList()
    }
}
