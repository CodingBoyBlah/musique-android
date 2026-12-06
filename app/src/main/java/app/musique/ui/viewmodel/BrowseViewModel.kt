package app.musique.ui.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.home.playHomeItem
import app.musique.core.model.toPlayableAudio
import app.musique.core.search.BrowseSection
import app.musique.core.search.SearchItem
import app.musique.core.search.toHomeItem
import app.musique.core.search.toTrack
import app.musique.core.spirc.SpircWrapper
import app.musique.data.repository.CollectionLease
import app.musique.data.repository.CollectionSessionState
import app.musique.data.repository.SearchRepository
import app.musique.playback.PlaybackStateHolder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class BrowseCategoryUiState(
    val lease: CollectionLease? = null,
    val title: String = "",
    val subtitle: String = "",
    val color: String? = null,
    val imageUrl: String? = null,
    val sections: List<BrowseSection> = emptyList(),
    /** Offset of the next batch of shelves; null once Spotify has sent them all. */
    val nextOffset: Int? = 0,
    val loading: Boolean = false,
    val error: Boolean = false,
)

/** A Spotify category page (Pop, Made For You, Charts, Podcasts...): header and shelves, paged. */
@HiltViewModel
class BrowseCategoryViewModel @Inject constructor(
    private val repository: SearchRepository,
    private val sessions: CollectionSessionState,
    private val spirc: SpircWrapper,
    private val playbackStateHolder: PlaybackStateHolder,
) : ViewModel() {
    private val _state = MutableStateFlow(BrowseCategoryUiState())
    val state = _state.asStateFlow()
    private var uri: String? = null
    private var job: Job? = null

    fun load(pageUri: String, title: String, color: String?) {
        if (uri == pageUri) return
        uri = pageUri
        job?.cancel()
        _state.value = BrowseCategoryUiState(lease = sessions.current.value, title = title, color = color)
        loadMore()
    }

    fun retry() {
        _state.update { it.copy(error = false, lease = sessions.current.value) }
        loadMore()
    }

    fun loadMore() {
        val pageUri = uri ?: return
        val current = _state.value
        val offset = current.nextOffset ?: return
        if (current.loading || current.error) return
        val lease = sessions.current.value ?: run {
            _state.update { it.copy(error = true) }
            return
        }
        _state.update { it.copy(loading = true, lease = lease) }
        job = viewModelScope.launch {
            try {
                val page = repository.browsePage(lease.session, pageUri, offset)
                sessions.ensureSource(lease, page.session)
                _state.update { state ->
                    if (state.lease != lease) return@update state
                    val known = state.sections.mapTo(HashSet()) { it.uri }
                    val fresh = page.sections.filter { it.uri.isBlank() || known.add(it.uri) }
                    state.copy(
                        title = page.title.ifBlank { state.title },
                        subtitle = page.subtitle.ifBlank { state.subtitle },
                        color = page.color ?: state.color,
                        imageUrl = page.imageUrl ?: state.imageUrl,
                        sections = state.sections + fresh,
                        nextOffset = page.nextOffset?.toInt()?.takeIf { it > offset && fresh.isNotEmpty() },
                        loading = false,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w("BrowseCategory", "page $pageUri failed", e)
                _state.update { it.copy(loading = false, error = true) }
            }
        }
    }

    fun play(item: SearchItem) = playItem(spirc, playbackStateHolder, item)
}

data class BrowseSectionUiState(
    val lease: CollectionLease? = null,
    val title: String = "",
    val subtitle: String = "",
    val section: BrowseSection? = null,
    val nextOffset: Int? = 0,
    val loading: Boolean = false,
    val error: Boolean = false,
)

/** A category shelf's "Show all" page, paged twenty at a time like the web player. */
@HiltViewModel
class BrowseSectionViewModel @Inject constructor(
    private val repository: SearchRepository,
    private val sessions: CollectionSessionState,
    private val spirc: SpircWrapper,
    private val playbackStateHolder: PlaybackStateHolder,
) : ViewModel() {
    private val _state = MutableStateFlow(BrowseSectionUiState())
    val state = _state.asStateFlow()
    private var uri: String? = null
    private var job: Job? = null

    fun load(sectionUri: String, title: String) {
        if (uri == sectionUri) return
        uri = sectionUri
        job?.cancel()
        _state.value = BrowseSectionUiState(lease = sessions.current.value, title = title)
        loadMore()
    }

    fun retry() {
        _state.update { it.copy(error = false, lease = sessions.current.value) }
        loadMore()
    }

    fun loadMore() {
        val sectionUri = uri ?: return
        val current = _state.value
        val offset = current.nextOffset ?: return
        if (current.loading || current.error) return
        val lease = sessions.current.value ?: run {
            _state.update { it.copy(error = true) }
            return
        }
        _state.update { it.copy(loading = true, lease = lease) }
        job = viewModelScope.launch {
            try {
                val page = repository.browseSection(lease.session, sectionUri, offset)
                sessions.ensureSource(lease, page.session)
                _state.update { state ->
                    if (state.lease != lease) return@update state
                    val previous = state.section
                    val seenItems = previous?.items.orEmpty().mapTo(HashSet()) { it.uri }
                    val seenTiles = previous?.tiles.orEmpty().mapTo(HashSet()) { it.uri }
                    val items = previous?.items.orEmpty() + page.section.items.filter { seenItems.add(it.uri) }
                    val tiles = previous?.tiles.orEmpty() + page.section.tiles.filter { seenTiles.add(it.uri) }
                    val grew = items.size + tiles.size > previous?.items.orEmpty().size + previous?.tiles.orEmpty().size
                    state.copy(
                        title = page.section.title.ifBlank { state.title },
                        subtitle = page.section.subtitle,
                        section = page.section.copy(items = items, tiles = tiles),
                        nextOffset = page.section.nextOffset?.toInt()?.takeIf { it > offset && grew },
                        loading = false,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w("BrowseSection", "section $sectionUri failed", e)
                _state.update { it.copy(loading = false, error = true) }
            }
        }
    }

    fun play(item: SearchItem) = playItem(spirc, playbackStateHolder, item)
}

private fun playItem(spirc: SpircWrapper, holder: PlaybackStateHolder, item: SearchItem) {
    spirc.playHomeItem(item.toHomeItem())
    item.toTrack()?.let { holder.setAudio(it.toPlayableAudio()) }
}
