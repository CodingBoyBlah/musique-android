package app.musique.ui.components

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.musique.R
import app.musique.core.model.OutifyUri
import app.musique.core.model.Track
import app.musique.core.model.toOutifyUri
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.bottomsheet.account.AuthResultBottomSheet
import app.musique.ui.components.bottomsheet.artist.ArtistInfoBottomSheet
import app.musique.ui.components.bottomsheet.jam.JamManageBottomSheet
import app.musique.ui.components.bottomsheet.jam.JoinJamBottomSheet
import app.musique.ui.components.bottomsheet.permissions.BatteryOptimizationBottomSheet
import app.musique.ui.components.bottomsheet.permissions.NotificationPermissionBottomSheet
import app.musique.ui.components.bottomsheet.playback.LyricsBottomSheet
import app.musique.ui.components.bottomsheet.playback.PlaybackDevicesBottomSheet
import app.musique.ui.components.bottomsheet.playlist.AddToPlaylistBottomSheet
import app.musique.ui.components.bottomsheet.playlist.CreatePlaylistBottomSheet
import app.musique.ui.components.bottomsheet.playlist.PlaylistInfoBottomSheet
import app.musique.ui.components.bottomsheet.playlist.PlaylistInviteBottomSheet
import app.musique.ui.components.bottomsheet.track.TrackInfoBottomSheet
import app.musique.ui.components.bottomsheet.widget.AddToWidgetBottomSheet
import app.musique.ui.components.navigation.Route
import app.musique.ui.viewmodel.bottomsheet.AddToPlaylistViewModel
import app.musique.ui.viewmodel.bottomsheet.AddToWidgetViewModel
import app.musique.ui.viewmodel.bottomsheet.CreatePlaylistViewModel
import app.musique.ui.viewmodel.bottomsheet.JamInfoViewModel
import app.musique.ui.viewmodel.bottomsheet.LyricsViewModel
import app.musique.ui.viewmodel.bottomsheet.PlaybackDevicesViewModel
import app.musique.ui.viewmodel.bottomsheet.PlaylistInviteViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalPopupHost(
    backStack: NavBackStack<NavKey>,
    addToQueue: (OutifyUri) -> Unit,
    playNext: (OutifyUri) -> Unit,
    startRadio: (Track) -> Unit,
    openRadio: (Track) -> Unit,
    addToPlaylist: (Track) -> Unit,
    toggleLike: (OutifyUri) -> Unit,
    observeTrackLiked: (String) -> Flow<Boolean>,

    addToPlaylistViewModel: AddToPlaylistViewModel,
    createPlaylistViewModel: CreatePlaylistViewModel,
    playbackDevicesViewModel: PlaybackDevicesViewModel,
    addToWidgetViewModel: AddToWidgetViewModel,
) {
    val popups by GlobalPopupController.popups.collectAsState()
    val scope = rememberCoroutineScope()

    popups.forEach { popup ->
        key(popup.id) {
        when (popup) {
            is PopupSpec.TrackInfo -> {
                val trackUri = popup.track.toOutifyUri()
                val isLiked by remember(trackUri) { observeTrackLiked(trackUri.id) }.collectAsState(initial = null)
                LaunchedEffect(trackUri, isLiked) {
                    isLiked?.let { Log.d("TrackInfoSheet", "${popup.track.uri} isLiked=$it, nowPlaying=${popup.nowPlaying}") }
                }
                TrackInfoBottomSheet(
                    track = popup.track,
                    likedTrackIndex = popup.likedTrackIndex,
                    isLiked = isLiked,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                    onArtworkClick = {
                        val albumUri = popup.track.album?.uri
                        if (albumUri != null) {
                            backStack.add(Route.AlbumScreen(albumUri))
                        } else {
                            backStack.add(Route.TrackScreen(popup.track.uri))
                        }
                        popup.action?.invoke()
                    },
                    onArtistClick = { artist ->
                        backStack.add(Route.ArtistScreen(artist.uri))
                        popup.action?.invoke()
                    },
                    onOpenAlbum = {
                        val albumUri = popup.track.album?.uri
                        if (albumUri != null) {
                            backStack.add(Route.AlbumScreen(albumUri))
                        } else {
                            backStack.add(Route.TrackScreen(popup.track.uri))
                        }
                        popup.action?.invoke()
                    },
                    onOpenArtist = {
                        backStack.add(Route.ArtistScreen(popup.track.artists.first().uri))
                        popup.action?.invoke()
                    },
                    onAddToQueue = { addToQueue(popup.track.toOutifyUri()) },
                    onPlayNext = { playNext(popup.track.toOutifyUri()) },
                    onAddToPlaylist = { addToPlaylist(popup.track) },
                    onToggleLike = { toggleLike(trackUri) },
                    onStartRadio = { startRadio(popup.track) },
                    onOpenRadio = {
                        openRadio(popup.track)
                        popup.action?.invoke()
                    },
                    onScrollToLiked = {
                        scope.launch {
                            popup.action?.invoke()
                            backStack.add(
                                Route.LikedScreen(
                                    scrollToIndex = popup.likedTrackIndex ?: -1
                                )
                            )
                            GlobalPopupController.dismiss(popup.id)
                        }
                    },
                    onAddToWidget = {
                        scope.launch {
                            GlobalPopupController.show(PopupSpec.AddToWidgetInfo(popup.track))
                        }
                    },
                    onRemoveFromPlaylist = popup.onRemoveFromPlaylist,
                    isHidden = popup.isHidden,
                    onToggleHide = popup.onToggleHide,
                    onSleepTimer = if (popup.nowPlaying) {
                        { GlobalPopupController.show(PopupSpec.SleepTimer()) }
                    } else null,
                    onViewCredits = if (popup.track.uri.startsWith("spotify:track:")) {
                        {
                            backStack.add(Route.TrackCreditsScreen(popup.track.uri))
                            popup.action?.invoke()
                        }
                    } else null,
                )
            }

            is PopupSpec.SleepTimer -> {
                app.musique.ui.components.bottomsheet.playback.SleepTimerBottomSheet(
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.Lyrics -> {
                val lyricsViewModel: LyricsViewModel = hiltViewModel()

                LaunchedEffect(popup.id) {
                    lyricsViewModel.loadLyrics(popup.track, popup.shouldFollowCurrentTrack)
                }

                LyricsBottomSheet(
                    viewModel = lyricsViewModel,
                    onDismissRequest = { GlobalPopupController.dismiss(popup.id) },
                    onPlayPause = { lyricsViewModel.playPause() },
                    onSkipNext = { lyricsViewModel.skipNext() },
                    onSkipPrevious = { lyricsViewModel.skipPrevious() },
                    onSeek = { lyricsViewModel.seekTo(it) },
                    onSeekToTimestamp = { timestamp ->
                        lyricsViewModel.seekTo(timestamp)
                    },
                )
            }

            is PopupSpec.AddToWidgetInfo -> {
                AddToWidgetBottomSheet(
                    track = popup.track,
                    viewModel = addToWidgetViewModel,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.PlaylistInfo -> {
                val username by addToPlaylistViewModel.username.collectAsState()
                PlaylistInfoBottomSheet(
                    isOwner = username.isNotBlank() && popup.playlist.ownerUsername == username,
                    onRemoveFromLibrary = {
                        addToPlaylistViewModel.removeFromLibrary(
                            popup.playlist,
                            deleting = popup.playlist.ownerUsername == username,
                        )
                    },
                    playlist = popup.playlist,
                    artworkUrl = popup.artworkUrl,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                    onOpenPlaylist = {
                        backStack.add(Route.PlaylistScreen(popup.playlist.uri))
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onOpenCreator = {
                        backStack.add(
                            Route.ProfileScreen(
                                popup.playlist.uri.substringBefore(":").let { "spotify:user:$it" })
                        )
                        GlobalPopupController.dismiss(popup.id)
                    },

                    onAddToQueue = { addToQueue(popup.playlist.toOutifyUri()) },
                    onPlayNext = { playNext(popup.playlist.toOutifyUri()) },
                    onToggleLike = { toggleLike(popup.playlist.toOutifyUri()) },
                )
            }

            is PopupSpec.ArtistInfo -> {
                ArtistInfoBottomSheet(
                    artist = popup.artist,
                    isSaved = popup.isSaved,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                    onToggleSave = {
                        popup.onToggleSave?.invoke()
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onAddToQueue = { addToQueue(popup.artist.toOutifyUri()) },
                    onPlayNext = { playNext(popup.artist.toOutifyUri()) },
                    onOpenArtist = {
                        backStack.add(Route.ArtistScreen(popup.artist.uri))
                        GlobalPopupController.dismiss(popup.id)
                    },
                )
            }

            is PopupSpec.AuthResult -> {
                AuthResultBottomSheet(
                    isSuccess = popup.isSuccess,
                    message = popup.message ?: stringResource(
                        if (popup.isSuccess) R.string.toast_login_success else R.string.toast_login_failed
                    ),
                    errorDetails = popup.errorDetails,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                        popup.onDismiss?.invoke()
                    },
                )
            }

            is PopupSpec.AddToPlaylist -> {
                AddToPlaylistBottomSheet(
                    viewModel = addToPlaylistViewModel,
                    tracks = popup.tracks,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                    }
                )
            }

            is PopupSpec.CreatePlaylist -> {
                CreatePlaylistBottomSheet(
                    viewModel = createPlaylistViewModel,
                    requestId = popup.id,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onCreated = { },
                    onCreatedPlaylist = { created ->
                        backStack.add(Route.PlaylistScreen("spotify:playlist:${created.id}", newlyCreated = true))
                        if (created.isCollaborative) {
                            GlobalPopupController.show(
                                PopupSpec.PlaylistInvite(
                                    playlistId = created.id,
                                    playlistName = created.name,
                                )
                            )
                        }
                    },
                    trackUris = popup.trackUris,
                    initialCollaborative = popup.collaborative,
                    initialPublic = !popup.collaborative,
                )
            }

            is PopupSpec.PlaylistInvite -> {
                val inviteViewModel: PlaylistInviteViewModel = hiltViewModel(key = popup.id)
                PlaylistInviteBottomSheet(
                    playlistId = popup.playlistId,
                    playlistName = popup.playlistName,
                    viewModel = inviteViewModel,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.ModifyPlaylist -> {
                CreatePlaylistBottomSheet(
                    viewModel = createPlaylistViewModel,
                    requestId = popup.id,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onCreated = { },
                    playlistId = popup.playlistId,
                    initialName = popup.name,
                    initialDescription = popup.description,
                    initialPublic = popup.public,
                    initialCollaborative = popup.collaborative,
                )
            }

            is PopupSpec.PlaybackDevices -> {
                PlaybackDevicesBottomSheet(
                    viewModel = playbackDevicesViewModel,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                    }
                )
            }

            is PopupSpec.Jam -> {
                JamManageBottomSheet(
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.JamJoin -> {
                val jamInfoViewModel: JamInfoViewModel = hiltViewModel(key = popup.id)
                val joinSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                JoinJamBottomSheet(
                    viewModel = jamInfoViewModel,
                    jamToken = popup.token,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                    onJoin = {
                        scope.launch {
                            if (jamInfoViewModel.join(popup.token, it) &&
                                GlobalPopupController.popups.value.any { current -> current.id == popup.id }
                            ) {
                                joinSheetState.hide()
                                GlobalPopupController.replace(popup.id, PopupSpec.Jam())
                            }
                        }
                    },
                    sheetState = joinSheetState,
                )
            }

            is PopupSpec.NotificationPermission -> {
                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { }
                NotificationPermissionBottomSheet(
                    onAllow = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.BatteryOptimization -> {
                val context = LocalContext.current
                val batteryLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { }
                BatteryOptimizationBottomSheet(
                    onAllow = {
                        val intent =
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                        batteryLauncher.launch(intent)
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.CreateFolder,
            is PopupSpec.EditFolder -> {
                // Handled locally in LibraryScreen
            }
        }
        }
    }
}
