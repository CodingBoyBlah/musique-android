package app.musique.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.AuthStateEvent
import app.musique.core.AuthStateEventBus
import app.musique.core.model.OutifyUri
import app.musique.core.model.Track
import app.musique.core.recents.RecentItem
import app.musique.core.recents.RecentsClient
import app.musique.core.spirc.SpircWrapper
import app.musique.data.dao.LikedDao
import app.musique.data.metadata.TrackMetadataHelper
import app.musique.data.repository.CollectionSession
import app.musique.data.repository.CollectionSessionState
import app.musique.data.repository.HiddenTracksRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class RecentsFilter(val contentTypeKey: String?) {
    All(null),
    Music("music"),
    Podcasts("podcasts"),
    Audiobooks("audiobooks"),
}

sealed interface RecentsUiState {
    data object Loading : RecentsUiState
    data class Success(
        val items: List<RecentItem>,
        val nextOffset: Int?,
        val loadingMore: Boolean = false,
        val filter: RecentsFilter = RecentsFilter.All,
        val source: String = "recents",
    ) : RecentsUiState
    data class Error(val message: String) : RecentsUiState
}

@HiltViewModel
class RecentsViewModel @Inject constructor(
    private val client: RecentsClient,
    private val sessions: CollectionSessionState,
    private val spirc: SpircWrapper,
    private val metadataHelper: TrackMetadataHelper,
    private val likedDao: LikedDao,
    hiddenTracksRepository: HiddenTracksRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow<RecentsUiState>(RecentsUiState.Loading)
    val uiState: StateFlow<RecentsUiState> = _uiState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val likedTrackIds: StateFlow<Set<String>> = sessions.current
        .flatMapLatest { lease ->
            if (lease == null) flowOf(emptySet<String>())
            else likedDao.observeHomeLikedIds(lease.session.accountId, lease.session.sessionId, lease.generation)
                .map { it.toSet() }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    private var activeSession: CollectionSession? = null
    private var loadingNext = false

    init {
        hiddenTracksRepository.ensureInitialized()
        viewModelScope.launch {
            sessions.current.collectLatest { lease ->
                activeSession = lease?.session
                load(refresh = false, expectedSession = lease?.session)
            }
        }
        viewModelScope.launch {
            AuthStateEventBus.events.collect { event ->
                if (event is AuthStateEvent.PlaybackLoggedIn) {
                    load(refresh = true, expectedSession = activeSession)
                }
            }
        }
    }

    fun refresh() {
        load(refresh = true, expectedSession = activeSession)
    }

    fun retry() {
        _uiState.value = RecentsUiState.Loading
        load(refresh = true, expectedSession = activeSession)
    }

    fun selectFilter(filter: RecentsFilter) {
        val current = _uiState.value as? RecentsUiState.Success ?: return
        val next = if (current.filter == filter && filter != RecentsFilter.All) RecentsFilter.All else filter
        _uiState.value = current.copy(filter = next)
    }

    fun loadMore() {
        val current = _uiState.value as? RecentsUiState.Success ?: return
        val nextOffset = current.nextOffset ?: return
        if (loadingNext || current.source != "recents") return
        loadingNext = true
        _uiState.value = current.copy(loadingMore = true)

        val expected = activeSession
        viewModelScope.launch {
            try {
                val page = client.fetch(expected = expected, offset = nextOffset, limit = PAGE_SIZE)
                val merged = (_uiState.value as? RecentsUiState.Success) ?: current
                val existingKeys = merged.items.mapTo(HashSet()) { "${it.dateIso.orEmpty()}|${it.uri}" }
                val combined = merged.items + page.items.filter { "${it.dateIso.orEmpty()}|${it.uri}" !in existingKeys }
                val cleanNext = page.nextOffset?.takeIf { it > nextOffset }
                _uiState.value = merged.copy(
                    items = combined,
                    nextOffset = cleanNext,
                    loadingMore = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val latest = _uiState.value as? RecentsUiState.Success
                if (latest != null) _uiState.value = latest.copy(loadingMore = false)
            } finally {
                loadingNext = false
            }
        }
    }

    fun playTrack(item: RecentItem) {
        val trackUri = OutifyUri.fromUriString(item.uri)
        val contextUri = item.parentUri
            ?.takeIf { it.startsWith("spotify:album:") || it.startsWith("spotify:playlist:") }
            ?.let(OutifyUri::fromUriString)
        if (contextUri != null) {
            spirc.load(contextUri, trackUri)
        } else {
            spirc.load(trackUri)
        }
    }

    fun playEpisode(item: RecentItem) {
        val episodeUri = OutifyUri.fromUriString(item.uri)
        val showUri = item.parentUri
            ?.takeIf { it.startsWith("spotify:show:") }
            ?.let(OutifyUri::fromUriString)
        if (showUri != null) {
            spirc.load(showUri, episodeUri)
        } else {
            spirc.load(episodeUri)
        }
    }

    suspend fun fetchTrackForMenu(trackUri: String): Track? = withContext(Dispatchers.IO) {
        runCatching { metadataHelper.getTrackMetadata(trackUri) }.getOrNull()
    }

    private fun load(refresh: Boolean, expectedSession: CollectionSession?) {
        viewModelScope.launch {
            if (refresh) _isRefreshing.value = true
            else if (_uiState.value !is RecentsUiState.Success) _uiState.value = RecentsUiState.Loading

            try {
                val page = client.fetch(expected = expectedSession, offset = 0, limit = PAGE_SIZE)
                val previousFilter = (_uiState.value as? RecentsUiState.Success)?.filter ?: RecentsFilter.All
                _uiState.value = RecentsUiState.Success(
                    items = page.items,
                    nextOffset = page.nextOffset?.takeIf { it > page.offset },
                    loadingMore = false,
                    filter = previousFilter,
                    source = page.source,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_uiState.value !is RecentsUiState.Success) {
                    _uiState.value = RecentsUiState.Error(e.message ?: "Unable to load listening history")
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    private companion object {
        const val PAGE_SIZE = 100
    }
}
