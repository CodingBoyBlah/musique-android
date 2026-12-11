package app.musique.ui.viewmodel.library

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.EpisodeDetails
import app.musique.core.SpClient
import app.musique.core.downloads.DownloadManager
import app.musique.core.library.LibraryChip
import app.musique.core.library.LibraryClient
import app.musique.core.library.LibraryEntry
import app.musique.core.library.LibraryKind
import app.musique.core.library.LibraryPage
import app.musique.core.library.LibraryPrefs
import app.musique.core.library.LocalLibraryFilter
import app.musique.core.library.PinResult
import app.musique.core.model.Episode
import app.musique.core.model.PlayableAudio
import app.musique.core.model.toOutifyUri
import app.musique.core.model.toPlayableAudio
import app.musique.core.spirc.SpircController
import app.musique.core.spirc.SpircWrapper
import app.musique.data.metadata.Metadata
import app.musique.data.repository.CollectionSessionState
import app.musique.data.repository.LikedRepository
import app.musique.data.repository.PlaylistEditor
import app.musique.data.repository.PlaylistLibraryChanges
import app.musique.playback.PlaybackStateHolder
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import dagger.hilt.android.lifecycle.HiltViewModel
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PAGE_SIZE = 50

data class LibraryUiState(
    val items: List<LibraryEntry> = emptyList(),
    val total: Int = 0,
    val availableFilters: List<LibraryChip> = emptyList(),
    val selectedFilters: List<String> = emptyList(),
    val availableSorts: List<LibraryChip> = emptyList(),
    val sort: String? = null,
    val sortName: String? = null,
    val grid: Boolean = false,
    val query: String = "",
    val folderUri: String? = null,
    val folderName: String? = null,
    val isLoading: Boolean = true,
    val isLoadingMore: Boolean = false,
    val error: String? = null,
    val offline: Boolean = false,
    /** Musique's own on-device chips (e.g. Downloaded), shown after Spotify's. */
    val localFilters: List<LocalChip> = emptyList(),
    val selectedLocalFilter: String? = null,
    /** Uris the selected local filter lets through, or null when none is selected. */
    val localPass: Set<String>? = null,
    val newPlaylists: List<LibraryEntry> = emptyList(),
) {
    val hasMore: Boolean get() = items.size < total

    /** Newly created playlists can precede their appearance in Spotify's library pages. */
    val visibleItems: List<LibraryEntry>
        get() {
            val visible = localPass?.let { pass -> items.filter { it.uri in pass } } ?: items
            if (newPlaylists.isEmpty() || folderUri != null || query.isNotBlank() ||
                selectedLocalFilter != null || selectedFilters.any { it != "Playlists" }
            ) return visible
            val existingUris = visible.mapTo(mutableSetOf()) { it.uri }
            val additions = newPlaylists.filterNot { it.uri in existingUris }
            val pinned = visible.takeWhile { it.pinned }
            return pinned + additions + visible.drop(pinned.size)
        }
}

data class LocalChip(val id: String, @param:androidx.annotation.StringRes val label: Int)

