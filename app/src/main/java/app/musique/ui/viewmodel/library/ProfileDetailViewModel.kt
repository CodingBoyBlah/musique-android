package app.musique.ui.viewmodel.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.ProfileView
import app.musique.data.repository.CollectionSessionState
import app.musique.data.repository.SocialRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject

sealed class ProfileUiState {
    object Loading : ProfileUiState()
    data class Success(
        val profile: ProfileView,
        val username: String,
        val isCurrentUser: Boolean,
        val isFollowing: Boolean = profile.isFollowing,
        val followersCount: Int = profile.followersCount ?: 0,
        val followingCount: Int = profile.followingCount ?: 0,
    ) : ProfileUiState()

    data class Error(val message: String) : ProfileUiState()
}

/** A user profile from Spotify's `user-profile-view`, with follow, edit and share. */
@HiltViewModel
class ProfileDetailViewModel @Inject constructor(
    private val social: SocialRepository,
    collectionSessions: CollectionSessionState,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    val currentUserId = collectionSessions.current.map { it?.session?.accountId }
    private val followMutex = Mutex()
    private val _uiState = MutableStateFlow<ProfileUiState>(ProfileUiState.Loading)
    val uiState: StateFlow<ProfileUiState> = _uiState

    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving

    private val _messages = MutableSharedFlow<String?>(extraBufferCapacity = 4)

    /** Failure reasons to show (null = a generic failure). */
    val messages: SharedFlow<String?> = _messages

    private var lastUsername: String? = null

    init {
        viewModelScope.launch {
            social.profileChanged.collect { changed ->
                val current = (_uiState.value as? ProfileUiState.Success) ?: return@collect
                if (changed == current.username || current.isCurrentUser) reload()
            }
        }
    }

    fun retry() {
        val username = lastUsername ?: return
        viewModelScope.launch {
            _uiState.value = ProfileUiState.Loading
            load(username, force = true)
        }
    }

    private fun reload() {
        val username = lastUsername ?: return
        viewModelScope.launch { load(username, force = true) }
    }

    suspend fun loadProfile(profileUri: String) {
        val username = profileUri.removePrefix("spotify:user:").substringBefore('?')
        lastUsername = username
        load(username, force = false)
    }

    private suspend fun load(username: String, force: Boolean) {
        try {
            val me = social.username()
            val view = social.profile(username, force)
            val resolved = view.uri.removePrefix("spotify:user:").ifBlank { username }
            _uiState.value = ProfileUiState.Success(
                profile = view,
                username = resolved,
                isCurrentUser = view.isCurrentUser || resolved == me,
            )
            if (resolved != me) refreshFollowState(resolved)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "profile $username unavailable", e)
            if (_uiState.value !is ProfileUiState.Success) {
                _uiState.value = ProfileUiState.Error(e.message ?: "Profile not found")
            }
        }
    }

    private fun refreshFollowState(username: String) {
        viewModelScope.launch {
            try {
                followMutex.withLock {
                    val following = social.isFollowingUser(username)
                    val current = _uiState.value as? ProfileUiState.Success
                    if (current?.username == username) _uiState.value = current.copy(isFollowing = following)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not refresh user follow state", error)
            }
        }
    }

    fun toggleFollow() {
        viewModelScope.launch {
            followMutex.withLock {
                val state = _uiState.value as? ProfileUiState.Success ?: return@withLock
                if (state.isCurrentUser) return@withLock
                val follow = !state.isFollowing
                _uiState.value = state.copy(
                    isFollowing = follow,
                    followersCount = (state.followersCount + if (follow) 1 else -1).coerceAtLeast(0),
                )
                runCatching { social.setFollowingUser(state.username, follow) }.onFailure {
                    Log.w(TAG, "Could not update user follow state", it)
                    val now = _uiState.value as? ProfileUiState.Success
                    if (now?.username == state.username) _uiState.value = state
                    _messages.tryEmit(null)
                }
            }
        }
    }

    /** Saves the name and, when given, a new photo ([removePhoto] goes back to none). */
    fun saveProfile(name: String, photo: Uri?, removePhoto: Boolean, onDone: () -> Unit) {
        val state = _uiState.value as? ProfileUiState.Success ?: return
        if (_saving.value) return
        viewModelScope.launch {
            _saving.value = true
            val result = runCatching {
                val trimmed = name.trim()
                if (trimmed.isNotEmpty() && trimmed != state.profile.name) social.setDisplayName(trimmed)
                when {
                    photo != null -> social.setProfileImage(squareJpeg(photo))
                    removePhoto -> social.setProfileImage(null)
                }
            }
            _saving.value = false
            result.onSuccess {
                onDone()
                reload()
            }.onFailure {
                Log.w(TAG, "profile edit failed", it)
                _messages.tryEmit(it.message)
            }
        }
    }

    /** Center-cropped square JPEG, 300 to 1000 px, as Spotify's photo upload wants. */
    private suspend fun squareJpeg(image: Uri): ByteArray = withContext(Dispatchers.IO) {
        val source = context.contentResolver.openInputStream(image)?.use { BitmapFactory.decodeStream(it) }
            ?: error("Couldn't read that photo")
        val side = minOf(source.width, source.height)
        require(side >= MIN_SIDE) { "Pick a photo at least ${MIN_SIDE}×$MIN_SIDE" }
        val cropped = Bitmap.createBitmap(source, (source.width - side) / 2, (source.height - side) / 2, side, side)
        val target = side.coerceAtMost(MAX_SIDE)
        val scaled = if (target != side) Bitmap.createScaledBitmap(cropped, target, target, true) else cropped
        ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 90, out)
            out.toByteArray()
        }
    }

    private companion object {
        const val TAG = "ProfileDetailViewModel"
        const val MIN_SIDE = 300
        const val MAX_SIDE = 1000
    }
}
