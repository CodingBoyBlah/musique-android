package app.musique.ui.screens.library

import app.musique.core.downloads.DownloadCollection
import app.musique.core.downloads.DownloadKind
import app.musique.ui.components.musique.DownloadButton

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.model.Artist
import app.musique.core.model.CoverSize
import app.musique.core.model.Playlist
import app.musique.core.model.Profile
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.core.model.toPlayableAudio
import app.musique.core.model.toSpotifyUri
import app.musique.data.setting.LocalSwipeActionHandler
import app.musique.data.setting.LocalSwipeGestureSettings
import app.musique.data.setting.LocalUiSettings
import app.musique.data.setting.buildLongPressAction
import app.musique.fabBottomPadding
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.PlaylistDetailSkeleton
import app.musique.ui.components.bottomsheet.PillButton
import app.musique.ui.components.bottomsheet.playlist.AddSongsToPlaylistSheet
import app.musique.ui.components.bottomsheet.playlist.AddableTrackRow
import app.musique.ui.components.bottomsheet.playlist.PlaylistActionsSheet
import app.musique.ui.components.bottomsheet.playlist.PlaylistCollaboratorsSheet
import app.musique.ui.components.bottomsheet.playlist.PlaylistMenuActions
import app.musique.ui.components.bottomsheet.playlist.PlaylistSortSheet
import app.musique.ui.components.musique.CapsuleSearchField
import app.musique.ui.components.musique.CiderDetailTrackRow
import app.musique.ui.components.musique.CiderDetailTrackSkeletonRow
import app.musique.ui.components.musique.CreatorAvatar
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.DetailHeroHeader
import app.musique.ui.components.musique.DetailPaletteGradientBackdrop
import app.musique.ui.components.musique.FloatingRoundButton
import app.musique.ui.components.musique.GroupedTrackItemContainer
import app.musique.ui.components.musique.GroupedTrackList
import app.musique.ui.components.musique.PlayShuffleRow
import app.musique.ui.components.musique.formatSongCountLabel
import app.musique.ui.components.musique.formatTotalRuntimeLabel
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.rows.SwipeableRowWithGestures
import app.musique.ui.components.rows.rememberTrackGestures
import app.musique.ui.components.user.UserChipAvatar
import app.musique.ui.notifications.InAppNotificationController
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.rememberArtworkPalette
import app.musique.ui.viewmodel.detail.PlaylistCollaborator
import app.musique.ui.viewmodel.detail.PlaylistDetailViewModel
import app.musique.ui.viewmodel.detail.PlaylistSocialViewModel
import app.musique.ui.viewmodel.detail.PlaylistSort
import app.musique.ui.viewmodel.detail.PlaylistUiState
import kotlinx.coroutines.launch
import java.text.NumberFormat

