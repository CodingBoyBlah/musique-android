package app.musique.ui.screens.library.album

import app.musique.core.downloads.DownloadCollection
import app.musique.core.downloads.DownloadKind
import app.musique.ui.components.musique.DownloadButton

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.rounded.Album
import app.musique.core.catalog.CatalogArtistRef
import app.musique.ui.components.SmartImage
import app.musique.ui.screens.library.artist.ShelfCard
import app.musique.ui.screens.library.artist.cardShelf
import app.musique.ui.screens.library.artist.formatCount
import app.musique.ui.screens.library.artist.releaseTypeLabel
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.model.CoverSize
import app.musique.core.model.getCover
import app.musique.core.model.sharedTransitionKey
import app.musique.core.model.toSpotifyUri
import app.musique.data.setting.LocalSwipeGestureSettings
import app.musique.data.setting.LocalSwipeActionHandler
import app.musique.data.setting.LocalUiSettings
import app.musique.data.setting.buildLongPressAction
import app.musique.fabBottomPadding
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.AlbumDetailSkeleton
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.musique.CiderDetailTrackRow
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.DetailHeroHeader
import app.musique.ui.components.musique.DetailPaletteGradientBackdrop
import app.musique.ui.components.musique.FloatingRoundButton
import app.musique.ui.components.musique.GroupedTrackItemContainer
import app.musique.ui.components.musique.PlayShuffleRow
import app.musique.ui.components.musique.formatReleaseDateLong
import app.musique.ui.components.musique.formatSongCountLabel
import app.musique.ui.components.musique.formatTotalRuntimeLabel
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.rows.SwipeableRowWithGestures
import app.musique.ui.components.rows.rememberTrackGestures
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.rememberArtworkPalette
import app.musique.ui.viewmodel.detail.AlbumDetailViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SharedTransitionScope.AlbumDetailScreen(
    viewModel: AlbumDetailViewModel,
    onBack: () -> Unit,
    artistClick: (uri: String) -> Unit,
    artworkClick: (uri: String) -> Unit,
    highlightTrackUri: String? = null,
    onOpenUri: (String) -> Unit = {},
    onOpenDiscography: (artistUri: String) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsState()

    when {
        uiState.isLoading -> {
            Box(modifier = Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
                AlbumDetailSkeleton()
                DetailFloatingTopBar(
                    title = "",
                    collapseFraction = 0f,
                    onBack = onBack,
                )
            }
        }

        uiState.error != null -> {
            Box(modifier = Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
                ErrorScreen(
                    message = uiState.error!!,
                    onRetry = { viewModel.retry() },
                )
                DetailFloatingTopBar(
                    title = "",
                    collapseFraction = 0f,
                    onBack = onBack,
                )
            }
        }

        uiState.album != null -> {
            val album = uiState.album!!
            val tracks = uiState.tracks
            val largeCoverUri = album.getCover(CoverSize.LARGE)?.uri
                ?: album.getCover(CoverSize.MEDIUM)?.uri
                ?: album.getCover(CoverSize.SMALL)?.uri
            val smallCoverUri = album.getCover(CoverSize.SMALL)?.uri ?: largeCoverUri
            val artworkUrl = largeCoverUri?.let { ALBUM_COVER_URL + it }
            val paletteArtworkUrl = smallCoverUri?.let { ALBUM_COVER_URL + it }
            val palette = rememberArtworkPalette(paletteArtworkUrl)

            val currentTrack by viewModel.currentAudio.collectAsState(initial = null)
            val isPlaybackPlaying by viewModel.isPlaying.collectAsState(initial = false)
            val spirc = viewModel.spirc
            val likedTracksId by viewModel.likedTrackIds.collectAsState()
            val isSaved by viewModel.isSaved.collectAsState()
            val page by viewModel.page.collectAsState()
            val similar by viewModel.similar.collectAsState()
            val pageTracks = remember(page) { page?.tracks.orEmpty().associateBy { it.uri } }
            val multiDisc = (page?.discCount ?: 1) > 1

            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            val lazyList = rememberLazyListState()
            val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 280.dp)

            var highlightedUri by remember { mutableStateOf(highlightTrackUri) }
            var showAlbumMenu by remember { mutableStateOf(false) }
            LaunchedEffect(highlightedUri) {
                if (highlightedUri != null) {
                    delay(2500)
                    highlightedUri = null
                }
            }
            LaunchedEffect(highlightTrackUri, tracks, multiDisc) {
                if (highlightTrackUri != null && tracks.isNotEmpty()) {
                    val index = tracks.indexOfFirst { it.uri == highlightTrackUri }
                    if (index >= 0) {
                        // Hero, action row and spacer come before the first track, plus one header per disc.
                        val disc = pageTracks[highlightTrackUri]?.discNumber ?: 1
                        lazyList.scrollToItem(index + 3 + if (multiDisc) disc else 0)
                    }
                }
            }

            val showScrollToTop by remember {
                derivedStateOf {
                    lazyList.firstVisibleItemIndex > 2 ||
                        lazyList.firstVisibleItemScrollOffset > 300
                }
            }

            val albumArtistsLine = remember(album.artists) {
                album.artists.joinToString(", ") { it.name }
            }
            val artistAvatarUrls = remember(album.artists, page) {
                page?.artists?.mapNotNull { it.imageUrl }?.takeIf { it.isNotEmpty() }
                    ?: album.artists.mapNotNull { artist ->
                        artist.getCover(CoverSize.SMALL)?.uri?.let { ALBUM_COVER_URL + it }
                    }
            }
            val yearText = album.date.takeIf { it.isSet() }?.year?.toString()
            val albumTypeLabel = page?.type?.let { releaseTypeLabel(it) } ?: stringResource(R.string.detail_album_type)
            val metadataLine = if (yearText != null) "$albumTypeLabel · $yearText" else albumTypeLabel
            val totalRuntimeMs = remember(tracks) { tracks.sumOf { it.duration } }
            val secondaryActionColor = Color.White.copy(alpha = 0.14f)
            val albumArtistIds = remember(album.artists) { album.artists.map { it.id }.toSet() }
            val swipeSettings = LocalSwipeGestureSettings.current
            val swipeHandler = LocalSwipeActionHandler.current

            Box(modifier = Modifier.fillMaxSize()) {
                DetailPaletteGradientBackdrop(palette = palette)

                LazyColumn(
                    state = lazyList,
                    contentPadding = PaddingValues(
                        top = statusBarTop + MusiqueDimens.collapsedBarHeight + 12.dp,
                        bottom = ScreenBottomPadding + 24.dp,
                    ),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "album_hero") {
                        DetailHeroHeader(
                            title = album.name,
                            artworkUrl = artworkUrl,
                            creatorName = albumArtistsLine,
                            creatorAvatarUrls = artistAvatarUrls,
                            metadataLine = metadataLine,
                            onCreatorClick = album.artists.firstOrNull()?.let { primaryArtist ->
                                { artistClick(primaryArtist.uri) }
                            },
                            monochrome = LocalUiSettings.current.monochromeAlbums,
                            artworkModifier = Modifier.sharedBounds(
                                rememberSharedContentState(album.sharedTransitionKey()),
                                LocalNavAnimatedContentScope.current,
                            ),
                        )
                    }

                    item(key = "album_actions") {
                        PlayShuffleRow(
                            onPlayClick = {
                                if (spirc.usesOfflinePlayback) {
                                    spirc.load(album.toSpotifyUri())
                                    return@PlayShuffleRow
                                }
                                val first = tracks.firstOrNull()
                                if (first != null) {
                                    spirc.load(album.toSpotifyUri(), first.toSpotifyUri())
                                    viewModel.setTrack(first)
                                } else {
                                    spirc.load(album.toSpotifyUri())
                                }
                            },
                            onShuffleClick = { spirc.shuffleLoad(album.uri) },
                            download = {
                                DownloadButton(DownloadCollection(
                                    album.uri, DownloadKind.ALBUM, album.name, albumArtistsLine, artworkUrl, album.tracks,
                                ), enabled = album.tracks.isNotEmpty())
                            },
                            onSaveClick = { viewModel.toggleSave() },
                            isSaved = isSaved,
                            primaryColor = Color.White,
                            onPrimaryColor = MusiqueColors.onDarkPlay,
                            secondaryColor = secondaryActionColor,
                            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 20.dp),
                        )
                    }

                    item(key = "album_tracks_spacer") {
                        Spacer(modifier = Modifier.height(0.dp))
                    }

                    tracks.forEachIndexed { index, track ->
                        val disc = pageTracks[track.uri]?.discNumber ?: 1
                        val previousDisc = tracks.getOrNull(index - 1)?.let { pageTracks[it.uri]?.discNumber ?: 1 }
                        if (multiDisc && disc != previousDisc) {
                            item(key = "album_disc_$disc", contentType = "album_disc") {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(
                                        start = MusiqueDimens.screenPadding,
                                        end = MusiqueDimens.screenPadding,
                                        top = if (index == 0) 0.dp else 20.dp,
                                        bottom = 8.dp,
                                    ),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Album,
                                        contentDescription = null,
                                        tint = MusiqueColors.textSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.album_disc, disc),
                                        style = MusiqueType.rowTitle,
                                        color = MusiqueColors.textSecondary,
                                    )
                                }
                            }
                        }
                        item(key = "album_song_${track.uri}", contentType = "album_track") {
                        val isHighlighted = track.uri == highlightedUri
                        val isCurrent = currentTrack?.uri == track.uri
                        val isLiked = track.id in likedTracksId
                        // A light wash over the room, so the tiles carry the album's colour.
                        val rowContainer = if (isHighlighted) {
                            Color.White.copy(alpha = 0.16f)
                        } else {
                            Color.White.copy(alpha = 0.07f)
                        }

                        val pageTrack = pageTracks[track.uri]
                        val trackArtists = remember(track.artists, albumArtistIds, pageTrack) {
                            val trackIds = track.artists.map { it.id }.toSet()
                            val names = if (trackIds.isNotEmpty() && trackIds != albumArtistIds) {
                                track.artists.joinToString(", ") { it.name }
                            } else null
                            listOfNotNull(names, pageTrack?.playcount?.takeIf { it > 0 }?.let(::formatCount))
                                .joinToString(" · ").ifEmpty { null }
                        }
                        val discTracks = if (multiDisc) tracks.count { (pageTracks[it.uri]?.discNumber ?: 1) == disc } else tracks.size
                        val discIndex = if (multiDisc) {
                            tracks.take(index).count { (pageTracks[it.uri]?.discNumber ?: 1) == disc }
                        } else index

                        val (startGestures, endGestures) = rememberTrackGestures(track, isLiked)
                        val longPressAction = remember(swipeSettings, track) {
                            buildLongPressAction(swipeSettings, swipeHandler, track)
                        }

                        GroupedTrackItemContainer(
                            index = discIndex,
                            count = discTracks,
                            containerColor = Color.Transparent,
                            dividerStartInset = 52.dp,
                        ) {
                            SwipeableRowWithGestures(
                                startGestures = startGestures,
                                endGestures = endGestures,
                                containerColor = rowContainer,
                            ) {
                                CiderDetailTrackRow(
                                    trackUri = track.uri,
                                    trackIndex = pageTrack?.trackNumber?.takeIf { it > 0 }?.minus(1) ?: discIndex,
                                    title = track.name,
                                    durationMs = track.duration,
                                    subtitle = trackArtists,
                                    isExplicit = track.explicit,
                                    isCurrent = isCurrent,
                                    isPlaying = isPlaybackPlaying,
                                    monochrome = LocalUiSettings.current.monochromeTracks,
                                    onClick = {
                                        spirc.load(album.toSpotifyUri(), track.toSpotifyUri())
                                        highlightedUri = null
                                        viewModel.setTrack(track)
                                    },
                                    onLongClick = {
                                        if (longPressAction != null) {
                                            longPressAction()
                                        } else {
                                            GlobalPopupController.show(PopupSpec.TrackInfo(track))
                                        }
                                    },
                                    onMoreClick = {
                                        GlobalPopupController.show(PopupSpec.TrackInfo(track))
                                    },
                                    onArtworkClick = { artworkClick(track.uri) },
                                )
                            }
                        }
                        }
                    }

                    if (tracks.isNotEmpty()) {
                        item(key = "album_footer") {
                            val songLabel = formatSongCountLabel(tracks.size)
                            val runtimeLabel = formatTotalRuntimeLabel(totalRuntimeMs)
                            val dateLabel = album.date.takeIf { it.isSet() }?.let { formatReleaseDateLong(it) }
                            val footerText = if (!dateLabel.isNullOrBlank()) {
                                stringResource(
                                    R.string.detail_release_footer,
                                    dateLabel,
                                    songLabel,
                                    runtimeLabel,
                                )
                            } else {
                                stringResource(
                                    R.string.detail_count_runtime_footer,
                                    songLabel,
                                    runtimeLabel,
                                )
                            }
                            Text(
                                text = footerText,
                                style = MusiqueType.rowSubtitle,
                                color = MusiqueColors.textSecondary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MusiqueDimens.screenPadding, vertical = 16.dp),
                            )
                        }
                    }

                    page?.let { albumPage ->
                        items(albumPage.artists, key = { "album_artist_${it.uri}" }) { artist ->
                            AlbumArtistRow(artist = artist, onClick = { artistClick(artist.uri) })
                        }
                        if (albumPage.copyrights.isNotEmpty() || albumPage.label != null) {
                            item(key = "album_copyrights") {
                                Column(
                                    modifier = Modifier.padding(
                                        horizontal = MusiqueDimens.screenPadding,
                                        vertical = 12.dp,
                                    ),
                                ) {
                                    val lines = albumPage.copyrights.map { copyrightLine(it.text, it.type) }
                                        .ifEmpty { listOfNotNull(albumPage.label) }
                                    lines.forEach { line ->
                                        Text(
                                            text = line,
                                            style = MusiqueType.caption,
                                            color = MusiqueColors.textTertiary,
                                        )
                                    }
                                }
                            }
                        }
                        val primary = albumPage.artists.firstOrNull()
                        if (primary != null) {
                            cardShelf(
                                key = "album_more_by",
                                title = context.getString(R.string.album_more_by, primary.name),
                                cards = albumPage.moreByArtist.map {
                                    ShelfCard(it.uri, it.name, it.date?.year?.toString(), it.coverUrl)
                                },
                                onClick = { card -> onOpenUri(card.uri) },
                                onShowAll = { onOpenDiscography(primary.uri) },
                            )
                        }
                    }
                    cardShelf(
                        key = "album_similar",
                        title = context.getString(R.string.album_you_might_like),
                        cards = similar.map { ShelfCard(it.uri, it.name, it.artists.firstOrNull()?.name, it.coverUrl) },
                        onClick = { card -> onOpenUri(card.uri) },
                    )
                }

                DetailFloatingTopBar(
                    title = album.name,
                    collapseFraction = collapseFraction,
                    onBack = onBack,
                    tintColor = palette.backgroundTop,
                    trailingContent = {
                        Box {
                            FloatingRoundButton(
                                onClick = { showAlbumMenu = true },
                                contentDescription = stringResource(R.string.common_more_information),
                            ) {
                                Icon(Icons.Rounded.MoreHoriz, contentDescription = null, modifier = Modifier.size(20.dp))
                            }
                            DropdownMenu(expanded = showAlbumMenu, onDismissRequest = { showAlbumMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_add_to_playlist)) },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, contentDescription = null) },
                                    enabled = tracks.isNotEmpty(),
                                    onClick = {
                                        showAlbumMenu = false
                                        GlobalPopupController.show(PopupSpec.AddToPlaylist(tracks))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.common_share)) },
                                    leadingIcon = { Icon(Icons.Rounded.Share, contentDescription = null) },
                                    onClick = {
                                        showAlbumMenu = false
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            putExtra(Intent.EXTRA_TEXT, "https://open.spotify.com/album/${album.id}")
                                            type = "text/plain"
                                        }
                                        context.startActivity(
                                            Intent.createChooser(shareIntent, context.getString(R.string.common_share))
                                        )
                                    },
                                )
                            }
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
        }
    }
}

/** ℗ / © lines as Spotify prints them under an album, adding the symbol when the text lacks it. */
private fun copyrightLine(text: String, type: String?): String {
    val symbol = when (type?.uppercase()) {
        "P" -> "℗"
        "C" -> "©"
        else -> return text
    }
    return if (text.startsWith(symbol) || text.startsWith("(${type})", ignoreCase = true)) text else "$symbol $text"
}

@Composable
private fun AlbumArtistRow(artist: CatalogArtistRef, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmartImage(
            url = artist.imageUrl,
            imageSize = 48.dp,
            shape = CircleShape,
            monochrome = LocalUiSettings.current.monochromeArtists,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = artist.name,
            style = MusiqueType.rowTitle,
            color = MusiqueColors.textPrimary,
        )
    }
}
