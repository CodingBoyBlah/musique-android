package app.musique.ui.viewmodel.detail

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.PlaylistFormatInfo
import app.musique.data.repository.PlaylistEditor
import app.musique.data.repository.SocialRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The playlist page's extras for Spotify's special lists: the format (Blend members, per-song
 * attribution, daylist data), the viewer's own name for "Made for", Blend invites and leaving.
 */
@HiltViewModel
class SpecialPlaylistViewModel @Inject constructor(
    private val social: SocialRepository,
    private val editor: PlaylistEditor,
) : ViewModel() {
    private val _format = MutableStateFlow<PlaylistFormatInfo?>(null)
    val format: StateFlow<PlaylistFormatInfo?> = _format

    private val _viewerName = MutableStateFlow<String?>(null)
    val viewerName: StateFlow<String?> = _viewerName

    private val _viewerUsername = MutableStateFlow("")
    val viewerUsername: StateFlow<String> = _viewerUsername

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _messages = MutableSharedFlow<Message>(extraBufferCapacity = 4)
    val messages: SharedFlow<Message> = _messages

    sealed interface Message {
        data class InviteReady(val link: String) : Message
        data object Left : Message
        data class Failed(val reason: String?) : Message
    }

    private var playlistId: String? = null

    fun load(playlistUri: String) {
        val id = playlistUri.substringAfterLast(':')
        if (playlistId == id && _format.value != null) return
        playlistId = id
        _format.value = social.cachedFormat(id)
        viewModelScope.launch {
            runCatching { social.playlistFormat(id) }
                .onSuccess { _format.value = it }
                .onFailure { Log.w(TAG, "playlist format unavailable", it) }
        }
        viewModelScope.launch {
            runCatching {
                _viewerUsername.value = social.username()
                _viewerName.value = social.profile("").name
            }.onFailure { Log.w(TAG, "own profile unavailable", it) }
        }
    }

    fun refresh() {
        val id = playlistId ?: return
        viewModelScope.launch {
            runCatching { social.playlistFormat(id, force = true) }.onSuccess { _format.value = it }
        }
    }

    fun createBlendInvite() {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            runCatching { social.blendInvite() }
                .onSuccess { _messages.tryEmit(Message.InviteReady(it)) }
                .onFailure { _messages.tryEmit(Message.Failed(it.message)) }
            _busy.value = false
        }
    }

    /** Leaving takes the Blend out of your library; Spotify drops you from its members. */
    fun leaveBlend() {
        val id = playlistId ?: return
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            runCatching { editor.setInLibrary(id, saved = false) }
                .onSuccess { _messages.tryEmit(Message.Left) }
                .onFailure { _messages.tryEmit(Message.Failed(it.message)) }
            _busy.value = false
        }
    }

    private companion object {
        const val TAG = "SpecialPlaylist"
    }
}