/**
 * A playlist page. Your own playlists (and collaborative ones you can edit) get Spotify's
 * Add / Edit / Sort / Invite actions, "Remove from this playlist" on every song and the
 * "Recommended songs" shelf; anyone else's get Save to Your Library.
 *
 * [header] replaces the standard hero (artwork, title, owner) for special playlists such as a
 * Blend; it receives the playlist and its resolved artwork.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedTransitionScope.PlaylistScreen(
    viewModel: PlaylistDetailViewModel,
    onArtworkClick: (track: Track) -> Unit,
    onArtistClick: (artist: Artist) -> Unit,
    onAuthorClick: (profile: Profile) -> Unit,
    onBack: () -> Unit,
    onOpenPlaylist: (String) -> Unit = {},
    header: (@Composable (playlist: Playlist, artworkUrl: String?) -> Unit)? = null,
    rowAccessory: (@Composable (trackUri: String) -> Unit)? = null,
    socialViewModel: PlaylistSocialViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()

    LaunchedEffect(viewModel) {
        viewModel.closed.collect { onBack() }
    }

    when (uiState) {
        is PlaylistUiState.Loading -> {
            Box(modifier = Modifier.fillMaxSize()) {
                PlaylistDetailSkeleton()
                DetailFloatingTopBar(title = "", collapseFraction = 0f, onBack = onBack)
            }
        }

        is PlaylistUiState.Error -> {
            Box(modifier = Modifier.fillMaxSize()) {
                ErrorScreen(
                    message = (uiState as PlaylistUiState.Error).error,
                    onRetry = { viewModel.retry() },
                )
                DetailFloatingTopBar(title = "", collapseFraction = 0f, onBack = onBack)
            }
        }

        is PlaylistUiState.Success -> {
            val playlist = (uiState as PlaylistUiState.Success).playlist ?: return
            PlaylistContent(
                viewModel = viewModel,
                socialViewModel = socialViewModel,
                playlist = playlist,
                onArtworkClick = onArtworkClick,
                onAuthorClick = onAuthorClick,
                onOpenPlaylist = onOpenPlaylist,
                onBack = onBack,
                header = header,
                rowAccessory = rowAccessory,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistContent(
    viewModel: PlaylistDetailViewModel,
    socialViewModel: PlaylistSocialViewModel,
    playlist: Playlist,
    onArtworkClick: (track: Track) -> Unit,
    onAuthorClick: (profile: Profile) -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onBack: () -> Unit,
    header: (@Composable (playlist: Playlist, artworkUrl: String?) -> Unit)?,
    rowAccessory: (@Composable (trackUri: String) -> Unit)? = null,
) {
    val tracks = playlist.contents
    val likedIds by viewModel.likedTrackIds.collectAsState(initial = emptySet())
    val isRefreshing by viewModel.isRefreshing.collectAsState()
    val isSaved by viewModel.isSaved.collectAsState()
    val currentTrack by viewModel.currentAudio.collectAsState(initial = null)
    val isPlaybackPlaying by viewModel.isPlaying.collectAsState(initial = false)
    val pageState by viewModel.pageState.collectAsState()
    val followers by viewModel.followers.collectAsState()
    val username by viewModel.username.collectAsState()
    val sort by viewModel.sort.collectAsState()
    val recommendations by viewModel.recommendations.collectAsState()
    val songSearch by viewModel.songSearch.collectAsState()
    val coverBusy by viewModel.coverBusy.collectAsState()
    val loadedTrackMetadata by viewModel.trackMetadata.collectAsState()
    val authorMap by viewModel.authors.collectAsState()
    val socialAuthorMap by socialViewModel.authorProfiles.collectAsState()
    val collaborators by socialViewModel.collaborators.collectAsState()
    val isPinned by socialViewModel.isPinned.collectAsState()
    val folders by socialViewModel.folders.collectAsState()
    val hiddenTrackUris by viewModel.hiddenTrackUris.collectAsState()
    val isExcludedFromTaste by viewModel.isExcludedFromTaste.collectAsState()
    val spirc = viewModel.spirc

    val isOwner = pageState?.isOwner
        ?: (username.isNotBlank() && playlist.ownerUsername == username)
    val canEditItems = pageState?.canEditItems ?: (isOwner || playlist.attributes.isCollaborative)
    val canEditDetails = pageState?.canEditMetadata ?: isOwner
    val isPublic = pageState?.isPublic ?: false
    val canInvite = isOwner || (pageState?.canAdministratePermissions == true)

    var searchQuery by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showSort by remember { mutableStateOf(false) }
    var showAddSongs by remember { mutableStateOf(false) }
    var showEdit by remember { mutableStateOf(false) }
    var showCollaborators by remember { mutableStateOf(false) }
    var showMoveToFolder by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    var artworkUrl by remember { mutableStateOf<String?>(null) }
    var authors by remember { mutableStateOf(emptyList<Profile>()) }
    LaunchedEffect(playlist.uri, playlist.attributes.pictureId, tracks.firstOrNull()?.uri) {
        val resolved = viewModel.getArtworkUrl(playlist)
        artworkUrl = resolved.takeIf { it.isNotBlank() && it != "unknown cover" }
    }
    LaunchedEffect(playlist.uri, tracks.size) {
        authors = viewModel.getAuthors(playlist)
    }
    LaunchedEffect(playlist.uri, tracks.size, playlist.attributes.isCollaborative) {
        socialViewModel.loadCollaborators(playlist)
        socialViewModel.loadPinned(playlist.uri)
    }
    LaunchedEffect(showMenu) {
        if (showMenu) viewModel.refreshPageStateIfMissing()
    }
    // The total duration in the header and title / artist sorting need every song's metadata.
    LaunchedEffect(playlist.uri, tracks.size, sort, searchQuery.isNotBlank()) {
        if (tracks.size <= FULL_PRELOAD_LIMIT || sort != PlaylistSort.Custom || searchQuery.isNotBlank()) {
            viewModel.loadAllTracks()
        }
    }

    val palette = rememberArtworkPalette(artworkUrl)

    val playlistRows = remember(playlist) { viewModel.buildPlaylistRows(playlist) }
    val sortedRows = remember(playlistRows, sort, loadedTrackMetadata) {
        viewModel.sortedRows(playlistRows, sort, loadedTrackMetadata)
    }
    val filteredRows = remember(sortedRows, searchQuery, loadedTrackMetadata) {
        if (searchQuery.isBlank()) sortedRows
        else sortedRows.filter { row ->
            val state = viewModel.getTrackState(row.trackUri)
            state?.name?.contains(searchQuery, ignoreCase = true) == true ||
                state?.artists?.any { it.name.contains(searchQuery, ignoreCase = true) } == true ||
                state?.album?.name?.contains(searchQuery, ignoreCase = true) == true
        }
    }
    val inPlaylist = remember(playlist) { tracks.map { it.uri }.toSet() }

    val lazyList = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 280.dp)

    val showScrollToTop by remember {
        derivedStateOf {
            lazyList.firstVisibleItemIndex > 2 || lazyList.firstVisibleItemScrollOffset > 300
        }
    }

    val playlistUri = playlist.toSpotifyUri()
    val unhiddenFilteredRows = remember(filteredRows, hiddenTrackUris) {
        filteredRows.filterNot { it.trackUri in hiddenTrackUris }
    }
    // A sorted, searched, or hide-filtered playlist plays in the playable order on screen, like Spotify.
    val reordered = sort != PlaylistSort.Custom || searchQuery.isNotBlank() || hiddenTrackUris.isNotEmpty()
    val playFrom: (String) -> Unit = { trackUri ->
        val playableUris = unhiddenFilteredRows.map { it.trackUri }
        if (playableUris.isEmpty()) {
            InAppNotificationController.show(context.getString(R.string.playlist_all_tracks_hidden))
        } else if (reordered) {
            spirc.loadInOrder(playlistUri, playableUris, trackUri)
        } else {
            spirc.load(playlistUri, app.musique.core.model.OutifyUri.fromUriString(trackUri))
        }
    }
    val mergedAuthors = remember(authorMap, socialAuthorMap) { authorMap + socialAuthorMap }
    val primaryAuthor = authors.firstOrNull { it.uri.substringAfterLast(":") == playlist.ownerUsername }
        ?: socialAuthorMap[playlist.ownerUsername]
        ?: authors.firstOrNull()
        ?: playlist.ownerUsername.takeIf { it.isNotBlank() }?.let { owner ->
            Profile(
                uri = "spotify:user:$owner",
                name = owner,
                followersCount = null,
                followingCount = null,
                color = 0,
                allowFollows = null,
            )
        }
    val ownerDisplayName = primaryAuthor?.name?.takeIf { it.isNotBlank() }
        ?: playlist.ownerUsername.ifBlank { stringResource(R.string.detail_unknown_creator) }
    val headerPeople: List<PlaylistCollaborator> = remember(collaborators, authors, playlist.ownerUsername, ownerDisplayName) {
        if (collaborators.isNotEmpty()) collaborators
        else authors.map { profile ->
            val u = profile.uri.substringAfterLast(":")
            PlaylistCollaborator(
                username = u,
                name = profile.name?.takeIf { it.isNotBlank() } ?: u,
                imageUrl = profile.imageUrl,
                isOwner = u == playlist.ownerUsername,
                profile = profile,
            )
        }
    }
    val hasCollaborators = headerPeople.size > 1
    val creatorName = when {
        headerPeople.size == 2 -> stringResource(
            R.string.playlist_creator_pair,
            headerPeople[0].name,
            headerPeople[1].name,
        )
        headerPeople.size > 2 -> stringResource(
            R.string.playlist_creator_many,
            headerPeople[0].name,
            headerPeople.size - 1,
        )
        else -> ownerDisplayName
    }
    val creatorAvatars = remember(headerPeople) {
        headerPeople.map { CreatorAvatar(imageUrl = it.imageUrl, label = it.name) }
    }

    val loadedTotalMs = remember(loadedTrackMetadata, playlistRows) {
        playlistRows.sumOf { loadedTrackMetadata[it.trackUri]?.duration ?: 0L }
    }
    val allLoaded = remember(loadedTrackMetadata, playlistRows) {
        playlistRows.all { loadedTrackMetadata[it.trackUri] != null || !it.trackUri.startsWith("spotify:track:") }
    }
    val songCountText = formatSongCountLabel(tracks.size)
    val visibilityLabel = when {
        playlist.attributes.isCollaborative -> stringResource(R.string.playlist_visibility_collaborative)
        pageState == null || !isOwner -> null
        isPublic -> stringResource(R.string.playlist_visibility_public)
        else -> stringResource(R.string.playlist_visibility_private)
    }
    val savesLabel = followers?.takeIf { it > 0 }?.let { count ->
        pluralStringResource(
            R.plurals.playlist_saves,
            count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            NumberFormat.getIntegerInstance().format(count),
        )
    }
    val runtimeLabel = if (tracks.isNotEmpty() && allLoaded && loadedTotalMs > 0L) {
        formatTotalRuntimeLabel(loadedTotalMs)
    } else null
    val metadataLine = listOfNotNull(
        stringResource(R.string.detail_playlist_type),
        visibilityLabel,
        savesLabel,
        runtimeLabel,
    ).joinToString(" · ")

    val secondaryActionColor = Color.White.copy(alpha = 0.14f)
    val swipeSettings = LocalSwipeGestureSettings.current
    val swipeHandler = LocalSwipeActionHandler.current

    fun shareLink() {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_TEXT, "https://open.spotify.com/playlist/${playlist.id}")
            type = "text/plain"
        }
        context.startActivity(Intent.createChooser(shareIntent, context.getString(R.string.common_share)))
    }

    fun invite() {
        GlobalPopupController.show(
            PopupSpec.PlaylistInvite(
                playlistId = playlist.id,
                playlistName = playlist.attributes.name,
            )
        )
    }

    fun openTrackMenu(track: Track, row: Int, isLiked: Boolean) {
        val isHidden = track.uri in hiddenTrackUris
        GlobalPopupController.show(
            PopupSpec.TrackInfo(
                track = track,
                isLiked = isLiked,
                onRemoveFromPlaylist = if (canEditItems) {
                    { viewModel.removeRow(row) }
                } else null,
                isHidden = isHidden,
                onToggleHide = if (!canEditItems || isHidden) {
                    { viewModel.toggleHideTrack(track.uri) }
                } else null,
            )
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        DetailPaletteGradientBackdrop(palette = palette)

        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = { viewModel.refresh() },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                state = lazyList,
                contentPadding = PaddingValues(
                    top = statusBarTop + MusiqueDimens.collapsedBarHeight + 12.dp,
                    bottom = ScreenBottomPadding + 24.dp,
                ),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "playlist_hero") {
                    Box(contentAlignment = Alignment.Center) {
                        if (header != null) {
                            header(playlist, artworkUrl)
                        } else {
                            DetailHeroHeader(
                                title = playlist.attributes.name,
                                artworkUrl = artworkUrl,
                                creatorName = creatorName,
                                creatorAvatars = creatorAvatars,
                                metadataLine = metadataLine,
                                description = playlist.attributes.description.takeIf { it.isNotBlank() },
                                onCreatorClick = if (hasCollaborators) {
                                    { showCollaborators = true }
                                } else {
                                    primaryAuthor?.let { author -> { onAuthorClick(author) } }
                                },
                                monochrome = LocalUiSettings.current.monochromePlaylists,
                            )
                        }
                        if (coverBusy) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 3.dp,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 120.dp)
                                    .size(36.dp),
                            )
                        }
                    }
                }

                item(key = "playlist_actions") {
                    Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)) {
                        PlayShuffleRow(
                            onPlayClick = {
                                if (unhiddenFilteredRows.isEmpty()) {
                                    InAppNotificationController.show(context.getString(R.string.playlist_all_tracks_hidden))
                                    return@PlayShuffleRow
                                }
                                if (spirc.usesOfflinePlayback) {
                                    spirc.load(playlistUri)
                                    return@PlayShuffleRow
                                }
                                val firstRow = unhiddenFilteredRows.first()
                                val firstTrack = viewModel.getTrackState(firstRow.trackUri)
                                if (firstTrack != null) {
                                    playFrom(firstTrack.uri)
                                    viewModel.setAudio(firstTrack.toPlayableAudio())
                                } else {
                                    playFrom(firstRow.trackUri)
                                }
                            },
                            onShuffleClick = {
                                if (unhiddenFilteredRows.isEmpty()) {
                                    InAppNotificationController.show(context.getString(R.string.playlist_all_tracks_hidden))
                                } else {
                                    spirc.shuffleLoad(playlist.uri)
                                }
                            },
                            download = {
                                DownloadButton(DownloadCollection(
                                    playlist.uri, DownloadKind.PLAYLIST, playlist.attributes.name, creatorName,
                                    artworkUrl, tracks.map { it.uri },
                                ), enabled = tracks.isNotEmpty())
                            },
                            onSaveClick = if (!isOwner) {
                                { viewModel.toggleSave() }
                            } else null,
                            isSaved = isSaved,
                            primaryColor = Color.White,
                            onPrimaryColor = MusiqueColors.onDarkPlay,
                            secondaryColor = secondaryActionColor,
                            enabled = tracks.isNotEmpty(),
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            if (canEditItems) {
                                ActionChip(Icons.Rounded.Add, stringResource(R.string.playlist_action_add)) {
                                    showAddSongs = true
                                }
                                ActionChip(Icons.Rounded.Edit, stringResource(R.string.playlist_action_edit)) {
                                    showEdit = true
                                }
                            }
                            ActionChip(
                                Icons.AutoMirrored.Rounded.Sort,
                                stringResource(R.string.playlist_action_sort),
                                selected = sort != PlaylistSort.Custom,
                            ) { showSort = true }
                            if (canInvite) {
                                ActionChip(Icons.Rounded.GroupAdd, stringResource(R.string.playlist_action_invite)) {
                                    invite()
                                }
                            }
                        }
                    }
                }

                if (showSearch || searchQuery.isNotEmpty()) {
                    item(key = "playlist_search") {
                        CapsuleSearchField(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            placeholder = stringResource(R.string.search_tracks_placeholder),
                            containerColor = Color.White.copy(alpha = 0.10f),
                            autoFocus = searchQuery.isEmpty(),
                            modifier = Modifier.padding(
                                start = MusiqueDimens.screenPadding,
                                end = MusiqueDimens.screenPadding,
                                bottom = 12.dp,
                            ),
                        )
                    }
                }

                if (playlistRows.isEmpty()) {
                    item(key = "playlist_empty") {
                        EmptyPlaylist(
                            canAdd = canEditItems,
                            onAdd = { showAddSongs = true },
                        )
                    }
                } else if (filteredRows.isEmpty()) {
                    item(key = "playlist_no_matches") {
                        Text(
                            text = stringResource(R.string.playlist_no_matches, searchQuery),
                            style = MusiqueType.cardSubtitle,
                            color = MusiqueColors.textSecondary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 28.dp),
                        )
                    }
                } else {
                    itemsIndexed(
                        items = filteredRows,
                        key = { _, row -> row.key },
                        contentType = { _, _ -> "playlist_track_row" },
                    ) { index, row ->
                        val track by remember(row.trackUri) {
                            viewModel.trackFlow(row.trackUri)
                        }.collectAsState(initial = viewModel.getTrackState(row.trackUri))

                        LaunchedEffect(row.trackUri) {
                            if (track == null) viewModel.getOrLoadTrack(row.trackUri)
                        }

                        GroupedTrackItemContainer(
                            index = index,
                            count = filteredRows.size,
                            containerColor = Color.White.copy(alpha = 0.07f),
                            dividerStartInset = 104.dp,
                            modifier = Modifier.animateItem(),
                        ) {
                            val resolved = track
                            if (resolved == null) {
                                CiderDetailTrackSkeletonRow(showArtwork = true)
                            } else {
                                val isLiked = resolved.id in likedIds
                                val isHidden = resolved.uri in hiddenTrackUris
                                val isCurrent = currentTrack?.uri == resolved.uri && !isHidden
                                val trackCoverUrl = (
                                    resolved.album?.getCover(CoverSize.SMALL)?.uri
                                        ?: resolved.album?.getCover(CoverSize.MEDIUM)?.uri
                                    )?.let { ALBUM_COVER_URL + it }
                                val artistSubtitle = remember(resolved.artists) {
                                    resolved.artists.joinToString(", ") { it.name }
                                }
                                val (startGestures, endGestures) = rememberTrackGestures(resolved, isLiked)
                                val longPressAction = remember(swipeSettings, resolved) {
                                    buildLongPressAction(swipeSettings, swipeHandler, resolved)
                                }
                                val author = mergedAuthors[row.addedBy]

                                SwipeableRowWithGestures(
                                    startGestures = startGestures,
                                    endGestures = endGestures,
                                    containerColor = Color.White.copy(alpha = 0.07f),
                                ) {
                                    CiderDetailTrackRow(
                                        trackUri = resolved.uri,
                                        trackIndex = index,
                                        title = resolved.name,
                                        durationMs = resolved.duration,
                                        subtitle = artistSubtitle,
                                        artworkUrl = trackCoverUrl,
                                        showArtwork = true,
                                        isExplicit = resolved.explicit,
                                        isCurrent = isCurrent,
                                        isPlaying = isPlaybackPlaying,
                                        isHidden = isHidden,
                                        accentColor = palette.accent,
                                        monochrome = LocalUiSettings.current.monochromeTracks,
                                        onClick = {
                                            if (isHidden) {
                                                openTrackMenu(resolved, row.index, isLiked)
                                            } else {
                                                playFrom(resolved.uri)
                                                viewModel.setAudio(resolved.toPlayableAudio())
                                            }
                                        },
                                        onLongClick = {
                                            if (longPressAction != null) longPressAction()
                                            else openTrackMenu(resolved, row.index, isLiked)
                                        },
                                        onArtworkClick = { onArtworkClick(resolved) },
                                        onMoreClick = { openTrackMenu(resolved, row.index, isLiked) },
                                        trailingAccessory = if (rowAccessory != null) {
                                            { rowAccessory(row.trackUri) }
                                        } else if (author != null && (authors.size > 1 || headerPeople.size > 1)) {
                                            {
                                                UserChipAvatar(
                                                    artworkUrl = author.imageUrl,
                                                    size = 20.dp,
                                                    modifier = Modifier.clickable { onAuthorClick(author) },
                                                )
                                            }
                                        } else null,
                                    )
                                }
                            }
                        }
                    }
                }

                if (tracks.isNotEmpty() && searchQuery.isBlank()) {
                    item(key = "playlist_footer") {
                        val footerText = if (loadedTotalMs > 0L && allLoaded) {
                            stringResource(
                                R.string.detail_count_runtime_footer,
                                songCountText,
                                formatTotalRuntimeLabel(loadedTotalMs),
                            )
                        } else {
                            songCountText
                        }
                        Text(
                            text = footerText,
                            style = MusiqueType.cardSubtitle,
                            color = MusiqueColors.textSecondary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                        )
                    }
                }

                if (canEditItems && searchQuery.isBlank()) {
                    item(key = "playlist_recommended") {
                        RecommendedShelf(
                            loading = recommendations.loading,
                            failed = recommendations.failed,
                            uris = recommendations.trackUris,
                            tracks = loadedTrackMetadata,
                            inPlaylist = inPlaylist,
                            onAdd = { viewModel.addTracks(listOf(it)) },
                            onRefresh = { viewModel.loadRecommendations(refresh = true) },
                            // Plays the suggestion on its own; autoplay carries on with similar songs.
                            onPlay = { uri -> spirc.load(app.musique.core.model.OutifyUri.fromUriString(uri)) },
                        )
                    }
                }
            }
        }

        DetailFloatingTopBar(
            title = playlist.attributes.name,
            collapseFraction = collapseFraction,
            onBack = onBack,
            tintColor = palette.backgroundTop,
            trailingContent = {
                FloatingRoundButton(
                    onClick = {
                        showSearch = !showSearch
                        if (!showSearch) searchQuery = ""
                    },
                    contentDescription = stringResource(R.string.search),
                ) {
                    Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(19.dp))
                }
                FloatingRoundButton(
                    onClick = { showMenu = true },
                    contentDescription = stringResource(R.string.common_more_information),
                ) {
                    Icon(Icons.Rounded.MoreHoriz, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            },
        )

        AnimatedVisibility(
            visible = showScrollToTop,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = fabBottomPadding(currentTrack != null)),
        ) {
            FloatingActionButton(
                onClick = { scope.launch { lazyList.animateScrollToItem(0) } },
                shape = CircleShape,
                containerColor = MusiqueColors.chromeTranslucent,
                contentColor = MusiqueColors.textPrimary,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.common_scroll_to_top),
                )
            }
        }
    }

    if (showMenu) {
        val inLibraryForActions = isOwner || isSaved
        val pinLimit: (Int) -> String = { context.getString(R.string.ylib_pin_limit, it) }
        PlaylistActionsSheet(
            playlist = playlist,
            artworkUrl = artworkUrl,
            ownerName = ownerDisplayName,
            isOwner = isOwner,
            isPublic = isPublic,
            inLibrary = isSaved,
            actions = PlaylistMenuActions(
                onAddSongs = if (canEditItems) {
                    { showAddSongs = true }
                } else null,
                onEdit = if (canEditItems) {
                    { showEdit = true }
                } else null,
                onTogglePublic = if (isOwner) {
                    {
                        if (pageState != null) viewModel.setPublic(!isPublic)
                        else viewModel.refreshPageStateIfMissing()
                    }
                } else null,
                onToggleCollaborative = if (isOwner) {
                    { viewModel.setCollaborative(!playlist.attributes.isCollaborative) }
                } else null,
                onInvite = if (canInvite) {
                    { invite() }
                } else null,
                onToggleLibrary = if (!isOwner) {
                    { viewModel.toggleSave() }
                } else null,
                onDelete = if (isOwner) {
                    { confirmDelete = true }
                } else null,
                onAddToQueue = {
                    val queueUris = unhiddenFilteredRows.map { it.trackUri }
                    if (queueUris.isEmpty()) {
                        InAppNotificationController.show(context.getString(R.string.playlist_empty_queue_toast))
                    } else {
                        viewModel.addToQueue(queueUris)
                    }
                },
                onAddToOtherPlaylist = {
                    scope.launch {
                        val all = viewModel.allTracks()
                        if (all.isNotEmpty()) GlobalPopupController.show(PopupSpec.AddToPlaylist(all))
                        else InAppNotificationController.show(context.getString(R.string.playlist_empty_queue_toast))
                    }
                },
                onShare = { shareLink() },
                onCopyLink = {
                    copyToClipboard(context, playlist.attributes.name, "https://open.spotify.com/playlist/${playlist.id}")
                    InAppNotificationController.show(context.getString(R.string.toast_copied_to_clipboard))
                },
                onOpenOwner = primaryAuthor?.let { author -> { onAuthorClick(author) } },
                isExcludedFromTaste = isExcludedFromTaste,
                onToggleExcludeFromTaste = if (isOwner) {
                    { viewModel.toggleExcludeFromTaste() }
                } else null,
                onGoToRadio = {
                    scope.launch {
                        val radioUri = socialViewModel.radioPlaylistUri(playlist.uri)
                        if (radioUri != null) {
                            onOpenPlaylist(radioUri)
                        } else {
                            InAppNotificationController.show(context.getString(R.string.playlist_radio_unavailable))
                        }
                    }
                },
                isPinned = isPinned,
                onTogglePin = if (inLibraryForActions) {
                    {
                        socialViewModel.togglePin(
                            playlistUri = playlist.uri,
                            pinnedToast = context.getString(R.string.playlist_pinned_toast),
                            unpinnedToast = context.getString(R.string.playlist_unpinned_toast),
                            limitMessage = pinLimit,
                        )
                    }
                } else null,
                onAddToFolder = if (inLibraryForActions) {
                    {
                        socialViewModel.loadFolders()
                        showMoveToFolder = true
                    }
                } else null,
            ),
            onDismiss = { showMenu = false },
        )
    }

    if (showCollaborators && hasCollaborators) {
        PlaylistCollaboratorsSheet(
            collaborators = headerPeople,
            onMemberClick = onAuthorClick,
            onInvite = if (canInvite) {
                { invite() }
            } else null,
            onDismiss = { showCollaborators = false },
        )
    }

    if (showMoveToFolder) {
        MoveToLibraryFolderSheet(
            folders = folders,
            excludeUri = playlist.uri,
            showRoot = true,
            onSelect = { target ->
                val message = context.getString(
                    if (target == null) R.string.playlist_moved_to_library else R.string.playlist_moved_to_folder
                )
                socialViewModel.moveToFolder(playlist.uri, target, message)
            },
            onNewFolder = { showNewFolderDialog = true },
            onDismiss = { showMoveToFolder = false },
        )
    }

    if (showNewFolderDialog) {
        FolderNameDialog(
            title = stringResource(R.string.ylib_folder_name_title),
            initial = stringResource(R.string.ylib_folder_default_name),
            confirmLabel = stringResource(R.string.ylib_create),
            onConfirm = { name ->
                showNewFolderDialog = false
                socialViewModel.createFolderAndMove(
                    playlistUri = playlist.uri,
                    folderName = name,
                    successMessage = context.getString(R.string.playlist_moved_to_folder),
                )
            },
            onDismiss = { showNewFolderDialog = false },
        )
    }

    if (showSort) {
        PlaylistSortSheet(
            current = sort,
            onSelect = { viewModel.setSort(it) },
            onDismiss = { showSort = false },
        )
    }

    if (showAddSongs) {
        AddSongsToPlaylistSheet(
            playlistName = playlist.attributes.name,
            query = songSearch.query,
            searching = songSearch.loading,
            results = songSearch.trackUris,
            suggestions = recommendations.trackUris,
            inPlaylist = inPlaylist,
            tracks = loadedTrackMetadata,
            onQueryChange = { viewModel.searchSongs(it) },
            onAdd = { viewModel.addTracks(listOf(it)) },
            onDismiss = {
                showAddSongs = false
                viewModel.searchSongs("")
            },
        )
    }

    if (showEdit) {
        LaunchedEffect(Unit) { viewModel.loadAllTracks() }
        PlaylistEditScreen(
            playlist = playlist,
            artworkUrl = artworkUrl,
            tracks = loadedTrackMetadata,
            canEditDetails = canEditDetails,
            onCancel = { showEdit = false },
            onSave = { name, description, keep, cover ->
                showEdit = false
                viewModel.saveEdits(name, description, keep, cover)
            },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = MusiqueColors.cardRaised,
            title = { Text(stringResource(R.string.playlist_delete_confirm_title), color = MusiqueColors.textPrimary) },
            text = {
                Text(
                    stringResource(R.string.playlist_delete_confirm_body, playlist.attributes.name),
                    color = MusiqueColors.textSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    viewModel.deletePlaylist()
                }) {
                    Text(stringResource(R.string.playlist_delete_action), color = Color(0xFFFF453A))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.common_cancel), color = MusiqueColors.textPrimary)
                }
            },
        )
    }
}

/** Small translucent pill under the play buttons (Add, Edit, Sort, Invite). */
@Composable
private fun ActionChip(
    icon: ImageVector,
    label: String,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) Color.White.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.12f))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MusiqueColors.textPrimary, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MusiqueType.cardSubtitle.copy(fontWeight = FontWeight.SemiBold),
            color = MusiqueColors.textPrimary,
        )
    }
}

