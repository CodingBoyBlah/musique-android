package app.musique.ui.viewmodel.library

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.BlendInvitation
import app.musique.core.BlendInvitationMember
import app.musique.core.BlendMember
import app.musique.core.SpotifyLinkResolver
import app.musique.core.library.LibraryClient
import app.musique.core.library.LibraryKind
import app.musique.data.metadata.Metadata
import app.musique.data.repository.PlaylistLibraryChanges
import app.musique.data.repository.SocialRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject

/** A Blend in your library with its members, for the Blends page. */
data class BlendSummary(
    val uri: String,
    val name: String,
    val coverUrl: String?,
    val members: List<BlendMember>,
    val tasteMatch: Int? = null,
)

sealed interface InvitationState {
    data object None : InvitationState
    data object Loading : InvitationState
    data class Ready(val invitation: BlendInvitation) : InvitationState
    data class Error(val message: String?) : InvitationState
}

enum class PendingInvitePhase { Pending, Joined, Expired, Full }

data class PendingInviteUiState(
    val link: String,
    val invitationId: String?,
    val phase: PendingInvitePhase = PendingInvitePhase.Pending,
    val playlistUri: String? = null,
    val members: List<BlendMember> = emptyList(),
    val checking: Boolean = false,
)

@Serializable
private data class StoredPendingBlendInvite(
    val link: String,
    val invitationId: String? = null,
    val playlistUri: String? = null,
    val phase: String = PendingInvitePhase.Pending.name,
    val opened: Boolean = false,
    val createdAtMs: Long = 0L,
)

/**
 * The Blend page: create (invite link + copy/share sheet), live pending/joined invite state,
 * join from an invite link, and the Blends in your library.
 */
