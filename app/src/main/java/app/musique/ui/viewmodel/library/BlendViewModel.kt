package app.musique.ui.viewmodel.library

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.BlendInvitation
import app.musique.core.BlendMember
import app.musique.core.model.Playlist
import app.musique.data.metadata.Metadata
import app.musique.data.repository.PlaylistLibraryChanges
import app.musique.data.repository.SocialRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject

/** A Blend in your library with its members, for the Blends page. */
data class BlendSummary(val playlist: Playlist, val members: List<BlendMember>)

sealed interface InvitationState {
    data object None : InvitationState
    data object Loading : InvitationState
    data class Ready(val invitation: BlendInvitation) : InvitationState
    data class Error(val message: String?) : InvitationState
}

/**
 * The Blend page: create (invite link + share sheet), join from an invite link, and the Blends
 * already in your library.
 */
@HiltViewModel
class BlendViewModel @Inject constructor(
    private val social: SocialRepository,
    private val metadata: Metadata,
) : ViewModel() {
    private val _blends = MutableStateFlow<List<BlendSummary>?>(null)
    val blends: StateFlow<List<BlendSummary>?> = _blends

    private val _invitation = MutableStateFlow<InvitationState>(InvitationState.None)
    val invitation: StateFlow<InvitationState> = _invitation

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 4)
    val events: SharedFlow<Event> = _events

    sealed interface Event {
        data class ShareInvite(val link: String) : Event
        data class OpenBlend(val playlistUri: String) : Event
        data class Failed(val reason: String?) : Event
    }

    private var invitationId: String? = null

    fun load(invitationId: String?) {
        if (invitationId != null && invitationId != this.invitationId) {
            this.invitationId = invitationId
            loadInvitation(invitationId)
        }
        if (_blends.value == null) loadBlends()
    }

    private fun loadInvitation(id: String) {
        viewModelScope.launch {
            _invitation.value = InvitationState.Loading
            runCatching { social.blendInvitation(id) }
                .onSuccess { invitation ->
                    _invitation.value = InvitationState.Ready(invitation)
                    val uri = invitation.playlistUri
                    if (invitation.pageType == BlendInvitation.ALREADY_JOINED && !uri.isNullOrBlank()) {
                        _events.tryEmit(Event.OpenBlend(uri))
                    }
                }
                .onFailure {
                    Log.w(TAG, "invitation unavailable", it)
                    _invitation.value = InvitationState.Error(it.message)
                }
        }
    }

    fun loadBlends() {
        viewModelScope.launch {
            runCatching {
                val uris = metadata.observeLikedPlaylistUris().first()
                val playlists = metadata.observePlaylists(uris).first()
                val candidates = playlists.filter { it.ownerUsername.equals("spotify", ignoreCase = true) }
                val gate = Semaphore(4)
                candidates.map { playlist ->
                    async {
                        gate.withPermit {
                            runCatching { social.playlistFormat(playlist.id) }.getOrNull()
                                ?.takeIf { it.isBlend }
                                ?.let { BlendSummary(playlist, it.members) }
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
            runCatching { social.blendInvite() }
                .onSuccess { _events.tryEmit(Event.ShareInvite(it)) }
                .onFailure { _events.tryEmit(Event.Failed(it.message)) }
            _busy.value = false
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
                    _events.tryEmit(Event.OpenBlend(uri))
                }
                .onFailure { _events.tryEmit(Event.Failed(it.message)) }
            _busy.value = false
        }
    }

    private companion object {
        const val TAG = "BlendViewModel"
    }
}
