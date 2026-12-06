package app.musique.ui.screens.library.playlist

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import app.musique.R
import app.musique.core.PlaylistFormatInfo
import app.musique.core.model.Playlist
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.components.musique.DetailHeroHeader
import app.musique.ui.components.musique.formatSongCountLabel
import app.musique.ui.notifications.InAppNotificationController
import app.musique.ui.viewmodel.detail.SpecialPlaylistViewModel
import java.util.Date

/** What the playlist page's `header` and row slots get for Blends and Spotify's special lists. */
class SpecialPlaylistSlots(
    val header: (@Composable (playlist: Playlist, artworkUrl: String?) -> Unit)?,
    val rowAccessory: (@Composable (trackUri: String) -> Unit)?,
)

/**
 * Loads the playlist's format and returns the header / row slots for it (null slots keep the
 * standard page). Hosts the Blend member sheet; [onLeft] runs once the viewer left a Blend.
 */
@Composable
fun rememberSpecialPlaylistSlots(
    playlistUri: String,
    onProfileClick: (userUri: String) -> Unit,
    onLeft: () -> Unit,
): SpecialPlaylistSlots {
    val viewModel: SpecialPlaylistViewModel = hiltViewModel()
    val context = LocalContext.current
    LaunchedEffect(playlistUri) { viewModel.load(playlistUri) }

    val info by viewModel.format.collectAsState()
    val viewerName by viewModel.viewerName.collectAsState()
    val viewerUsername by viewModel.viewerUsername.collectAsState()
    val busy by viewModel.busy.collectAsState()
    var showMembers by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { message ->
            when (message) {
                is SpecialPlaylistViewModel.Message.InviteReady -> {
                    InAppNotificationController.show(context.getString(R.string.blend_invite_copied), durationMillis = 2000L)
                    shareBlendInvite(context, message.link)
                }
                SpecialPlaylistViewModel.Message.Left -> {
                    InAppNotificationController.show(context.getString(R.string.blend_left))
                    onLeft()
                }
                is SpecialPlaylistViewModel.Message.Failed -> InAppNotificationController.show(
                    message.reason?.takeIf { it.isNotBlank() } ?: context.getString(R.string.blend_invite_failed)
                )
            }
        }
    }

    val format = info
    if (format?.isBlend == true) {
        if (showMembers) {
            BlendMembersSheet(
                playlistName = format.name,
                info = format,
                inviteBusy = busy,
                onMemberClick = { onProfileClick(it.uri) },
                onInvite = { viewModel.createBlendInvite() },
                onLeave = { viewModel.leaveBlend() },
                onDismiss = { showMembers = false },
            )
        }
        return remember(format) {
            SpecialPlaylistSlots(
                header = { playlist, artworkUrl ->
                    BlendHeader(
                        playlist = playlist,
                        artworkUrl = artworkUrl,
                        info = format,
                        onMembersClick = { showMembers = true },
                        onInviteClick = { viewModel.createBlendInvite() },
                    )
                },
                rowAccessory = { trackUri ->
                    BlendTrackAvatar(trackUri, format) { member -> onProfileClick(member.uri) }
                },
            )
        }
    }

    // Editorial lists (and "This Is") keep the standard hero, which already shows Spotify and the saves.
    val kind = format?.let { SpecialPlaylist.detect(it) }
        ?.takeUnless { it is SpecialPlaylist.Editorial || it is SpecialPlaylist.ThisIs }
    if (kind == null) return remember { SpecialPlaylistSlots(header = null, rowAccessory = null) }
    return remember(format, kind, viewerName, viewerUsername) {
        SpecialPlaylistSlots(
            header = { playlist, artworkUrl ->
                SpecialPlaylistHeader(
                    playlist = playlist,
                    artworkUrl = artworkUrl,
                    kind = kind,
                    info = format,
                    viewerName = viewerName,
                    onCreatorClick = {
                        onProfileClick(
                            if (kind.isPersonal && viewerUsername.isNotBlank()) "spotify:user:$viewerUsername"
                            else "spotify:user:spotify"
                        )
                    },
                )
            },
            rowAccessory = null,
        )
    }
}

/** Personalised and editorial Spotify lists: "Made for <you>" or "Spotify", with the cadence. */
@Composable
fun SpecialPlaylistHeader(
    playlist: Playlist,
    artworkUrl: String?,
    kind: SpecialPlaylist,
    info: PlaylistFormatInfo?,
    viewerName: String?,
    onCreatorClick: () -> Unit,
) {
    val context = LocalContext.current
    val creator = if (kind.isPersonal) {
        viewerName?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.special_made_for, it) }
            ?: stringResource(R.string.special_made_for_you)
    } else {
        stringResource(R.string.special_by_spotify)
    }
    val cadence = when (kind) {
        SpecialPlaylist.Daylist -> info?.expiresAtMillis()
            ?.takeIf { it > System.currentTimeMillis() }
            ?.let { stringResource(R.string.special_daylist_next, DateFormat.getTimeFormat(context).format(Date(it))) }
        is SpecialPlaylist.DailyMix -> stringResource(R.string.special_updates_daily)
        SpecialPlaylist.DiscoverWeekly -> stringResource(R.string.special_updates_monday)
        SpecialPlaylist.ReleaseRadar -> stringResource(R.string.special_updates_friday)
        is SpecialPlaylist.TopSongs -> stringResource(R.string.special_wrapped, kind.year)
        SpecialPlaylist.Radio -> stringResource(R.string.special_radio)
        else -> null
    }
    val typeLabel = if (kind == SpecialPlaylist.Daylist) {
        stringResource(R.string.special_daylist)
    } else {
        stringResource(R.string.detail_playlist_type)
    }
    DetailHeroHeader(
        title = playlist.attributes.name,
        artworkUrl = artworkUrl,
        creatorName = creator,
        metadataLine = listOfNotNull(typeLabel, cadence, formatSongCountLabel(playlist.contents.size))
            .joinToString(" · "),
        description = playlist.attributes.description.stripSpotifyHtml().takeIf { it.isNotBlank() },
        onCreatorClick = onCreatorClick,
        monochrome = LocalUiSettings.current.monochromePlaylists,
    )
}