@HiltViewModel
class BlendViewModel @Inject constructor(
    private val social: SocialRepository,
    private val metadata: Metadata,
    private val libraryClient: LibraryClient,
    private val json: Json,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val _blends = MutableStateFlow<List<BlendSummary>?>(null)
    val blends: StateFlow<List<BlendSummary>?> = _blends

    private val _invitation = MutableStateFlow<InvitationState>(InvitationState.None)
    val invitation: StateFlow<InvitationState> = _invitation

    private val _pendingInvite = MutableStateFlow<PendingInviteUiState?>(null)
    val pendingInvite: StateFlow<PendingInviteUiState?> = _pendingInvite

    private val _activeInviteSheetLink = MutableStateFlow<String?>(null)
    val activeInviteSheetLink: StateFlow<String?> = _activeInviteSheetLink

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 4)
    val events: SharedFlow<Event> = _events

    sealed interface Event {
        data class OpenBlend(val playlistUri: String) : Event
        data class Failed(val reason: String?) : Event
    }

    private var invitationId: String? = null
    private var pollJob: Job? = null

    init {
        restorePendingInvite()
    }

    fun load(invitationId: String?) {
        if (invitationId != null && invitationId != this.invitationId) {
            this.invitationId = invitationId
            loadInvitation(invitationId)
        } else if (invitationId == null && this.invitationId != null) {
            this.invitationId = null
            _invitation.value = InvitationState.None
        }
        if (_blends.value == null) loadBlends()
        refreshPendingInvite(autoOpenOnJoin = false)
        ensurePolling()
    }

    fun refreshOnResume() {
        val currentId = invitationId
        val invState = (_invitation.value as? InvitationState.Ready)?.invitation
        if (currentId != null && invState?.pageType == BlendInvitation.PENDING_INVITATION) {
            loadInvitation(currentId, silent = true)
        }
        refreshPendingInvite(autoOpenOnJoin = true)
    }

    fun refreshInvitationStatus() {
        val currentId = invitationId ?: return
        loadInvitation(currentId, silent = false)
    }

    private fun loadInvitation(id: String, silent: Boolean = false) {
        viewModelScope.launch {
            if (!silent) _invitation.value = InvitationState.Loading
            runCatching { social.blendInvitation(id) }
                .onSuccess { invitation ->
                    _invitation.value = InvitationState.Ready(invitation)
                    val uri = invitation.playlistUri
                    if (invitation.pageType == BlendInvitation.ALREADY_JOINED && !uri.isNullOrBlank()) {
                        metadata.addLikedPlaylist(uri)
                        PlaylistLibraryChanges.emit(PlaylistLibraryChanges.Added(uri))
                        loadBlends()
                        _events.tryEmit(Event.OpenBlend(uri))
                    } else if (invitation.pageType == BlendInvitation.PENDING_INVITATION) {
                        ensurePolling()
                    }
                }
                .onFailure {
                    Log.w(TAG, "invitation unavailable", it)
                    if (!silent) _invitation.value = InvitationState.Error(it.message)
                }
        }
    }

    fun loadBlends() {
        viewModelScope.launch {
            runCatching {
                val fromLibrary = runCatching {
                    libraryClient.page(listOf("Playlists"), null, "", null, 0, 200).items
                }.getOrElse {
                    libraryClient.cached(listOf("Playlists"), null, null)?.items.orEmpty()
                }.filter {
                    it.kind == LibraryKind.Playlist &&
                        (it.ownerUsername.equals("spotify", ignoreCase = true) ||
                            it.ownerUri.equals("spotify:user:spotify", ignoreCase = true))
                }

                val candidateByUri = linkedMapOf<String, Pair<String, String?>>()
                fromLibrary.forEach { entry ->
                    candidateByUri[entry.uri] = entry.name to entry.imageUrl
                }

                // Also inspect locally tracked liked playlists (covers freshly joined Blends before libraryV3 reflects them).
                val likedUris = metadata.observeLikedPlaylistUris().first()
                val missingLiked = likedUris.filterNot { it in candidateByUri }
                if (missingLiked.isNotEmpty()) {
                    metadata.observePlaylists(missingLiked).first()
                        .filter { it.ownerUsername.equals("spotify", ignoreCase = true) }
                        .forEach { playlist ->
                            val cover = playlist.attributes.pictureId.takeIf { it.isNotBlank() }
                                ?.let { "https://i.scdn.co/image/$it" }
                            candidateByUri[playlist.uri] = playlist.attributes.name to cover
                        }
                }

                val gate = Semaphore(4)
                candidateByUri.entries.map { (uri, meta) ->
                    async {
                        gate.withPermit {
                            runCatching { social.playlistFormat(uri.substringAfterLast(':')) }.getOrNull()
                                ?.takeIf { it.isBlend }
                                ?.let { info ->
                                    BlendSummary(
                                        uri = uri,
                                        name = info.name.ifBlank { meta.first },
                                        coverUrl = meta.second,
                                        members = info.members,
                                        tasteMatch = info.tasteMatch,
                                    )
                                }
                        }
                    }
                }.awaitAll().filterNotNull()
            }.onSuccess { _blends.value = it }
                .onFailure {
                    Log.w(TAG, "blends unavailable", it)
                    _blends.value = emptyList()
                }
        }
    }

    fun createInvite() {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            runCatching {
                val link = social.blendInvite()
                val inviteId = withContext(Dispatchers.IO) {
                    SpotifyLinkResolver.blendInvitationId(link)
                        ?: SpotifyLinkResolver.resolve(link)?.let { SpotifyLinkResolver.blendInvitationId(it) }
                }
                link to inviteId
            }.onSuccess { (link, inviteId) ->
                val stored = StoredPendingBlendInvite(
                    link = link,
                    invitationId = inviteId,
                    phase = PendingInvitePhase.Pending.name,
                    opened = false,
                    createdAtMs = System.currentTimeMillis(),
                )
                saveStoredInvite(stored)
                _pendingInvite.value = PendingInviteUiState(
                    link = link,
                    invitationId = inviteId,
                    phase = PendingInvitePhase.Pending,
                )
                _activeInviteSheetLink.value = link
                ensurePolling()
            }.onFailure {
                _events.tryEmit(Event.Failed(it.message))
            }
            _busy.value = false
        }
    }

    fun dismissInviteSheet() {
        _activeInviteSheetLink.value = null
    }

    fun showInviteSheetForPending() {
        _pendingInvite.value?.link?.let { _activeInviteSheetLink.value = it }
    }

    fun dismissPendingInvite() {
        saveStoredInvite(null)
        _pendingInvite.value = null
        pollJob?.cancel()
    }

    fun refreshPendingInvite(autoOpenOnJoin: Boolean = true) {
        val current = _pendingInvite.value ?: return
        val inviteId = current.invitationId ?: return
        if (current.phase == PendingInvitePhase.Expired || current.phase == PendingInvitePhase.Full) return
        viewModelScope.launch {
            _pendingInvite.value = current.copy(checking = true)
            runCatching { social.blendInvitation(inviteId) }
                .onSuccess { invitation ->
                    applyPendingInvitationUpdate(current.link, inviteId, invitation, autoOpenOnJoin)
                }
                .onFailure {
                    _pendingInvite.value = _pendingInvite.value?.copy(checking = false)
                }
        }
    }

    private suspend fun applyPendingInvitationUpdate(
        link: String,
        inviteId: String,
        invitation: BlendInvitation,
        autoOpenOnJoin: Boolean,
    ) {
        val members = invitation.members.map { it.toBlendMember() }
        val playlistUri = invitation.playlistUri?.takeIf { it.isNotBlank() }
        val phase = when {
            invitation.pageType == BlendInvitation.ALREADY_JOINED && playlistUri != null -> PendingInvitePhase.Joined
            invitation.pageType == BlendInvitation.DELETED -> PendingInvitePhase.Expired
            invitation.pageType == BlendInvitation.MAX_MEMBERS -> PendingInvitePhase.Full
            else -> PendingInvitePhase.Pending
        }
        val previous = loadStoredInvite()
        val alreadyOpened = previous?.opened == true
        val updatedState = PendingInviteUiState(
            link = link,
            invitationId = inviteId,
            phase = phase,
            playlistUri = playlistUri,
            members = members,
            checking = false,
        )
        _pendingInvite.value = updatedState
        saveStoredInvite(
            StoredPendingBlendInvite(
                link = link,
                invitationId = inviteId,
                playlistUri = playlistUri,
                phase = phase.name,
                opened = alreadyOpened || (phase == PendingInvitePhase.Joined && autoOpenOnJoin),
                createdAtMs = previous?.createdAtMs ?: System.currentTimeMillis(),
            )
        )
        if (phase == PendingInvitePhase.Joined && playlistUri != null) {
            metadata.addLikedPlaylist(playlistUri)
            PlaylistLibraryChanges.emit(PlaylistLibraryChanges.Added(playlistUri))
            loadBlends()
            if (autoOpenOnJoin && !alreadyOpened) {
                _activeInviteSheetLink.value = null
                _events.tryEmit(Event.OpenBlend(playlistUri))
            }
        }
    }

    fun join() {
        val id = invitationId ?: return
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            runCatching { social.joinBlend(id) }
                .onSuccess { uri ->
                    metadata.addLikedPlaylist(uri)
                    PlaylistLibraryChanges.emit(PlaylistLibraryChanges.Added(uri))
                    loadBlends()
                    loadInvitation(id, silent = true)
                    _events.tryEmit(Event.OpenBlend(uri))
                }
                .onFailure { _events.tryEmit(Event.Failed(it.message)) }
            _busy.value = false
        }
    }

    suspend fun resolveInvitationIdFromLink(rawLink: String): String? = withContext(Dispatchers.IO) {
        val trimmed = rawLink.trim()
        if (trimmed.isEmpty()) return@withContext null
        SpotifyLinkResolver.blendInvitationId(trimmed)
            ?: if (trimmed.contains("spotify.link", ignoreCase = true)) {
                SpotifyLinkResolver.resolve(trimmed)?.let { SpotifyLinkResolver.blendInvitationId(it) }
            } else null
    }

    private fun ensurePolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (isActive) {
                val pending = _pendingInvite.value
                val inv = (_invitation.value as? InvitationState.Ready)?.invitation
                val shouldPollPending = pending != null &&
                    pending.invitationId != null &&
                    pending.phase == PendingInvitePhase.Pending
                val shouldPollIncoming = invitationId != null &&
                    inv?.pageType == BlendInvitation.PENDING_INVITATION
                if (!shouldPollPending && !shouldPollIncoming) break
                delay(POLL_INTERVAL_MS)
                if (shouldPollPending) refreshPendingInvite(autoOpenOnJoin = true)
                if (shouldPollIncoming) invitationId?.let { loadInvitation(it, silent = true) }
            }
        }
    }

    private fun restorePendingInvite() {
        val stored = loadStoredInvite() ?: return
        val phase = runCatching { PendingInvitePhase.valueOf(stored.phase) }
            .getOrDefault(PendingInvitePhase.Pending)
        _pendingInvite.value = PendingInviteUiState(
            link = stored.link,
            invitationId = stored.invitationId,
            phase = phase,
            playlistUri = stored.playlistUri,
        )
    }

    private fun loadStoredInvite(): StoredPendingBlendInvite? {
        val raw = prefs.getString(KEY_PENDING_INVITE, null) ?: return null
        return runCatching { json.decodeFromString<StoredPendingBlendInvite>(raw) }.getOrNull()
    }

    private fun saveStoredInvite(invite: StoredPendingBlendInvite?) {
        prefs.edit().apply {
            if (invite == null) remove(KEY_PENDING_INVITE)
            else putString(KEY_PENDING_INVITE, json.encodeToString(invite))
        }.apply()
    }

    private fun BlendInvitationMember.toBlendMember() =
        BlendMember(username = username, name = name.ifBlank { null }, imageUrl = imageUrl)

    override fun onCleared() {
        super.onCleared()
        pollJob?.cancel()
    }

    private companion object {
        const val TAG = "BlendViewModel"
        const val PREFS_NAME = "musique_blend_prefs"
        const val KEY_PENDING_INVITE = "pending_invite"
        const val POLL_INTERVAL_MS = 5_000L
    }
}
