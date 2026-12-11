package app.musique.ui.viewmodel.detail

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.R
import app.musique.core.PlaylistPageState
import app.musique.core.SpClient
import app.musique.core.UserProfile
import app.musique.core.model.PlayableAudio
import app.musique.core.model.Playlist
import app.musique.core.model.PlaylistItem
import app.musique.core.model.PlaylistItemAttributes
import app.musique.core.model.Profile
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.core.spirc.SpircController
import app.musique.core.spirc.SpircWrapper
import app.musique.data.dao.LikedDao
import app.musique.data.metadata.Metadata
import app.musique.data.repository.HiddenTracksRepository
import app.musique.data.repository.PlaylistEditor
import app.musique.playback.PlaybackStateHolder
import app.musique.ui.notifications.InAppNotificationController
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream

/** Spotify's playlist sort choices. Custom is the playlist's own order. */
enum class PlaylistSort { Custom, Title, Artist, Album, RecentlyAdded }

/** "Recommended songs" under your own playlist. */
data class PlaylistRecommendations(
    val loading: Boolean = false,
    val trackUris: List<String> = emptyList(),
    val failed: Boolean = false,
)

/** "Add to this playlist" song search. */
data class SongSearch(
    val query: String = "",
    val loading: Boolean = false,
    val trackUris: List<String> = emptyList(),
)

/** Pending cover change from the edit screen. */
sealed interface CoverChange {
    data object Keep : CoverChange
    data object Remove : CoverChange
    data class Replace(val image: Uri) : CoverChange
}