/** A new playlist: Spotify's "Let's start building your playlist" with the add button. */
@Composable
private fun EmptyPlaylist(canAdd: Boolean, onAdd: () -> Unit) {
    GroupedTrackList(
        containerColor = Color.White.copy(alpha = 0.07f),
        modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 36.dp, horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.MusicNote,
                contentDescription = null,
                modifier = Modifier.size(44.dp),
                tint = MusiqueColors.textTertiary,
            )
            Text(
                text = stringResource(if (canAdd) R.string.playlist_empty_title else R.string.playlist_empty),
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
            )
            if (canAdd) {
                Spacer(Modifier.height(4.dp))
                PillButton(
                    text = stringResource(R.string.playlist_add_to_this),
                    onClick = onAdd,
                    icon = Icons.Rounded.Add,
                )
            }
        }
    }
}

/** "Recommended songs" with add buttons and Refresh, under playlists you can edit. */
@Composable
private fun RecommendedShelf(
    loading: Boolean,
    failed: Boolean,
    uris: List<String>,
    tracks: Map<String, Track>,
    inPlaylist: Set<String>,
    onAdd: (String) -> Unit,
    onRefresh: () -> Unit,
    onPlay: (String) -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 18.dp)) {
        Text(
            text = stringResource(R.string.playlist_recommended),
            style = MusiqueType.sectionTitle.copy(fontWeight = FontWeight.Bold),
            color = MusiqueColors.textPrimary,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Text(
            text = stringResource(R.string.playlist_recommended_sub),
            style = MusiqueType.cardSubtitle,
            color = MusiqueColors.textSecondary,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
        )
        Spacer(Modifier.height(8.dp))
        when {
            loading && uris.isEmpty() -> Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxWidth().height(96.dp),
            ) {
                CircularProgressIndicator(color = MusiqueColors.textSecondary, strokeWidth = 2.dp)
            }

            failed && uris.isEmpty() -> Text(
                text = stringResource(R.string.playlist_recommended_failed),
                style = MusiqueType.cardSubtitle,
                color = MusiqueColors.textTertiary,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            )

            else -> GroupedTrackList(
                containerColor = Color.White.copy(alpha = 0.07f),
                modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding),
            ) {
                uris.forEach { uri ->
                    AddableTrackRow(
                        track = tracks[uri],
                        added = uri in inPlaylist,
                        onAdd = { onAdd(uri) },
                        onClick = { onPlay(uri) },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
            ActionChip(Icons.Rounded.Refresh, stringResource(R.string.playlist_refresh), onClick = onRefresh)
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** Up to this many songs, the page loads every song's metadata so the header can show the total time. */
private const val FULL_PRELOAD_LIMIT = 400