/** A folder you can move a playlist or folder into, with its nesting depth for the picker. */
data class FolderChoice(val uri: String, val name: String, val depth: Int)

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val metadata: Metadata,
    private val library: LibraryClient,
    private val prefs: LibraryPrefs,
    private val spClient: SpClient,
    private val spirc: SpircWrapper,
    private val spircController: SpircController,
    private val playbackStateHolder: PlaybackStateHolder,
    private val likedRepository: LikedRepository,
    private val playlistEditor: PlaylistEditor,
    private val downloads: DownloadManager,
    private val sessions: CollectionSessionState,
    private val localFilters: Set<@JvmSuppressWildcards LocalLibraryFilter>,
) : ViewModel() {

    private var localJob: Job? = null

    private val _state = MutableStateFlow(
        LibraryUiState(localFilters = localFilters.sortedBy { it.id }.map { LocalChip(it.id, it.label) })
    )
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** One-off notices for a snackbar or toast ("You can pin up to 4 items", errors). */
    val messages: SharedFlow<String> = _messages

    private val _folders = MutableStateFlow<List<FolderChoice>>(emptyList())
    val folders: StateFlow<List<FolderChoice>> = _folders

    val isRefreshing = MutableStateFlow(false)

    private var started = false
    private var viewLoaded = false
    private var loadJob: Job? = null
    private val queryFlow = MutableStateFlow("")

    private val _username = MutableStateFlow<String?>(null)
    /** Signed-in username, to tell your own playlists (edit, delete) from followed ones. */
    val username: StateFlow<String?> = _username

    init {
        viewModelScope.launch {
            _username.value = withContext(Dispatchers.IO) { runCatching { spClient.username() }.getOrNull() }
        }
        viewModelScope.launch {
            playlistEditor.newLibraryPlaylists.collect { playlists ->
                val additions = playlists.values.sortedByDescending { it.timestamp }.map {
                    LibraryEntry(
                        uri = it.uri,
                        kind = LibraryKind.Playlist,
                        name = it.name,
                        ownerUsername = it.ownerUsername,
                        canEditItems = true,
                    )
                }
                _state.update { it.copy(newPlaylists = additions) }
            }
        }
        // Created, followed and deleted playlists elsewhere show up here too.
        viewModelScope.launch {
            PlaylistLibraryChanges.changes.collect {
                delay(800)
                reload(showSpinner = false)
            }
        }
        @OptIn(FlowPreview::class)
        viewModelScope.launch {
            queryFlow.drop(1).debounce(300).distinctUntilChanged().collect { reload(showSpinner = false) }
        }
        viewModelScope.launch {
            combine(downloads.isOnline, sessions.current) { online, lease -> lease.takeIf { online } }
                .distinctUntilChanged().collect {
                    if (viewLoaded) reload(showSpinner = false)
                }
        }
    }

    /** Starts the root library (null) or one folder's contents. Safe to call on every composition. */
    fun start(folderUri: String? = null) {
        if (started) return
        started = true
        _state.update { it.copy(folderUri = folderUri) }
        if (folderUri == null) viewModelScope.launch {
            val pending = playlistEditor.newLibraryPlaylists.value.keys
            metadata.syncLikedPlaylists { pending + playlistEditor.newLibraryPlaylists.value.keys }
        }
        viewModelScope.launch {
            val view = if (folderUri == null) prefs.load() else prefs.load().copy(filters = emptyList())
            _state.update {
                it.copy(sort = view.sort, grid = view.grid, selectedFilters = view.filters)
            }
            cachedPage(_state.value)?.let { cached ->
                if (_state.value.items.isEmpty()) applyPage(cached, append = false, isLoading = true)
            }
            viewLoaded = true
            reload(showSpinner = _state.value.items.isEmpty())
        }
    }

    private suspend fun cachedPage(state: LibraryUiState): LibraryPage? =
        library.cached(state.selectedFilters, state.sort, state.folderUri)
            ?: state.sort?.let { library.cached(state.selectedFilters, null, state.folderUri) }

    private fun applyPage(page: LibraryPage, append: Boolean, isLoading: Boolean = false) {
        _state.update { current ->
            val items = if (append) (current.items + page.items).distinctBy { it.uri } else page.items
            current.copy(
                items = items,
                total = page.total,
                availableFilters = page.availableFilters,
                selectedFilters = page.selectedFilters.map { it.id }.ifEmpty { current.selectedFilters },
                availableSorts = page.availableSorts.ifEmpty { current.availableSorts },
                sort = page.selectedSort?.id ?: current.sort,
                sortName = page.selectedSort?.name ?: current.sortName,
                folderName = page.folderName ?: current.folderName,
                isLoading = isLoading,
                isLoadingMore = false,
                error = null,
            )
        }
        if (!isLoading) playlistEditor.acknowledgeLibraryPlaylists(page.items.map { it.uri })
    }

    private fun reload(showSpinner: Boolean) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val s = _state.value
            val offline = !downloads.hasConnection || downloads.offlineMode.value || sessions.current.value == null
            _state.update { it.copy(offline = offline, isLoading = !offline && showSpinner, error = null) }
            try {
                if (offline) {
                    val cached = cachedPage(s)
                    if (cached != null) {
                        val items = cached.items.filter { it.name.contains(s.query, ignoreCase = true) }
                        applyPage(cached.copy(items = items), append = false, isLoading = true)
                        _state.update { it.copy(isLoading = false) }
                    }
                    return@launch
                }
                val page = library.page(s.selectedFilters, s.sort, s.query, s.folderUri, 0, PAGE_SIZE)
                // Spotify drops filters it no longer offers (e.g. a sub-filter after the main one changed).
                applyPage(page, append = false)
                if (s.folderUri == null && s.query.isBlank()) persistView()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LibraryViewModel", "libraryV3 failed", e)
                _state.update { it.copy(isLoading = false, error = e.message ?: "Couldn't load Your Library") }
            } finally {
                isRefreshing.value = false
            }
        }
    }

    fun loadMore() {
        val s = _state.value
        if (s.offline || s.isLoading || s.isLoadingMore || !s.hasMore) return
        _state.update { it.copy(isLoadingMore = true) }
        viewModelScope.launch {
            try {
                val page = library.page(s.selectedFilters, s.sort, s.query, s.folderUri, s.items.size, PAGE_SIZE)
                applyPage(page, append = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(isLoadingMore = false) }
            }
        }
    }

    private fun persistView() {
        val s = _state.value
        viewModelScope.launch { prefs.save(LibraryPrefs.View(s.sort, s.grid, s.selectedFilters)) }
    }

    fun refresh() {
        isRefreshing.value = true
        reload(showSpinner = false)
        if (episodesLoaded) loadEpisodeUris(force = true)
    }

    fun retry() {
        viewModelScope.launch {
            spircController.restartAndAwaitReady("library retry")
            reload(showSpinner = true)
        }
    }

    /** Tapping a chip selects it (adding a sub-filter under the current one); tapping it again clears it. */
    fun toggleFilter(id: String) {
        localFilters.firstOrNull { it.id == id }?.let { toggleLocalFilter(it); return }
        val current = _state.value.selectedFilters
        val next = if (id in current) current.takeWhile { it != id } else current + id
        _state.update { it.copy(selectedFilters = next, items = emptyList(), total = 0) }
        reload(showSpinner = true)
    }

    private fun toggleLocalFilter(filter: LocalLibraryFilter) {
        localJob?.cancel()
        if (_state.value.selectedLocalFilter == filter.id) {
            _state.update { it.copy(selectedLocalFilter = null, localPass = null) }
            return
        }
        _state.update { it.copy(selectedLocalFilter = filter.id, localPass = emptySet()) }
        localJob = viewModelScope.launch {
            filter.passingUris().collect { pass -> _state.update { it.copy(localPass = pass) } }
        }
    }

    fun clearFilters() {
        if (_state.value.selectedLocalFilter != null) {
            localJob?.cancel()
            _state.update { it.copy(selectedLocalFilter = null, localPass = null) }
        }
        if (_state.value.selectedFilters.isEmpty()) return
        _state.update { it.copy(selectedFilters = emptyList(), items = emptyList(), total = 0) }
        reload(showSpinner = true)
    }

    fun setSort(id: String) {
        if (id == _state.value.sort) return
        _state.update { it.copy(sort = id, sortName = it.availableSorts.firstOrNull { s -> s.id == id }?.name) }
        reload(showSpinner = true)
    }

    fun toggleGrid() {
        _state.update { it.copy(grid = !it.grid) }
        if (_state.value.folderUri == null) persistView()
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        queryFlow.value = query
    }

    // --- Item actions -----------------------------------------------------------------------

    private fun message(text: String) {
        _messages.tryEmit(text)
    }

    private fun replace(uri: String, change: (LibraryEntry) -> LibraryEntry?) {
        _state.update { s ->
            s.copy(items = s.items.mapNotNull { if (it.uri == uri) change(it) else it })
        }
    }

    fun setPinned(entry: LibraryEntry, pinned: Boolean, limitMessage: (Int) -> String) {
        replace(entry.uri) { it.copy(pinned = pinned) }
        viewModelScope.launch {
            when (val result = library.setPinned(entry.uri, pinned)) {
                PinResult.Done -> reload(showSpinner = false)
                is PinResult.LimitReached -> {
                    replace(entry.uri) { it.copy(pinned = false) }
                    message(limitMessage(result.limit))
                }

                is PinResult.Failed -> {
                    replace(entry.uri) { it.copy(pinned = !pinned) }
                    message(result.reason)
                }
            }
        }
    }

    /** Remove an album, artist, show or audiobook from Your Library, unfollow or delete a playlist. */
    fun removeFromLibrary(entry: LibraryEntry) {
        val before = _state.value
        _state.update { s -> s.copy(items = s.items.filterNot { it.uri == entry.uri }, total = (s.total - 1).coerceAtLeast(0)) }
        viewModelScope.launch {
            val ok = runCatching {
                when (entry.kind) {
                    LibraryKind.Playlist -> playlistEditor.setInLibrary(entry.uri.substringAfterLast(":"), false)
                    else -> {
                        val removed = withContext(Dispatchers.IO) { spClient.deleteItems(arrayOf(entry.uri)) }
                        check(removed) { "Spotify didn't remove it" }
                        val id = entry.uri.substringAfterLast(":")
                        when (entry.kind) {
                            LibraryKind.Album -> metadata.removeLikedAlbum(entry.uri)
                            LibraryKind.Show -> likedRepository.removeLikedShow(id)
                            else -> Unit
                        }
                    }
                }
            }
            ok.onFailure { e ->
                _state.value = before.copy(query = _state.value.query)
                message(e.message ?: "Couldn't remove it")
            }
        }
    }

    fun createFolder(name: String, moveInto: LibraryEntry? = null) {
        viewModelScope.launch {
            runCatching {
                val uri = library.createFolder(name)
                if (moveInto != null && uri.isNotBlank()) library.moveToFolder(moveInto.uri, uri)
            }.onFailure { message(it.message ?: "Couldn't create the folder") }
            reload(showSpinner = false)
            _folders.value = emptyList()
        }
    }

    fun renameFolder(entry: LibraryEntry, name: String) {
        replace(entry.uri) { it.copy(name = name) }
        viewModelScope.launch {
            runCatching { library.renameFolder(entry.uri, name) }
                .onFailure { message(it.message ?: "Couldn't rename the folder") }
            reload(showSpinner = false)
            _folders.value = emptyList()
        }
    }

    fun deleteFolder(entry: LibraryEntry) {
        viewModelScope.launch {
            runCatching { library.deleteFolder(entry.uri) }
                .onFailure { message(it.message ?: "Couldn't delete the folder") }
            reload(showSpinner = false)
            _folders.value = emptyList()
        }
    }

    /** Move a playlist or folder into [folderUri], or out to the top of Your Library when null. */
    fun moveToFolder(entry: LibraryEntry, folderUri: String?) {
        if (_state.value.folderUri != folderUri) {
            _state.update { s -> s.copy(items = s.items.filterNot { it.uri == entry.uri }) }
        }
        viewModelScope.launch {
            runCatching { library.moveToFolder(entry.uri, folderUri) }
                .onSuccess { if (folderUri != null) playlistEditor.acknowledgeLibraryPlaylists(listOf(entry.uri)) }
                .onFailure { message(it.message ?: "Couldn't move it") }
            reload(showSpinner = false)
        }
    }

    /** Every folder in Your Library (nested ones indented), for the "Add to folder" picker. */
    fun loadFolders() {
        viewModelScope.launch {
            val result = mutableListOf<FolderChoice>()
            suspend fun walk(folderUri: String?, depth: Int) {
                if (depth > 4) return
                val page = runCatching {
                    library.page(listOf("Playlists"), "Alphabetical", "", folderUri, 0, 200)
                }.getOrNull() ?: return
                page.items.filter { it.kind == LibraryKind.Folder }.forEach { folder ->
                    result += FolderChoice(folder.uri, folder.name, depth)
                    if (folder.folderFolders > 0) walk(folder.uri, depth + 1)
                }
            }
            walk(null, 0)
            _folders.value = result
        }
    }

    /** Opens Spotify's edit details sheet with the playlist's real visibility and collaborative state. */
    fun editPlaylist(entry: LibraryEntry) {
        viewModelScope.launch {
            val id = entry.uri.substringAfterLast(":")
            val page = runCatching { playlistEditor.pageState(id) }.getOrNull()
            val playlist = runCatching { metadata.getPlaylistMetadata(entry.uri, allowCached = true) }.getOrNull()
            GlobalPopupController.show(
                PopupSpec.ModifyPlaylist(
                    playlistId = id,
                    name = playlist?.attributes?.name ?: entry.name,
                    description = playlist?.attributes?.description.orEmpty(),
                    public = page?.isPublic ?: false,
                    collaborative = playlist?.attributes?.isCollaborative ?: false,
                )
            )
        }
    }

    // --- Your Episodes ----------------------------------------------------------------------

    private val episodeUris = MutableStateFlow<List<String>>(emptyList())
    private var episodesLoaded = false
    private val _isLoadingEpisodes = MutableStateFlow(false)
    val isLoadingEpisodes: StateFlow<Boolean> = _isLoadingEpisodes
    private val _episodeShowUris = MutableStateFlow<Map<String, String>>(emptyMap())
    val episodeShowUris: StateFlow<Map<String, String>> = _episodeShowUris

    @OptIn(ExperimentalCoroutinesApi::class)
    val episodes: StateFlow<List<Episode>> =
        episodeUris
            .flatMapLatest { uris -> if (uris.isEmpty()) flow { emit(emptyList()) } else metadata.observeEpisodes(uris) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun loadEpisodeUris(force: Boolean = false) {
        if (!force && episodesLoaded) return
        viewModelScope.launch {
            _isLoadingEpisodes.value = true
            runCatching {
                val pairs = metadata.getSavedEpisodeInfo()
                pairs.map { it.first } to pairs.associate { it.first to it.second }
            }.onSuccess { (uris, showMap) ->
                episodeUris.value = uris
                _episodeShowUris.value = showMap
                episodesLoaded = true
            }.onFailure { e ->
                Log.w("LibraryViewModel", "Failed to fetch episode URIs", e)
            }
            _isLoadingEpisodes.value = false
        }
    }

    val currentAudio: StateFlow<PlayableAudio?> = playbackStateHolder.state
        .map { it.currentAudio }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val isPlaying: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.isPlaying }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun refreshEpisodes() {
        isRefreshing.value = true
        _isLoadingEpisodes.value = true
        viewModelScope.launch {
            loadEpisodeUris(force = true)
            _isLoadingEpisodes.first { !it }
            isRefreshing.value = false
        }
    }

    /** Pauses or resumes the loaded episode, otherwise plays it from its resume point. */
    fun playOrPauseEpisode(episode: Episode) {
        if (currentAudio.value?.uri == episode.uri) spirc.playerPlayPause() else playEpisode(episode)
    }

    fun playEpisode(episode: Episode) {
        val showUri = episode.showUri.ifBlank { _episodeShowUris.value[episode.uri].orEmpty() }.ifBlank { null }
        playEpisodeFromResumePoint(viewModelScope, spirc, spClient, playbackStateHolder, episode, showUri)
    }

    suspend fun resolveEpisodeDetails(episodeId: String): EpisodeDetails? = withContext(Dispatchers.IO) {
        runCatching {
            val raw = spClient.getEpisodeDetails(episodeId)
            val checked = spClient.checkAndHandleError(raw, "resolveEpisodeDetails:$episodeId")
            EpisodeDetails.fromJson(checked)
        }.getOrNull()
    }
}
