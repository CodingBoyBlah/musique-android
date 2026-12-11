package app.musique.ui

import app.musique.core.model.Artist
import app.musique.core.model.Playlist
import app.musique.core.model.PlaylistFolder
import app.musique.core.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

object GlobalPopupController {
    private val _popups = MutableStateFlow<List<PopupSpec>>(emptyList())
    val popups: StateFlow<List<PopupSpec>> = _popups

    fun show(popup: PopupSpec) {
        _popups.value = _popups.value + popup
    }

    fun dismiss(popupId: String) {
        _popups.value = _popups.value.filterNot { it.id == popupId }
    }

    /** Does nothing if the original popup was dismissed while its request was pending. */
    fun replace(popupId: String, popup: PopupSpec) {
        _popups.update { popups -> popups.map { if (it.id == popupId) popup else it } }
    }

    fun dismissAll() {
        _popups.value = emptyList()
    }

    fun dismiss() {
        _popups.value = _popups.value.dropLast(1)
    }
}

sealed class PopupSpec(
    open val id: String = UUID.randomUUID().toString(),
) {
    data class TrackInfo(
        val track: Track,
        val action: (() -> Unit)? = null,
        val likedTrackIndex: Int? = null,
        val isLiked: Boolean = false,
        /** Set when opened from a playlist you can edit: shows "Remove from this playlist". */
        val onRemoveFromPlaylist: (() -> Unit)? = null,
        /** True when this track is currently hidden inside its playlist/mix context. */
        val isHidden: Boolean = false,
        /** Set in playlist/mix contexts where Spotify allows hiding or unhiding a track. */
        val onToggleHide: (() -> Unit)? = null,
        /** Opened from now playing: adds the sleep timer, like Spotify's now playing menu. */
        val nowPlaying: Boolean = false,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class SleepTimer(
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class Lyrics(
        val track: Track,
        val shouldFollowCurrentTrack: Boolean = true,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class AddToWidgetInfo(
        val track: Track,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class PlaylistInfo(
        val playlist: Playlist,
        val artworkUrl: String?,
        val action: (() -> Unit)? = null,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class ArtistInfo(
        val artist: Artist,
        val isSaved: Boolean = false,
        val onToggleSave: (() -> Unit)? = null,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class AuthResult(
        val isSuccess: Boolean,
        val message: String? = null,
        val errorDetails: String? = null,
        val onDismiss: (() -> Unit)? = null,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class AddToPlaylist(
        val tracks: List<Track>,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class CreatePlaylist(
        /** Songs to put in the new playlist ("New playlist" from the add-to-playlist sheet). */
        val trackUris: List<String> = emptyList(),
        val collaborative: Boolean = false,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class PlaylistInvite(
        val playlistId: String,
        val playlistName: String,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class ModifyPlaylist(
        override val id: String = UUID.randomUUID().toString(),
        val playlistId: String? = null,
        val name: String = "",
        val description: String = "",
        val public: Boolean = true,
        val collaborative: Boolean = false,
    ) : PopupSpec(id)

    data class PlaybackDevices(
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class Jam(
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class JamJoin(
        val token: String,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class CreateFolder(
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data class EditFolder(
        val folder: PlaylistFolder,
        override val id: String = UUID.randomUUID().toString(),
    ) : PopupSpec(id)

    data object NotificationPermission : PopupSpec()

    data object BatteryOptimization : PopupSpec()
}
