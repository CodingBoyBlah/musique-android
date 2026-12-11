package app.musique.ui.viewmodel.detail

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.RadioResult
import app.musique.core.SpClient
import app.musique.core.UserProfile
import app.musique.core.library.LibraryClient
import app.musique.core.library.LibraryKind
import app.musique.core.library.PinResult
import app.musique.core.model.Playlist
import app.musique.core.model.Profile
import app.musique.data.repository.PlaylistLibraryChanges
import app.musique.data.repository.SocialRepository
import app.musique.ui.notifications.InAppNotificationController
import app.musique.ui.viewmodel.library.FolderChoice
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject

data class PlaylistCollaborator(
    val username: String,
    val name: String,
    val imageUrl: String?,
    val isOwner: Boolean,
    val profile: Profile,
)

/**
 * Social and library-integration state for [PlaylistScreen]: collaborators (both joined
 * contributors via `fetchPlaylist` and track adders), pin state, folders, and playlist radio.
 */
@HiltViewModel
class PlaylistSocialViewModel @Inject constructor(
    private val social: SocialRepository,
    private val libraryClient: LibraryClient,
    private val spClient: SpClient,
    private val userProfile: UserProfile,
    private val json: Json,
) : ViewModel() {

    private val _collaborators = MutableStateFlow<List<PlaylistCollaborator>>(emptyList())
    val collaborators: StateFlow<List<PlaylistCollaborator>> = _collaborators

    private val _authorProfiles = MutableStateFlow<Map<String, Profile>>(emptyMap())
    val authorProfiles: StateFlow<Map<String, Profile>> = _authorProfiles

    private val _isPinned = MutableStateFlow(false)
    val isPinned: StateFlow<Boolean> = _isPinned

    private val _folders = MutableStateFlow<List<FolderChoice>>(emptyList())
    val folders: StateFlow<List<FolderChoice>> = _folders

    private val profileCache = LinkedHashMap<String, Profile>()
    private var loadedPinUri: String? = null

    fun loadCollaborators(playlist: Playlist) {
        viewModelScope.launch {
            val remoteMembers = runCatching { social.playlistMembers(playlist.id) }
                .onFailure { Log.w(TAG, "fetchPlaylist members unavailable", it) }
                .getOrDefault(emptyList())

            val rowAddedByIds = playlist.contents
                .map { it.attributes.addedBy }
                .filter { it.isNotBlank() }
                .distinct()

            val orderedIds = buildList {
                if (playlist.ownerUsername.isNotBlank()) add(playlist.ownerUsername)
                remoteMembers.forEach { if (it.username.isNotBlank()) add(it.username) }
                addAll(rowAddedByIds)
            }.distinct()

            val fetchedProfiles = fetchProfiles(orderedIds)
            val remoteById = remoteMembers.associateBy { it.username }

            val merged = orderedIds.map { id ->
                val remote = remoteById[id]
                val fetched = fetchedProfiles[id]
                val displayName = remote?.name?.takeIf { it.isNotBlank() }
                    ?: fetched?.name?.takeIf { it.isNotBlank() }
                    ?: id
                val imageUrl = remote?.imageUrl?.takeIf { it.isNotBlank() }
                    ?: fetched?.imageUrl?.takeIf { it.isNotBlank() }
                val profile = fetched ?: Profile(
                    uri = "spotify:user:$id",
                    name = displayName,
                    imageUrl = imageUrl,
                    followersCount = null,
                    followingCount = null,
                    color = 0,
                    allowFollows = null,
                )
                PlaylistCollaborator(
                    username = id,
                    name = displayName,
                    imageUrl = imageUrl,
                    isOwner = remote?.isOwner == true || id == playlist.ownerUsername,
                    profile = profile,
                )
            }.sortedByDescending { it.isOwner }

            _authorProfiles.value = merged.associate { it.username to it.profile }
            _collaborators.value = merged
        }
    }

    private suspend fun fetchProfiles(ids: List<String>): Map<String, Profile> = coroutineScope {
        val missing = ids.filter { it !in profileCache }
        if (missing.isNotEmpty()) {
            val loaded = missing.map { id ->
                async(Dispatchers.IO) {
                    val raw = runCatching { userProfile.getUserProfile(id) }.getOrNull() ?: return@async null
                    val parsed = runCatching { json.decodeFromString<Profile>(raw) }.getOrNull() ?: return@async null
                    id to parsed
                }
            }.awaitAll().filterNotNull()
            synchronized(profileCache) {
                loaded.forEach { (id, profile) -> profileCache[id] = profile }
            }
        }
        synchronized(profileCache) {
            ids.mapNotNull { id -> profileCache[id]?.let { id to it } }.toMap()
        }
    }

    fun loadPinned(playlistUri: String) {
        if (loadedPinUri == playlistUri) return
        loadedPinUri = playlistUri
        viewModelScope.launch {
            libraryClient.cached(emptyList(), null, null)?.let { cached ->
                _isPinned.value = cached.items.any { it.uri == playlistUri && it.pinned }
            }
            runCatching { libraryClient.page(emptyList(), null, "", null, 0, 50) }
                .onSuccess { page ->
                    _isPinned.value = page.items.any { it.uri == playlistUri && it.pinned }
                }
        }
    }

    fun togglePin(
        playlistUri: String,
        pinnedToast: String,
        unpinnedToast: String,
        limitMessage: (Int) -> String,
    ) {
        val next = !_isPinned.value
        _isPinned.value = next
        viewModelScope.launch {
            when (val result = libraryClient.setPinned(playlistUri, next)) {
                PinResult.Done -> {
                    PlaylistLibraryChanges.emit(PlaylistLibraryChanges.Added(playlistUri))
                    toast(if (next) pinnedToast else unpinnedToast)
                }
                is PinResult.LimitReached -> {
                    _isPinned.value = false
                    toast(limitMessage(result.limit))
                }
                is PinResult.Failed -> {
                    _isPinned.value = !next
                    toast(result.reason)
                }
            }
        }
    }

    fun loadFolders() {
        viewModelScope.launch {
            val result = mutableListOf<FolderChoice>()
            suspend fun walk(folderUri: String?, depth: Int) {
                if (depth > 4) return
                val page = runCatching {
                    libraryClient.page(listOf("Playlists"), "Alphabetical", "", folderUri, 0, 200)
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

    fun moveToFolder(playlistUri: String, folderUri: String?, successMessage: String) {
        viewModelScope.launch {
            runCatching { libraryClient.moveToFolder(playlistUri, folderUri) }
                .onSuccess {
                    PlaylistLibraryChanges.emit(PlaylistLibraryChanges.Added(playlistUri))
                    toast(successMessage)
                }
                .onFailure { toast(it.message ?: "Couldn't move playlist") }
        }
    }

    fun createFolderAndMove(playlistUri: String, folderName: String, successMessage: String) {
        viewModelScope.launch {
            runCatching {
                val uri = libraryClient.createFolder(folderName)
                check(uri.isNotBlank()) { "Couldn't create the folder" }
                libraryClient.moveToFolder(playlistUri, uri)
            }.onSuccess {
                _folders.update { emptyList() }
                PlaylistLibraryChanges.emit(PlaylistLibraryChanges.Added(playlistUri))
                toast(successMessage)
            }.onFailure {
                toast(it.message ?: "Couldn't create the folder")
            }
        }
    }

    suspend fun radioPlaylistUri(playlistUri: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            spClient.getRadioForTrack(playlistUri)
                ?.let { json.decodeFromString<RadioResult>(it) }
                ?.mediaItems?.firstOrNull()?.uri
        }.getOrNull()
    }

    private fun toast(message: String) {
        InAppNotificationController.show(message, durationMillis = 2200L)
    }

    private companion object {
        const val TAG = "PlaylistSocialVM"
    }
}