@HiltViewModel
class PlaylistDetailViewModel @Inject constructor(
    private val metadata: Metadata,
    private val playbackStateHolder: PlaybackStateHolder,
    val spirc: SpircWrapper,
    private val spircController: SpircController,
    val userProfile: UserProfile,
    val likedDao: LikedDao,
    val spClient: SpClient,
    private val editor: PlaylistEditor,
    private val hiddenTracksRepository: HiddenTracksRepository,
    @ApplicationContext private val context: Context,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val PLAYLIST_URI_KEY = "playlist_uri"
    private val SORT_KEY = "playlist_sort"

    val json = Json { ignoreUnknownKeys = true }

    val currentAudio: StateFlow<PlayableAudio?> = playbackStateHolder.state
        .map { it.currentAudio }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    val isPlaying: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.isPlaying }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false
        )

    private val _isSaved = MutableStateFlow(false)
    val isSaved: StateFlow<Boolean> = _isSaved

    private val _pageState = MutableStateFlow<PlaylistPageState?>(null)
    /** Ownership, permissions and visibility; null until Spotify answers. */
    val pageState: StateFlow<PlaylistPageState?> = _pageState

    private val _followers = MutableStateFlow<Long?>(null)
    val followers: StateFlow<Long?> = _followers

    private val _username = MutableStateFlow("")
    val username: StateFlow<String> = _username

    private val _sort = MutableStateFlow(
        savedStateHandle.get<String>(SORT_KEY)?.let { runCatching { PlaylistSort.valueOf(it) }.getOrNull() }
            ?: PlaylistSort.Custom
    )
    val sort: StateFlow<PlaylistSort> = _sort

    private val _recommendations = MutableStateFlow(PlaylistRecommendations())
    val recommendations: StateFlow<PlaylistRecommendations> = _recommendations
    private val shownRecommendationIds = linkedSetOf<String>()

    /** Navigation back after the playlist was deleted. */
    private val _closed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val closed: SharedFlow<Unit> = _closed

    /** Edits not yet confirmed by Spotify; a background reload must not overwrite them. */
    private var pendingEdits = 0

    private val _authors = MutableStateFlow<Map<String, Profile>>(emptyMap())
    val authors: StateFlow<Map<String, Profile>> = _authors

    private val _uiState = MutableStateFlow<PlaylistUiState>(PlaylistUiState.Loading)
    val uiState: StateFlow<PlaylistUiState> = _uiState

    private val _trackMetadataMap = mutableStateMapOf<String, Track>()
    val trackMetadataMap: Map<String, Track> = _trackMetadataMap

    private val _trackMetadata = MutableStateFlow<Map<String, Track>>(emptyMap())
    val trackMetadata: StateFlow<Map<String, Track>> = _trackMetadata.asStateFlow()

    val isRefreshing = MutableStateFlow(false)

    val likedTrackIds: StateFlow<Set<String>> =
        likedDao.observeLikedIds()
            .map { it.toHashSet() }
            .distinctUntilChanged()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptySet()
            )

    @OptIn(ExperimentalCoroutinesApi::class)
    val hiddenTrackUris: StateFlow<Set<String>> =
        savedStateHandle.getStateFlow<String?>(PLAYLIST_URI_KEY, null)
            .flatMapLatest { uri ->
                if (uri == null) flowOf(emptySet()) else hiddenTracksRepository.hiddenTracksFor(uri)
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptySet()
            )

    @OptIn(ExperimentalCoroutinesApi::class)
    val isExcludedFromTaste: StateFlow<Boolean> =
        savedStateHandle.getStateFlow<String?>(PLAYLIST_URI_KEY, null)
            .flatMapLatest { uri ->
                if (uri == null) flowOf(false) else hiddenTracksRepository.isExcludedFromTaste(uri)
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = false
            )

    private val currentPlaylist: Playlist?
        get() = (_uiState.value as? PlaylistUiState.Success)?.playlist

    init {
        hiddenTracksRepository.ensureInitialized()
        viewModelScope.launch { _username.value = runCatching { editor.username() }.getOrDefault("") }
    }

    fun loadPlaylist(playlistUri: String, cleanFetch: Boolean, newlyCreated: Boolean = false) {
        val uri = playlistUri.substringAfterLast(":").let { "spotify:playlist:$it" }

        viewModelScope.launch {
            savedStateHandle[PLAYLIST_URI_KEY] = uri
            isRefreshing.value = true
            if (currentPlaylist?.uri != uri) _uiState.value = PlaylistUiState.Loading

            runCatching {
                // The library can acknowledge the new entry before navigation reaches this page.
                // Its Room row still has a local revision until a full Spotify read confirms it.
                val useLocal = !cleanFetch && (newlyCreated || uri in editor.newLibraryPlaylists.value)
                val cached = if (useLocal) metadata.observePlaylist(uri).first() else null
                cached ?: metadata.getPlaylistMetadata(uri, !cleanFetch)
                    ?: throw IllegalStateException("Couldn't load this playlist")
            }.onSuccess { playlist ->
                isRefreshing.value = false
                if (pendingEdits == 0) _uiState.value = PlaylistUiState.Success(playlist)
                checkIsSaved(uri)
                loadPageState(playlist)
            }.onFailure { e ->
                isRefreshing.value = false
                if (currentPlaylist == null) {
                    _uiState.value = PlaylistUiState.Error(e.message ?: "Unknown error")
                }
            }
        }
    }

    private fun loadPageState(playlist: Playlist) {
        viewModelScope.launch {
            val state = runCatching { editor.pageState(playlist.id) }
                .onSuccess { state ->
                    _pageState.value = state
                    _isSaved.value = state.inLibrary || playlist.uri in editor.newLibraryPlaylists.value
                }
                .onFailure { Log.w(TAG, "playlist state unavailable", it) }
                .getOrNull()
            val canEdit = if (state != null) {
                state.isOwner || state.canEditItems
            } else {
                playlist.uri in editor.newLibraryPlaylists.value ||
                    (_username.value.isNotBlank() && _username.value == playlist.ownerUsername)
            }
            if (canEdit && _recommendations.value.trackUris.isEmpty()) {
                loadRecommendations(refresh = false)
            }
        }
        viewModelScope.launch {
            _followers.value = runCatching { editor.followers(playlist.id) }.getOrNull()
        }
    }

    fun refreshPageStateIfMissing() {
        if (_pageState.value == null) {
            currentPlaylist?.let { loadPageState(it) }
        }
    }

    /** Re-reads Spotify's copy without the loading skeleton, once local edits have settled. */
    private fun reloadQuietly() {
        val uri = currentPlaylist?.uri ?: return
        viewModelScope.launch {
            val fresh = runCatching { metadata.getPlaylistMetadata(uri, true) }.getOrNull() ?: return@launch
            if (pendingEdits == 0) _uiState.value = PlaylistUiState.Success(fresh)
        }
    }

    private fun checkIsSaved(playlistUri: String) {
        viewModelScope.launch {
            _isSaved.value = metadata.isLikedPlaylist(playlistUri)
        }
    }

    fun retry() {
        val uri = savedStateHandle.get<String>(PLAYLIST_URI_KEY)
        if (uri != null) {
            viewModelScope.launch {
                spircController.restartAndAwaitReady("playlist retry")
                loadPlaylist(uri, true)
            }
        }
    }

    fun refresh() {
        val uri = currentPlaylist?.uri ?: savedStateHandle.get<String>(PLAYLIST_URI_KEY)
        viewModelScope.launch { hiddenTracksRepository.refresh(force = true) }
        if (uri != null) loadPlaylist(uri, true)
        else _uiState.value = PlaylistUiState.Error("No playlist loaded to refresh")
    }

    fun toggleHideTrack(trackUri: String) {
        val uri = currentPlaylist?.uri ?: savedStateHandle.get<String>(PLAYLIST_URI_KEY) ?: return
        val nextHidden = trackUri !in hiddenTrackUris.value
        viewModelScope.launch {
            hiddenTracksRepository.setTrackHidden(uri, trackUri, nextHidden)
                .onSuccess {
                    toast(
                        context.getString(
                            if (nextHidden) R.string.track_hidden_updated
                            else R.string.track_unhidden_updated
                        )
                    )
                }
                .onFailure { toast(it.message ?: "Couldn't update hidden song") }
        }
    }

    fun toggleExcludeFromTaste() {
        val uri = currentPlaylist?.uri ?: savedStateHandle.get<String>(PLAYLIST_URI_KEY) ?: return
        val nextExcluded = !isExcludedFromTaste.value
        viewModelScope.launch {
            hiddenTracksRepository.setPlaylistExcludedFromTaste(uri, nextExcluded)
                .onSuccess {
                    toast(
                        context.getString(
                            if (nextExcluded) R.string.playlist_taste_excluded_toast
                            else R.string.playlist_taste_included_toast
                        )
                    )
                }
                .onFailure { toast(it.message ?: "Couldn't update taste profile") }
        }
    }

    // ---- library -------------------------------------------------------------------------

    /** Save / remove someone else's playlist from Your Library. */
    fun toggleSave() {
        val playlist = currentPlaylist ?: return
        val wasSaved = _isSaved.value
        _isSaved.value = !wasSaved
        _pageState.update { it?.copy(inLibrary = !wasSaved) }
        viewModelScope.launch {
            runCatching { editor.setInLibrary(playlist.id, !wasSaved) }
                .onSuccess {
                    toast(if (wasSaved) "Removed from Your Library" else "Added to Your Library")
                }
                .onFailure {
                    _isSaved.value = wasSaved
                    _pageState.update { state -> state?.copy(inLibrary = wasSaved) }
                    toast(it.message ?: "Couldn't update Your Library")
                }
        }
    }

    /** Deleting your own playlist: it leaves your library and profile, as in Spotify. */
    fun deletePlaylist() {
        val playlist = currentPlaylist ?: return
        viewModelScope.launch {
            runCatching { editor.setInLibrary(playlist.id, false) }
                .onSuccess {
                    _isSaved.value = false
                    toast("Playlist deleted")
                    _closed.tryEmit(Unit)
                }
                .onFailure { toast(it.message ?: "Couldn't delete the playlist") }
        }
    }

    // ---- edits ---------------------------------------------------------------------------

    /**
     * Keeps the rows at [keep] (indices into the current contents) in that order. Shown at once,
     * rolled back with a message if Spotify refuses.
     */
    fun applyEdit(keep: List<Int>) {
        val before = currentPlaylist ?: return
        if (keep == before.contents.indices.toList()) return
        val after = before.copy(contents = keep.map { before.contents[it] }, length = keep.size)
        _uiState.value = PlaylistUiState.Success(after)
        pendingEdits++
        viewModelScope.launch {
            val result = runCatching { editor.applyEdit(before, keep) }
            pendingEdits--
            result.onSuccess { reloadQuietly() }
                .onFailure {
                    Log.w(TAG, "playlist edit failed", it)
                    if (pendingEdits == 0) _uiState.value = PlaylistUiState.Success(before)
                    toast(it.message ?: "Couldn't change the playlist")
                    reloadQuietly()
                }
        }
    }

    /** "Remove from this playlist" for one row (its index in the playlist's own order). */
    fun removeRow(index: Int) {
        val playlist = currentPlaylist ?: return
        if (index !in playlist.contents.indices) return
        applyEdit(playlist.contents.indices.filter { it != index })
        toast("Removed from ${playlist.attributes.name}")
    }

    fun addTracks(uris: List<String>) {
        val before = currentPlaylist ?: return
        val fresh = uris.distinct()
        if (fresh.isEmpty()) return
        val account = _username.value
        val now = System.currentTimeMillis()
        val added = fresh.map { uri ->
            PlaylistItem(
                id = uri.substringAfterLast(":"),
                uri = uri,
                attributes = PlaylistItemAttributes(addedBy = account, timestamp = now, seenAt = 0L, isPublic = false),
            )
        }
        _uiState.value = PlaylistUiState.Success(
            before.copy(contents = before.contents + added, length = before.length + added.size)
        )
        _recommendations.update { it.copy(trackUris = it.trackUris - fresh.toSet()) }
        pendingEdits++
        viewModelScope.launch {
            val result = runCatching { editor.addTracks(before.id, fresh) }
            pendingEdits--
            result.onSuccess {
                toast(if (fresh.size == 1) "Added to ${before.attributes.name}" else "Added ${fresh.size} songs")
                reloadQuietly()
            }.onFailure {
                if (pendingEdits == 0) _uiState.value = PlaylistUiState.Success(before)
                toast(it.message ?: "Couldn't add to the playlist")
            }
        }
    }

    /** Name, description and cover from the edit screen, plus the reordered / removed rows. */
    fun saveEdits(name: String, description: String, keep: List<Int>, cover: CoverChange) {
        val before = currentPlaylist ?: return
        val trimmedName = name.trim().ifBlank { before.attributes.name }
        val trimmedDescription = description.trim()
        val itemsChanged = keep != before.contents.indices.toList()
        val detailsChanged = trimmedName != before.attributes.name ||
            trimmedDescription != before.attributes.description
        if (!itemsChanged && !detailsChanged && cover == CoverChange.Keep) return

        val optimistic = before.copy(
            contents = if (itemsChanged) keep.map { before.contents[it] } else before.contents,
            length = if (itemsChanged) keep.size else before.length,
            attributes = if (detailsChanged) {
                before.attributes.copy(name = trimmedName, description = trimmedDescription)
            } else before.attributes,
        )
        _uiState.value = PlaylistUiState.Success(optimistic)

        viewModelScope.launch {
            pendingEdits++
            try {
                if (itemsChanged) {
                    runCatching { editor.applyEdit(before, keep) }
                        .onFailure {
                            Log.w(TAG, "playlist edit failed", it)
                            toast(it.message ?: "Couldn't change the playlist")
                        }
                }
                if (detailsChanged) {
                    runCatching {
                        val visibility = _pageState.value?.isPublic ?: editor.pageState(before.id).isPublic
                        val collaborative = before.attributes.isCollaborative
                        editor.updateDetails(
                            before.id,
                            trimmedName,
                            trimmedDescription,
                            visibility && !collaborative,
                            collaborative,
                        )
                    }.onFailure {
                        toast(it.message ?: "Couldn't save the playlist")
                    }
                }
                when (cover) {
                    CoverChange.Keep -> Unit
                    CoverChange.Remove -> {
                        _coverBusy.value = true
                        runCatching { editor.removePicture(before.id) }
                            .onFailure { toast(it.message ?: "Couldn't remove the cover") }
                        _coverBusy.value = false
                    }
                    is CoverChange.Replace -> {
                        _coverBusy.value = true
                        runCatching {
                            val jpeg = withContext(Dispatchers.IO) { squareJpeg(cover.image) }
                            editor.setPicture(before.id, jpeg)
                        }.onFailure {
                            Log.w(TAG, "cover upload failed", it)
                            toast(it.message ?: "Couldn't change the cover")
                        }
                        _coverBusy.value = false
                    }
                }
            } finally {
                pendingEdits--
                reloadQuietly()
            }
        }
    }

    /** [isPublic] null keeps the current visibility (read from Spotify if not known yet). */
    private fun updateDetails(
        name: String,
        description: String,
        isPublic: Boolean?,
        collaborative: Boolean,
        successMessage: String? = null,
    ) {
        val before = currentPlaylist ?: return
        val beforeState = _pageState.value
        val after = before.copy(
            attributes = before.attributes.copy(
                name = name,
                description = description,
                isCollaborative = collaborative,
            )
        )
        _uiState.value = PlaylistUiState.Success(after)
        if (isPublic != null) _pageState.update { it?.copy(isPublic = isPublic) }
        pendingEdits++
        viewModelScope.launch {
            val result = runCatching {
                val visibility = isPublic ?: beforeState?.isPublic ?: editor.pageState(before.id).isPublic
                editor.updateDetails(before.id, name, description, visibility && !collaborative, collaborative)
            }
            pendingEdits--
            result.onSuccess {
                if (successMessage != null) toast(successMessage)
                reloadQuietly()
                runCatching { editor.pageState(before.id) }
                    .onSuccess { freshState ->
                        _pageState.value = freshState
                        _isSaved.value = freshState.inLibrary || before.uri in editor.newLibraryPlaylists.value
                    }
            }.onFailure {
                val current = currentPlaylist
                if (current != null) {
                    _uiState.value = PlaylistUiState.Success(current.copy(attributes = before.attributes))
                }
                _pageState.value = beforeState
                toast(it.message ?: "Couldn't save the playlist")
            }
        }
    }

    fun setPublic(isPublic: Boolean) {
        val playlist = currentPlaylist ?: return
        updateDetails(
            name = playlist.attributes.name,
            description = playlist.attributes.description,
            isPublic = isPublic,
            collaborative = playlist.attributes.isCollaborative && !isPublic,
            successMessage = if (isPublic) "Playlist is now public" else "Playlist is now private",
        )
    }

    /** Collaborative playlists are always private on Spotify. */
    fun setCollaborative(collaborative: Boolean) {
        val playlist = currentPlaylist ?: return
        updateDetails(
            name = playlist.attributes.name,
            description = playlist.attributes.description,
            isPublic = if (collaborative) false else null,
            collaborative = collaborative,
            successMessage = if (collaborative) "Playlist is now collaborative" else "Playlist is no longer collaborative",
        )
    }

    suspend fun inviteLink(): String? {
        val playlist = currentPlaylist ?: return null
        return runCatching { editor.inviteLink(playlist.id) }
            .onFailure { toast(it.message ?: "Couldn't create an invite link") }
            .getOrNull()
    }

    private val _coverBusy = MutableStateFlow(false)
    val coverBusy: StateFlow<Boolean> = _coverBusy

    private fun setCover(image: Uri) {
        val playlist = currentPlaylist ?: return
        viewModelScope.launch {
            _coverBusy.value = true
            val result = runCatching {
                val jpeg = withContext(Dispatchers.IO) { squareJpeg(image) }
                editor.setPicture(playlist.id, jpeg)
            }
            _coverBusy.value = false
            result.onSuccess { pictureId ->
                currentPlaylist?.let {
                    _uiState.value = PlaylistUiState.Success(
                        it.copy(attributes = it.attributes.copy(pictureId = pictureId))
                    )
                }
            }.onFailure {
                Log.w(TAG, "cover upload failed", it)
                toast(it.message ?: "Couldn't change the cover")
            }
        }
    }

    private fun removeCover() {
        val playlist = currentPlaylist ?: return
        viewModelScope.launch {
            _coverBusy.value = true
            val result = runCatching { editor.removePicture(playlist.id) }
            _coverBusy.value = false
            result.onSuccess {
                currentPlaylist?.let {
                    _uiState.value = PlaylistUiState.Success(
                        it.copy(attributes = it.attributes.copy(pictureId = ""))
                    )
                }
            }.onFailure { toast(it.message ?: "Couldn't remove the cover") }
        }
    }

    /** Center-cropped square JPEG, at most 640 px, the way Spotify's apps upload covers. */
    private fun squareJpeg(image: Uri): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(image)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val shortest = minOf(bounds.outWidth, bounds.outHeight)
        if (shortest <= 0) throw IllegalStateException("That image can't be read")
        var sample = 1
        while (shortest / (sample * 2) >= COVER_SIZE) sample *= 2
        val decoded = context.contentResolver.openInputStream(image)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalStateException("That image can't be read")
        val side = minOf(decoded.width, decoded.height)
        val cropped = Bitmap.createBitmap(decoded, (decoded.width - side) / 2, (decoded.height - side) / 2, side, side)
        val scaled = if (side > COVER_SIZE) Bitmap.createScaledBitmap(cropped, COVER_SIZE, COVER_SIZE, true) else cropped
        var quality = 90
        while (true) {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= MAX_COVER_BYTES || quality <= 40) return out.toByteArray()
            quality -= 15
        }
    }

    // ---- recommendations ---------------------------------------------------------------

    fun loadRecommendations(refresh: Boolean) {
        val playlist = currentPlaylist ?: return
        if (_recommendations.value.loading) return
        _recommendations.update { it.copy(loading = true, failed = false) }
        viewModelScope.launch {
            if (!refresh) shownRecommendationIds.clear()
            val skip = shownRecommendationIds + playlist.contents.map { it.id }
            runCatching { editor.recommendations(playlist.id, skip, RECOMMENDATION_COUNT) }
                .onSuccess { uris ->
                    val inPlaylist = playlist.contents.map { it.uri }.toSet()
                    val fresh = uris.filterNot { it in inPlaylist }.take(RECOMMENDATION_PAGE)
                    shownRecommendationIds += fresh.map { it.substringAfterLast(":") }
                    _recommendations.value = PlaylistRecommendations(trackUris = fresh)
                    preload(fresh)
                }
                .onFailure {
                    Log.w(TAG, "playlist recommendations unavailable", it)
                    _recommendations.value = PlaylistRecommendations(failed = true)
                }
        }
    }

    // ---- adding songs ----------------------------------------------------------------------

    private val _songSearch = MutableStateFlow(SongSearch())
    val songSearch: StateFlow<SongSearch> = _songSearch
    private var searchJob: Job? = null

    fun searchSongs(query: String) {
        searchJob?.cancel()
        if (query.isBlank()) {
            _songSearch.value = SongSearch()
            return
        }
        _songSearch.update { it.copy(query = query, loading = true) }
        searchJob = viewModelScope.launch {
            delay(300)
            val uris = runCatching {
                withContext(Dispatchers.IO) { spClient.search(query, "track", 0, 30).toList() }
            }.getOrDefault(emptyList()).filter { it.startsWith("spotify:track:") }
            preload(uris)
            _songSearch.value = SongSearch(query = query, loading = false, trackUris = uris)
        }
    }

    // ---- sorting, search, queue ----------------------------------------------------------

    fun setSort(sort: PlaylistSort) {
        _sort.value = sort
        savedStateHandle[SORT_KEY] = sort.name
        if (sort != PlaylistSort.Custom) loadAllTracks()
    }

    /** Title / artist / album sorting and search need every row's metadata, not just visible ones. */
    fun loadAllTracks() {
        val playlist = currentPlaylist ?: return
        preload(playlist.contents.map { it.uri })
    }

    /** Every song of the playlist in its own order, fetching what isn't loaded yet. */
    suspend fun allTracks(): List<Track> {
        val playlist = currentPlaylist ?: return emptyList()
        val missing = playlist.contents.map { it.uri }.distinct()
            .filter { getTrackState(it) == null && it.startsWith("spotify:track:") }
        missing.chunked(100).forEach { chunk ->
            val fetched = runCatching {
                withContext(Dispatchers.IO) { metadata.getTrackMetadata(chunk) }
            }.getOrDefault(emptyList())
            fetched.forEach { _trackMetadataMap[it.uri] = it }
            _trackMetadata.update { current -> current + fetched.associateBy { it.uri } }
        }
        return playlist.contents.mapNotNull { getTrackState(it.uri) }
    }

    private fun preload(uris: List<String>) {
        val missing = uris.distinct().filter { getTrackState(it) == null && it.startsWith("spotify:track:") }
        if (missing.isEmpty()) return
        viewModelScope.launch {
            missing.chunked(100).forEach { chunk ->
                val fetched = runCatching {
                    withContext(Dispatchers.IO) { metadata.getTrackMetadata(chunk) }
                }.getOrDefault(emptyList())
                if (fetched.isNotEmpty()) {
                    fetched.forEach { _trackMetadataMap[it.uri] = it }
                    _trackMetadata.update { current -> current + fetched.associateBy { it.uri } }
                }
            }
        }
    }

    /** Rows in display order for [sort], each keeping its index in the playlist's own order. */
    fun sortedRows(rows: List<PlaylistRow>, sort: PlaylistSort, tracks: Map<String, Track>): List<PlaylistRow> =
        when (sort) {
            PlaylistSort.Custom -> rows
            PlaylistSort.Title -> rows.sortedBy { tracks[it.trackUri]?.name?.lowercase() ?: "￿" }
            PlaylistSort.Artist -> rows.sortedWith(
                compareBy<PlaylistRow> { tracks[it.trackUri]?.artists?.firstOrNull()?.name?.lowercase() ?: "￿" }
                    .thenBy { tracks[it.trackUri]?.album?.name?.lowercase() ?: "" }
            )
            PlaylistSort.Album -> rows.sortedWith(
                compareBy<PlaylistRow> { tracks[it.trackUri]?.album?.name?.lowercase() ?: "￿" }
                    .thenBy { it.index }
            )
            PlaylistSort.RecentlyAdded -> rows.sortedByDescending { it.addedAt }
        }

    fun addToQueue(uris: List<String>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            uris.forEach { spirc.addToQueue(it) }
        }
        toast(if (uris.size == 1) "Added to queue" else "Added ${uris.size} songs to queue")
    }

    private fun toast(message: String) {
        InAppNotificationController.show(message, durationMillis = 2200L)
    }

    // ---- rows and metadata ---------------------------------------------------------------

    fun trackFlow(uri: String): Flow<Track?> =
        trackMetadata
            .map { it[uri] }
            .distinctUntilChanged()

    fun getTrackState(uri: String): Track? =
        _trackMetadataMap[uri] ?: trackMetadata.value[uri]

    suspend fun getOrLoadTrack(uri: String): Track? {
        _trackMetadataMap[uri]?.let { return it }
        trackMetadata.value[uri]?.let { return it }

        val fetched = withContext(Dispatchers.IO) {
            metadata.getTrackMetadata(listOf(uri)).firstOrNull()
        } ?: return null

        _trackMetadataMap[uri] = fetched
        _trackMetadata.update { current -> current + (uri to fetched) }

        return fetched
    }

    /** Keys stay stable across removals and moves: the URI plus which occurrence of it this is. */
    fun buildPlaylistRows(playlist: Playlist): List<PlaylistRow> {
        val seen = HashMap<String, Int>()
        return playlist.contents.mapIndexed { index, item ->
            val occurrence = (seen[item.uri] ?: 0) + 1
            seen[item.uri] = occurrence
            PlaylistRow(
                key = "${item.uri}#$occurrence",
                trackUri = item.uri,
                addedBy = item.attributes.addedBy,
                index = index,
                addedAt = item.attributes.timestamp,
            )
        }
    }

    suspend fun getArtworkUrl(playlist: Playlist): String {
        return playlist.getCover(metadata) ?: "unknown cover"
    }

    /** The owner first, then everyone who added songs. */
    suspend fun getAuthors(playlist: Playlist): List<Profile> = coroutineScope {
        val ids = (listOf(playlist.ownerUsername) + playlist.contents.map { it.attributes.addedBy })
            .filter { it.isNotBlank() }
            .distinct()

        ids.map { id ->
            async(Dispatchers.IO) {
                _authors.value[id]?.let { return@async it }

                val jsonRaw = try {
                    userProfile.getUserProfile(id)
                } catch (e: Exception) {
                    Log.w(TAG, "profile $id unavailable", e)
                    null
                } ?: return@async null

                val profile = try {
                    json.decodeFromString<Profile>(jsonRaw)
                } catch (e: Exception) {
                    Log.w(TAG, "profile $id unreadable", e)
                    return@async null
                }

                _authors.update { current -> current + (id to profile) }

                profile
            }
        }.awaitAll()
            .filterNotNull()
    }

    fun setAudio(audio: PlayableAudio) {
        playbackStateHolder.setAudio(audio)
    }

    private companion object {
        const val TAG = "PlaylistDetail"
        const val COVER_SIZE = 640
        const val MAX_COVER_BYTES = 256 * 1024
        const val RECOMMENDATION_COUNT = 30
        const val RECOMMENDATION_PAGE = 10
    }
}

data class PlaylistRow(
    val key: String,
    val trackUri: String,
    val addedBy: String,
    /** Position in the playlist's own (custom) order. */
    val index: Int = 0,
    val addedAt: Long = 0L,
)

sealed interface PlaylistUiState {
    object Loading : PlaylistUiState
    data class Success(val playlist: Playlist?) : PlaylistUiState
    data class Error(val error: String) : PlaylistUiState
}
