package app.musique.ui.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.ALBUM_COVER_URL
import app.musique.core.SpClient
import app.musique.core.home.playHomeItem
import app.musique.core.model.CoverSize
import app.musique.core.model.OutifyUri
import app.musique.core.model.PlayableAudio
import app.musique.core.model.getCover
import app.musique.core.model.toPlayableAudio
import app.musique.core.search.BrowsePage
import app.musique.core.search.EntityRef
import app.musique.core.search.SearchFilter
import app.musique.core.search.SearchItem
import app.musique.core.search.SearchResults
import app.musique.core.search.toHomeItem
import app.musique.core.search.toTrack
import app.musique.core.spirc.SpircWrapper
import app.musique.data.dao.LikedDao
import app.musique.data.metadata.Metadata
import app.musique.data.repository.CollectionLease
import app.musique.data.repository.CollectionSessionState
import app.musique.data.repository.LandingPageCache
import app.musique.data.repository.SearchRepository
import app.musique.data.repository.SettingsRepository
import app.musique.playback.PlaybackStateHolder
import app.musique.ui.model.search.SearchHistoryItem
import app.musique.ui.model.search.SearchResultType
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** One filter chip's own paged list. */
data class FilterPage(
    val items: List<SearchItem> = emptyList(),
    val nextOffset: Int? = 0,
    val loading: Boolean = false,
    val error: Boolean = false,
)

data class SearchUiState(
    val query: String = "",
    val results: SearchResults? = null,
    val loading: Boolean = false,
    val error: Boolean = false,
    /** Null is "All". */
    val filter: SearchFilter? = null,
    /** Paged lists by native category (tracks, artists, ..., episodes). */
    val pages: Map<String, FilterPage> = emptyMap(),
)

data class BrowseUiState(
    val page: BrowsePage? = null,
    val loading: Boolean = false,
    val error: Boolean = false,
)

/**
 * The Search tab: Spotify's browse landing page, recent searches, live results with the Top result
 * and Featuring playlists, and a paged list per filter chip.
 */
@OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@HiltViewModel
class SearchViewModel @Inject constructor(
    val metadata: Metadata,
    val spirc: SpircWrapper,
    val spClient: SpClient,
    private val repository: SearchRepository,
    private val playbackStateHolder: PlaybackStateHolder,
    private val settingsRepository: SettingsRepository,
    private val likedDao: LikedDao,
    private val collectionSessions: CollectionSessionState,
    private val landingCache: LandingPageCache,
) : ViewModel() {
    private val queryFlow = MutableStateFlow("")

    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()

    private val _browse = MutableStateFlow(BrowseUiState())
    val browse: StateFlow<BrowseUiState> = _browse.asStateFlow()

    val isLoggedIn: StateFlow<Boolean> = collectionSessions.current
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, collectionSessions.current.value != null)

    val currentAudio: StateFlow<PlayableAudio?> = playbackStateHolder.state
        .map { it.currentAudio }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val isPlaying: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.isPlaying }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Recent searches, newest first, as display items. */
    val history: StateFlow<List<SearchItem>> = settingsRepository.searchHistory
        .mapLatest { items -> resolveHistory(items) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val pageJobs = mutableMapOf<String, Job>()
    private var browseJob: Job? = null

    init {
        viewModelScope.launch {
            queryFlow
                .debounce(250)
                .map { it.trim() }
                .distinctUntilChanged()
                .combine(collectionSessions.current) { query, lease -> query to lease }
                .collectLatest { (query, lease) -> search(query, lease) }
        }
        // The landing page follows the playback login: load it once a login is there.
        viewModelScope.launch {
            var hadSession = false
            collectionSessions.current.onEach { lease ->
                browseJob?.cancel()
                if (lease?.session?.accountId != _browse.value.page?.session?.accountId) {
                    _browse.value = BrowseUiState(loading = lease != null)
                }
            }.collectLatest { lease ->
                if (lease != null) {
                    hadSession = true
                    loadBrowse(lease)
                } else if (!hadSession) {
                    val account = landingCache.startupAccount() ?: return@collectLatest
                    val cached = landingCache.browse(account) ?: return@collectLatest
                    if (collectionSessions.current.value == null) _browse.value = BrowseUiState(page = cached)
                }
            }
        }
    }

    private suspend fun search(query: String, lease: CollectionLease?) {
        pageJobs.values.forEach { it.cancel() }
        pageJobs.clear()
        if (query.isBlank() || lease == null) {
            _state.update { it.copy(results = null, loading = false, error = false, pages = emptyMap()) }
            return
        }
        _state.update { it.copy(loading = true, error = false, pages = emptyMap()) }
        try {
            val results = repository.searchAll(lease.session, query)
            collectionSessions.ensureSource(lease, results.session)
            _state.update { state ->
                if (state.query.trim() != query) return@update state
                state.copy(results = results, loading = false, error = false)
            }
            _state.value.filter?.let { ensureFilterLoaded(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "search failed", e)
            _state.update { if (it.query.trim() == query) it.copy(loading = false, error = true) else it }
        }
    }

    fun onQueryChange(query: String) {
        _state.update { it.copy(query = query) }
        queryFlow.value = query
    }

    fun retry() {
        val query = _state.value.query.trim()
        val lease = collectionSessions.current.value
        viewModelScope.launch { search(query, lease) }
    }

    fun selectFilter(filter: SearchFilter?) {
        _state.update { it.copy(filter = filter) }
        filter?.let { ensureFilterLoaded(it) }
    }

    private fun categoriesFor(filter: SearchFilter): List<String> =
        if (filter == SearchFilter.PODCASTS) listOf("podcasts", "episodes") else listOf(filter.category)

    private fun ensureFilterLoaded(filter: SearchFilter) {
        categoriesFor(filter).forEach { category ->
            if (_state.value.pages[category] == null) loadMore(category)
        }
    }

    /** The next page of [category] for the current query (infinite scroll). */
    fun loadMore(category: String) {
        val state = _state.value
        val query = state.results?.query ?: return
        val page = state.pages[category] ?: FilterPage()
        val offset = page.nextOffset ?: return
        if (page.loading || page.error) return
        val lease = collectionSessions.current.value ?: return
        _state.update { it.copy(pages = it.pages + (category to page.copy(loading = true))) }
        pageJobs[category] = viewModelScope.launch {
            try {
                val result = repository.searchCategory(lease.session, query, category, offset)
                collectionSessions.ensureSource(lease, result.session)
                _state.update { current ->
                    if (current.results?.query != query) return@update current
                    val existing = current.pages[category] ?: FilterPage()
                    val seen = existing.items.mapTo(HashSet()) { it.uri }
                    val fresh = result.section.items.filter { seen.add(it.uri) }
                    val next = result.section.nextOffset?.toInt()?.takeIf { it > offset && fresh.isNotEmpty() }
                    current.copy(
                        pages = current.pages + (category to FilterPage(existing.items + fresh, next, loading = false)),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w(TAG, "$category page failed", e)
                _state.update { current ->
                    val existing = current.pages[category] ?: FilterPage()
                    current.copy(pages = current.pages + (category to existing.copy(loading = false, error = true)))
                }
            }
        }
    }

    fun retryPage(category: String) {
        _state.update { current ->
            val existing = current.pages[category] ?: return@update current
            current.copy(pages = current.pages + (category to existing.copy(error = false)))
        }
        loadMore(category)
    }

    private fun loadBrowse(lease: CollectionLease) {
        browseJob?.cancel()
        _browse.update { it.copy(loading = true, error = false) }
        browseJob = viewModelScope.launch {
            try {
                if (_browse.value.page == null) {
                    val cached = landingCache.browse(lease.session.accountId)
                    collectionSessions.ensureCurrent(lease)
                    if (cached != null) _browse.value = BrowseUiState(page = cached)
                }
                val page = repository.browseAll(lease.session)
                collectionSessions.ensureSource(lease, page.session)
                _browse.value = BrowseUiState(page = page)
                landingCache.saveBrowse(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                collectionSessions.ensureCurrent(lease)
                Log.w(TAG, "browse failed", e)
                _browse.update { it.copy(loading = false, error = it.page == null) }
            }
        }
    }

    fun retryBrowse() {
        collectionSessions.current.value?.let { loadBrowse(it) }
    }

    fun isLiked(uri: OutifyUri): Flow<Boolean> =
        if (uri.isTrack) likedDao.observeIsTrackLiked(uri.id) else likedDao.observeIsEpisodeLiked(uri.id)

    /** Start [item] the way Spotify does from search: songs and episodes play, others start their context. */
    fun play(item: SearchItem) {
        val track = item.toTrack()
        spirc.playHomeItem(item.toHomeItem())
        if (track != null) playbackStateHolder.setAudio(track.toPlayableAudio())
    }

    fun addToHistory(item: SearchItem) {
        val type = SearchResultType.fromKind(item.kind) ?: return
        val entry = SearchHistoryItem(
            uri = item.uri,
            type = type,
            title = item.title,
            subtitle = item.subtitle,
            imageUrl = item.imageUrl,
            parentUri = item.parent?.uri?.takeIf { item.kind == "episode" },
        )
        viewModelScope.launch { settingsRepository.addSearchHistoryItems(listOf(entry)) }
    }

    fun removeFromHistory(uri: String) {
        viewModelScope.launch { settingsRepository.removeSearchHistoryItem(uri) }
    }

    fun clearHistory() {
        viewModelScope.launch { settingsRepository.clearSearchHistory() }
    }

    /** Snapshots show at once; entries saved before snapshots existed are looked up again. */
    private suspend fun resolveHistory(items: List<SearchHistoryItem>): List<SearchItem> = coroutineScope {
        val legacy = items.filter { it.title == null }
        val tracks = async(Dispatchers.IO) {
            val uris = legacy.filter { it.type == SearchResultType.TRACK }.map { it.uri }
            if (uris.isEmpty()) emptyMap() else runCatching { metadata.getTrackMetadata(uris) }.getOrDefault(emptyList())
                .associate { track ->
                    val cover = track.album?.getCover(CoverSize.MEDIUM)?.uri?.let { ALBUM_COVER_URL + it }
                    track.uri to SearchItem(
                        uri = track.uri,
                        kind = "track",
                        title = track.name,
                        subtitle = track.artists.joinToString(", ") { it.name },
                        imageUrl = cover,
                        explicit = track.explicit,
                        durationMs = track.duration,
                        artists = track.artists.map { EntityRef(it.uri, it.name) },
                        album = track.album?.let { EntityRef(it.uri, it.name) },
                    )
                }
        }
        val others = legacy.filter { it.type != SearchResultType.TRACK }.map { entry ->
            async(Dispatchers.IO) { runCatching { resolveLegacy(entry) }.getOrNull()?.let { entry.uri to it } }
        }
        val resolved = tracks.await() + others.awaitAll().filterNotNull()
        items.mapNotNull { entry ->
            if (entry.title != null) {
                SearchItem(
                    uri = entry.uri,
                    kind = entry.type.kind,
                    title = entry.title,
                    subtitle = entry.subtitle.orEmpty(),
                    imageUrl = entry.imageUrl,
                    parent = entry.parentUri?.let { EntityRef(it, "") },
                )
            } else {
                resolved[entry.uri]
            }
        }
    }

    private suspend fun resolveLegacy(entry: SearchHistoryItem): SearchItem? = when (entry.type) {
        SearchResultType.ARTIST -> metadata.getArtistMetadata(entry.uri)?.let {
            SearchItem(entry.uri, "artist", it.name, imageUrl = it.getCover(CoverSize.MEDIUM)?.uri?.let { c -> ALBUM_COVER_URL + c })
        }
        SearchResultType.ALBUM -> metadata.getAlbumMetadata(entry.uri)?.let {
            SearchItem(
                entry.uri, "album", it.name,
                subtitle = it.artists.joinToString(", ") { a -> a.name },
                imageUrl = it.getCover(CoverSize.MEDIUM)?.uri?.let { c -> ALBUM_COVER_URL + c },
            )
        }
        SearchResultType.PLAYLIST -> metadata.getPlaylistMetadata(entry.uri, true)?.let {
            SearchItem(entry.uri, "playlist", it.attributes.name, imageUrl = it.getCover(metadata))
        }
        SearchResultType.SHOW -> metadata.getShowMetadata(entry.uri)?.let {
            SearchItem(
                entry.uri, "show", it.name, subtitle = it.publisher,
                imageUrl = it.getCover(CoverSize.MEDIUM)?.uri?.let { c -> ALBUM_COVER_URL + c },
            )
        }
        SearchResultType.EPISODE -> metadata.getEpisodeMetadata(entry.uri)?.let {
            SearchItem(
                entry.uri, "episode", it.name, subtitle = it.showName,
                parent = it.showUri.takeIf { uri -> uri.isNotBlank() }?.let { uri -> EntityRef(uri, it.showName) },
            )
        }
        else -> null
    }

    private companion object {
        const val TAG = "SearchViewModel"
    }
}
