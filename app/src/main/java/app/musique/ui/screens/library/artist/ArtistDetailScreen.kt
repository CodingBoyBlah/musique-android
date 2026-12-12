package app.musique.ui.screens.library.artist

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.catalog.ArtistOverview
import app.musique.core.catalog.Concert
import app.musique.core.catalog.DiscographyFilter
import app.musique.core.model.Album
import app.musique.core.model.Artist
import app.musique.core.model.CoverSize
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.core.model.toSpotifyUri
import app.musique.data.setting.LocalSwipeActionHandler
import app.musique.data.setting.LocalSwipeGestureSettings
import app.musique.data.setting.LocalUiSettings
import app.musique.data.setting.buildLongPressAction
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.ArtistDetailSkeleton
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.artist.ArtistInfoBottomSheet
import app.musique.ui.components.bottomsheet.artist.ArtistLikedTracksBottomSheet
import app.musique.ui.components.musique.CiderDetailTrackRow
import app.musique.ui.components.musique.CiderDetailTrackSkeletonRow
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.DetailPaletteGradientBackdrop
import app.musique.ui.components.musique.FloatingRoundButton
import app.musique.ui.components.musique.GroupedTrackItemContainer
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.SquareCard
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.rows.SwipeableRowWithGestures
import app.musique.ui.components.rows.rememberTrackGestures
import app.musique.ui.notifications.InAppNotificationController
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.pressScale
import app.musique.ui.theme.rememberArtworkPalette
import app.musique.ui.viewmodel.detail.ArtistDetailViewModel
import app.musique.ui.viewmodel.detail.ArtistUiState
import kotlinx.coroutines.launch
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val HeroHeight = 400.dp
private const val RADIO_CARD = "musique:artist-radio"

/** Artist shelves with a "Show all" page (see ArtistShelfScreen). */
object ArtistShelf {
    const val RELATED = "related"
    const val APPEARS_ON = "appears_on"
    const val FEATURING = "featuring"
    const val DISCOVERED_ON = "discovered_on"
    const val PLAYLISTS = "playlists"
}

@Composable
fun SharedTransitionScope.ArtistDetailScreen(
    viewModel: ArtistDetailViewModel,
    onArtworkClick: (Track) -> Unit,
    onAlbumClick: (Album) -> Unit,
    onArtistClick: (Artist) -> Unit,
    onBack: () -> Unit,
    onOpenUri: (String) -> Unit = {},
    onOpenDiscography: (DiscographyFilter) -> Unit = {},
    onOpenAbout: () -> Unit = {},
    onOpenShelf: (String) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsState()
    var showLikedSheet by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }

    when (uiState) {
        ArtistUiState.Loading -> {
            Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
                ArtistDetailSkeleton()
                DetailFloatingTopBar(title = "", collapseFraction = 0f, onBack = onBack)
            }
        }

        is ArtistUiState.Error -> {
            Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
                ErrorScreen(
                    message = (uiState as ArtistUiState.Error).message,
                    onRetry = { viewModel.retry() },
                )
                DetailFloatingTopBar(title = "", collapseFraction = 0f, onBack = onBack)
            }
        }

        is ArtistUiState.Success -> {
            val artist = (uiState as ArtistUiState.Success).artist
            val overview by viewModel.overview.collectAsState()
            val playcounts by viewModel.playcounts.collectAsState()
            val isContentLoading by viewModel.isContentLoading.collectAsState()
            val spirc = viewModel.spirc
            val context = LocalContext.current
            val scope = rememberCoroutineScope()

            val portraitUrl = (artist.getCover(CoverSize.LARGE) ?: artist.getCover(CoverSize.MEDIUM))
                ?.uri?.let { ALBUM_COVER_URL + it }
            val paletteUrl = (artist.getCover(CoverSize.SMALL) ?: artist.getCover(CoverSize.MEDIUM))
                ?.uri?.let { ALBUM_COVER_URL + it } ?: portraitUrl
            val palette = rememberArtworkPalette(paletteUrl)
            val heroUrl = overview?.headerImageUrl ?: portraitUrl

            val likedTracks by viewModel.likedTracks.collectAsState()
            val likedTrackIds by viewModel.likedTrackIds.collectAsState(initial = emptySet())
            val isSaved by viewModel.isSaved.collectAsState()
            val albums by viewModel.albums.collectAsState()
            val singles by viewModel.singles.collectAsState()
            val popularTracks by viewModel.popularTracks.collectAsState()
            val currentTrack by viewModel.currentAudio.collectAsState(initial = null)
            val isPlaybackPlaying by viewModel.isPlaying.collectAsState(initial = false)
            var popularExpanded by rememberSaveable { mutableStateOf(false) }
            val swipeSettings = LocalSwipeGestureSettings.current
            val swipeHandler = LocalSwipeActionHandler.current

            val lazyList = rememberLazyListState()
            val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = HeroHeight - 80.dp)

            val playArtist: () -> Unit = {
                val first = popularTracks.firstOrNull()
                if (first != null) {
                    spirc.load(artist.toSpotifyUri(), first.toSpotifyUri())
                    viewModel.setTrack(first)
                } else {
                    spirc.load(artist.toSpotifyUri())
                }
            }
            val openRadio: () -> Unit = {
                scope.launch {
                    val radio = viewModel.radioPlaylistUri()
                    if (radio != null) onOpenUri(radio)
                    else InAppNotificationController.show(context.getString(R.string.artist_radio_unavailable))
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
                DetailPaletteGradientBackdrop(palette = palette)

                LazyColumn(
                    state = lazyList,
                    contentPadding = PaddingValues(bottom = ScreenBottomPadding + 24.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "artist_hero") {
                        ArtistHero(
                            name = artist.name,
                            imageUrl = heroUrl,
                            fadeColor = palette.backgroundTop,
                            verified = overview?.verified == true,
                            monthlyListeners = overview?.monthlyListeners,
                            isSaved = isSaved,
                            onPlay = playArtist,
                            onShuffle = { spirc.shuffleLoad(artist.uri) },
                            onToggleFollow = { viewModel.toggleSave() },
                            onMore = { showMenu = true },
                        )
                    }

                    if (likedTracks.isNotEmpty()) {
                        item(key = "artist_liked") {
                            LikedByYouRow(
                                likedCount = likedTracks.size,
                                artistName = artist.name,
                                artistImageUrl = portraitUrl,
                                containerColor = palette.surface,
                                onClick = { showLikedSheet = true },
                                modifier = Modifier.padding(
                                    start = MusiqueDimens.screenPadding,
                                    end = MusiqueDimens.screenPadding,
                                    top = 8.dp,
                                ),
                            )
                        }
                    }

                    overview?.pick?.let { pick ->
                        item(key = "artist_pick") {
                            ArtistPickCard(
                                pick = pick,
                                artistName = artist.name,
                                artistImageUrl = portraitUrl,
                                containerColor = palette.surface,
                                onClick = { onOpenUri(pick.item.uri) },
                            )
                        }
                    }

                    if (popularTracks.isNotEmpty() || isContentLoading) {
                        item(key = "top_songs_header") {
                            SectionHeader(
                                title = stringResource(R.string.artist_popular),
                                modifier = Modifier.padding(top = 24.dp, bottom = 12.dp),
                            )
                        }
                    }

                    if (popularTracks.isEmpty() && isContentLoading) {
                        items(5, key = { "top_song_skeleton_$it" }) { index ->
                            GroupedTrackItemContainer(index = index, count = 5, containerColor = palette.surface) {
                                CiderDetailTrackSkeletonRow(showArtwork = true)
                            }
                        }
                    }

                    val shownPopular = if (popularExpanded) popularTracks.take(10) else popularTracks.take(5)
                    itemsIndexed(shownPopular, key = { _, track -> "top_song_${track.uri}" }) { index, track ->
                        val isLiked = track.id in likedTrackIds
                        val (startGestures, endGestures) = rememberTrackGestures(track, isLiked)
                        val longPressAction = remember(swipeSettings, track) {
                            buildLongPressAction(swipeSettings, swipeHandler, track)
                        }
                        val showInfo = {
                            GlobalPopupController.show(PopupSpec.TrackInfo(track))
                        }
                        GroupedTrackItemContainer(
                            index = index,
                            count = shownPopular.size,
                            containerColor = Color.Transparent,
                            dividerStartInset = 96.dp,
                        ) {
                            SwipeableRowWithGestures(
                                startGestures = startGestures,
                                endGestures = endGestures,
                                containerColor = palette.surface,
                            ) {
                                CiderDetailTrackRow(
                                    trackIndex = index,
                                    title = track.name,
                                    durationMs = 0L,
                                    subtitle = playcounts[track.uri]?.let(::formatCount),
                                    showArtwork = true,
                                    artworkUrl = track.album?.getCover(CoverSize.SMALL)?.uri
                                        ?.let { ALBUM_COVER_URL + it },
                                    isExplicit = track.explicit,
                                    isCurrent = currentTrack?.uri == track.uri,
                                    isPlaying = isPlaybackPlaying,
                                    monochrome = LocalUiSettings.current.monochromeTracks,
                                    onClick = {
                                        spirc.load(artist.toSpotifyUri(), track.toSpotifyUri())
                                        viewModel.setTrack(track)
                                    },
                                    onLongClick = { longPressAction?.invoke() ?: showInfo() },
                                    onMoreClick = showInfo,
                                    onArtworkClick = { onArtworkClick(track) },
                                )
                            }
                        }
                    }

                    if (popularTracks.size > 5) {
                        item(key = "top_songs_more") {
                            TextPill(
                                text = stringResource(if (popularExpanded) R.string.artist_show_less else R.string.artist_see_more),
                                onClick = { popularExpanded = !popularExpanded },
                                modifier = Modifier.padding(start = MusiqueDimens.screenPadding, top = 12.dp),
                            )
                        }
                    }

                    val current = overview
                    if (current != null) {
                        overviewSections(
                            overview = current,
                            artistName = artist.name,
                            avatarUrl = current.avatarUrl ?: portraitUrl,
                            onOpenUri = onOpenUri,
                            onOpenRadio = openRadio,
                            onOpenDiscography = onOpenDiscography,
                            onOpenAbout = onOpenAbout,
                            onOpenShelf = onOpenShelf,
                            onOpenConcert = { concert ->
                                val id = concert.uri?.substringAfterLast(':') ?: return@overviewSections
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com/concert/$id"))
                                )
                            },
                        )
                    } else {
                        albumCarousel("albums", R.string.artist_albums, albums, onAlbumClick)
                        albumCarousel("singles", R.string.artist_singles_eps, singles, onAlbumClick)
                    }
                }

                DetailFloatingTopBar(
                    title = artist.name,
                    collapseFraction = collapseFraction,
                    onBack = onBack,
                    tintColor = palette.backgroundTop,
                    trailingContent = {
                        FloatingRoundButton(
                            onClick = { shareSpotifyLink(context, artist.uri) },
                            contentDescription = stringResource(R.string.common_share),
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(19.dp))
                        }
                    },
                )

                if (showLikedSheet) {
                    ArtistLikedTracksBottomSheet(
                        viewModel = viewModel,
                        onArtworkClick = onArtworkClick,
                        onDismiss = { showLikedSheet = false }
                    )
                }
                if (showMenu) {
                    ArtistInfoBottomSheet(
                        artist = artist,
                        isSaved = isSaved,
                        onDismiss = { showMenu = false },
                        onToggleSave = { viewModel.toggleSave() },
                        onAddToQueue = { swipeHandler.addToQueue(artist.uri) },
                        onPlayNext = { swipeHandler.playNext(artist.uri) },
                        onOpenRadio = openRadio,
                        onShare = { shareSpotifyLink(context, artist.uri) },
                    )
                }
            }
        }
    }
}

private fun LazyListScope.overviewSections(
    overview: ArtistOverview,
    artistName: String,
    avatarUrl: String?,
    onOpenUri: (String) -> Unit,
    onOpenRadio: () -> Unit,
    onOpenDiscography: (DiscographyFilter) -> Unit,
    onOpenAbout: () -> Unit,
    onOpenShelf: (String) -> Unit,
    onOpenConcert: (Concert) -> Unit,
) {
    val latest = overview.latestRelease
    val releases = (listOfNotNull(latest) + overview.popularReleases.items)
        .distinctBy { it.uri }
        .take(5)
    if (releases.isNotEmpty()) {
        item(key = "releases_header") {
            SectionHeader(
                title = stringResource(R.string.artist_popular_releases),
                modifier = Modifier.padding(top = 28.dp, bottom = 8.dp),
            )
        }
        items(releases, key = { "release_${it.uri}" }) { release ->
            ReleaseRow(
                release = release,
                subtitle = releaseSubtitle(release, latest = release.uri == latest?.uri),
                onClick = { onOpenUri(release.uri) },
            )
        }
        item(key = "releases_discography") {
            TextPill(
                text = stringResource(R.string.artist_see_discography),
                onClick = { onOpenDiscography(DiscographyFilter.All) },
                modifier = Modifier.padding(start = MusiqueDimens.screenPadding, top = 12.dp),
            )
        }
    }

    val featuring = overview.featuring.map { ShelfCard(it.uri, it.name, it.subtitle, it.imageUrl) } +
        ShelfCard(RADIO_CARD, "", null, avatarUrl)
    featuringShelf(featuring, artistName, onOpenUri, onOpenRadio, onOpenShelf)

    relatedShelf(overview, onOpenUri, onOpenShelf)

    appearsOnShelf(overview, onOpenUri, onOpenShelf)

    playlistShelves(overview, onOpenUri, onOpenShelf)

    if (overview.biography != null || overview.monthlyListeners != null || overview.gallery.isNotEmpty()) {
        item(key = "about_header") {
            SectionHeader(
                title = stringResource(R.string.common_about),
                modifier = Modifier.padding(top = 28.dp, bottom = 12.dp),
            )
        }
        item(key = "about_card") {
            AboutCard(overview = overview, fallbackImage = avatarUrl, onClick = onOpenAbout)
        }
    }

    if (overview.concerts.isNotEmpty()) {
        item(key = "tour_header") {
            SectionHeader(
                title = stringResource(R.string.artist_on_tour),
                modifier = Modifier.padding(top = 28.dp, bottom = 8.dp),
            )
        }
        items(overview.concerts.take(5), key = { "concert_${it.uri ?: it.title}_${it.isoDate}" }) { concert ->
            ConcertRow(concert = concert, onClick = { onOpenConcert(concert) })
        }
    }
}

private fun LazyListScope.featuringShelf(
    cards: List<ShelfCard>,
    artistName: String,
    onOpenUri: (String) -> Unit,
    onOpenRadio: () -> Unit,
    onOpenShelf: (String) -> Unit,
) {
    item(key = "featuring_header") {
        SectionHeader(
            title = stringResource(R.string.artist_featuring, artistName),
            actionLabel = if (cards.size > 6) stringResource(R.string.artist_show_all) else null,
            onClick = if (cards.size > 6) ({ onOpenShelf(ArtistShelf.FEATURING) }) else null,
            modifier = Modifier.padding(top = 28.dp, bottom = 12.dp),
        )
    }
    item(key = "featuring_row") {
        val radioTitle = stringResource(R.string.artist_radio, artistName)
        LazyRow(
            contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
            horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
        ) {
            items(cards, key = { "featuring_${it.uri}" }) { card ->
                val isRadio = card.uri == RADIO_CARD
                SquareCard(
                    title = if (isRadio) radioTitle else card.title,
                    subtitle = card.subtitle,
                    imageUrl = card.imageUrl,
                    monochrome = LocalUiSettings.current.monochromeAlbums,
                    onClick = { if (isRadio) onOpenRadio() else onOpenUri(card.uri) },
                )
            }
        }
    }
}

private fun LazyListScope.relatedShelf(
    overview: ArtistOverview,
    onOpenUri: (String) -> Unit,
    onOpenShelf: (String) -> Unit,
) {
    if (overview.related.isEmpty()) return
    item(key = "related_section") {
        SectionHeader(
            title = stringResource(R.string.artist_fans_also_like),
            actionLabel = stringResource(R.string.artist_show_all),
            onClick = { onOpenShelf(ArtistShelf.RELATED) },
            modifier = Modifier.padding(top = 28.dp, bottom = 12.dp),
        )
    }
    item(key = "related_cards") {
        LazyRow(
            contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
            horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
        ) {
            items(overview.related.take(10), key = { "related_${it.uri}" }) { artist ->
                SquareCard(
                    title = artist.name,
                    imageUrl = artist.imageUrl,
                    isCircular = true,
                    monochrome = LocalUiSettings.current.monochromeArtists,
                    onClick = { onOpenUri(artist.uri) },
                )
            }
        }
    }
}

private fun LazyListScope.appearsOnShelf(
    overview: ArtistOverview,
    onOpenUri: (String) -> Unit,
    onOpenShelf: (String) -> Unit,
) {
    if (overview.appearsOn.isEmpty()) return
    item(key = "appears_section") {
        SectionHeader(
            title = stringResource(R.string.artist_appears_on),
            actionLabel = stringResource(R.string.artist_show_all),
            onClick = { onOpenShelf(ArtistShelf.APPEARS_ON) },
            modifier = Modifier.padding(top = 28.dp, bottom = 12.dp),
        )
    }
    item(key = "appears_cards") {
        LazyRow(
            contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
            horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
        ) {
            items(overview.appearsOn.take(10), key = { "appears_${it.uri}" }) { release ->
                SquareCard(
                    title = release.name,
                    subtitle = release.artists.firstOrNull()?.name ?: releaseSubtitle(release),
                    imageUrl = release.coverUrl,
                    monochrome = LocalUiSettings.current.monochromeAlbums,
                    onClick = { onOpenUri(release.uri) },
                )
            }
        }
    }
}

private fun LazyListScope.playlistShelves(
    overview: ArtistOverview,
    onOpenUri: (String) -> Unit,
    onOpenShelf: (String) -> Unit,
) {
    listOf(
        Triple(ArtistShelf.PLAYLISTS, R.string.artist_playlists, overview.playlists),
        Triple(ArtistShelf.DISCOVERED_ON, R.string.artist_discovered_on, overview.discoveredOn),
    ).forEach { (key, title, list) ->
        if (list.isEmpty()) return@forEach
        item(key = "${key}_section") {
            SectionHeader(
                title = stringResource(title),
                actionLabel = if (list.size > 6) stringResource(R.string.artist_show_all) else null,
                onClick = if (list.size > 6) ({ onOpenShelf(key) }) else null,
                modifier = Modifier.padding(top = 28.dp, bottom = 12.dp),
            )
        }
        item(key = "${key}_cards") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
                horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
            ) {
                items(list.take(10), key = { "${key}_${it.uri}" }) { card ->
                    SquareCard(
                        title = card.name,
                        subtitle = card.subtitle,
                        imageUrl = card.imageUrl,
                        monochrome = LocalUiSettings.current.monochromeAlbums,
                        onClick = { onOpenUri(card.uri) },
                    )
                }
            }
        }
    }
}

private fun LazyListScope.albumCarousel(
    key: String,
    title: Int,
    albums: List<Album>,
    onAlbumClick: (Album) -> Unit,
) {
    if (albums.isEmpty()) return
    item(key = "${key}_header") {
        SectionHeader(
            title = stringResource(title),
            modifier = Modifier.padding(top = 28.dp, bottom = 12.dp),
        )
    }
    item(key = "${key}_row") {
        LazyRow(
            contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
            horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
        ) {
            items(albums, key = { "${key}_${it.uri}" }) { album ->
                SquareCard(
                    title = album.name,
                    subtitle = album.date.takeIf { it.isSet() }?.year?.toString(),
                    imageUrl = (album.getCover(CoverSize.MEDIUM) ?: album.covers.firstOrNull())
                        ?.uri?.let { ALBUM_COVER_URL + it },
                    monochrome = LocalUiSettings.current.monochromeAlbums,
                    onClick = { onAlbumClick(album) },
                )
            }
        }
    }
}

/** Full-bleed header image feathered into the page, with verified badge, name and listeners. */
@Composable
private fun ArtistHero(
    name: String,
    imageUrl: String?,
    fadeColor: Color,
    verified: Boolean,
    monthlyListeners: Long?,
    isSaved: Boolean,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onToggleFollow: () -> Unit,
    onMore: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(HeroHeight)
    ) {
        SmartImage(
            url = imageUrl,
            shape = androidx.compose.ui.graphics.RectangleShape,
            alignment = Alignment.TopCenter,
            contentDescription = null,
            monochrome = LocalUiSettings.current.monochromeArtists,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0f to Color.Black.copy(alpha = 0.35f),
                            0.22f to Color.Transparent,
                            0.40f to Color.Transparent,
                            0.62f to Color.Black.copy(alpha = 0.48f),
                            0.84f to fadeColor.copy(alpha = 0.90f),
                            1f to fadeColor,
                        )
                    )
                )
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = MusiqueDimens.screenPadding, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (verified) {
                    VerifiedBadge()
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(if (verified) R.string.artist_verified else R.string.home_kind_artist),
                    style = MusiqueType.eyebrow,
                    color = MusiqueColors.textSecondary,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = name,
                style = MusiqueType.artistName,
                color = MusiqueColors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (monthlyListeners != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.artist_monthly_listeners, formatCount(monthlyListeners)),
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                )
            }
            Spacer(Modifier.height(14.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FollowPill(isFollowing = isSaved, onClick = onToggleFollow)
                HeroCircleButton(
                    icon = Icons.Rounded.MoreHoriz,
                    contentDescription = stringResource(R.string.common_more_information),
                    onClick = onMore,
                    size = 44.dp,
                    containerColor = MusiqueColors.fillOnArtwork,
                )
                Spacer(Modifier.weight(1f))
                HeroCircleButton(
                    icon = Icons.Rounded.Shuffle,
                    contentDescription = stringResource(R.string.detail_shuffle),
                    onClick = onShuffle,
                )
                HeroCircleButton(
                    icon = Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(R.string.detail_play),
                    onClick = onPlay,
                    size = 52.dp,
                    containerColor = Color.White,
                    contentColor = MusiqueColors.onDarkPlay,
                )
            }
        }
    }
}

@Composable
private fun FollowPill(isFollowing: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Text(
        text = stringResource(if (isFollowing) R.string.artist_following else R.string.common_follow),
        style = MusiqueType.button,
        color = MusiqueColors.textPrimary,
        maxLines = 1,
        modifier = Modifier
            .pressScale(interaction, pressedScale = 0.94f)
            .clip(CircleShape)
            .background(if (isFollowing) MusiqueColors.fillOnArtwork else Color.Transparent)
            .border(1.dp, Color.White.copy(alpha = if (isFollowing) 0.20f else 0.5f), CircleShape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

@Composable
private fun TextPill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    Text(
        text = text,
        style = MusiqueType.navLabel,
        color = MusiqueColors.textPrimary,
        modifier = modifier
            .pressScale(interaction, pressedScale = 0.95f)
            .clip(CircleShape)
            .border(1.dp, Color.White.copy(alpha = 0.4f), CircleShape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun HeroCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    size: Dp = 44.dp,
    containerColor: Color = Color.White.copy(alpha = 0.16f),
    contentColor: Color = MusiqueColors.textPrimary,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(size)
            .pressScale(interaction, pressedScale = 0.9f, pressedAlpha = 0.8f)
            .clip(CircleShape)
            .background(containerColor)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClickLabel = contentDescription,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = contentColor,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

/** Spotify's "Liked songs: N songs by Artist" entry, which opens the artist's liked songs sheet. */
@Composable
private fun LikedByYouRow(
    likedCount: Int,
    artistName: String,
    artistImageUrl: String?,
    containerColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .pressScale(interaction, pressedScale = 0.98f)
            .clip(MusiqueShapes.card)
            .background(containerColor)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(MusiqueDimens.rowArtworkSize)) {
            SmartImage(
                url = artistImageUrl,
                imageSize = MusiqueDimens.rowArtworkSize,
                shape = CircleShape,
                monochrome = LocalUiSettings.current.monochromeArtists,
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(MusiqueColors.accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Favorite, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.artist_liked_songs),
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
                maxLines = 1,
            )
            Text(
                text = stringResource(R.string.artist_liked_songs_by, likedCount, artistName),
                style = MusiqueType.rowSubtitle,
                color = MusiqueColors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = stringResource(R.string.library_open_liked),
            tint = MusiqueColors.textTertiary,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** The artist's pinned item: their comment over the release, playlist or concert they picked. */
@Composable
private fun ArtistPickCard(
    pick: app.musique.core.catalog.ArtistPick,
    artistName: String,
    artistImageUrl: String?,
    containerColor: Color,
    onClick: () -> Unit,
) {
    Column(Modifier.padding(top = 24.dp)) {
        SectionHeader(title = stringResource(R.string.artist_pick), modifier = Modifier.padding(bottom = 12.dp))
        val interaction = remember { MutableInteractionSource() }
        Row(
            modifier = Modifier
                .padding(horizontal = MusiqueDimens.screenPadding)
                .fillMaxWidth()
                .pressScale(interaction, pressedScale = 0.98f)
                .clip(MusiqueShapes.card)
                .background(containerColor)
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SmartImage(
                url = pick.item.imageUrl ?: pick.backgroundUrl,
                imageSize = 84.dp,
                shape = RoundedCornerShape(8.dp),
                monochrome = LocalUiSettings.current.monochromeAlbums,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                if (pick.comment != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SmartImage(url = artistImageUrl, imageSize = 18.dp, shape = CircleShape)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = pick.comment,
                            style = MusiqueType.caption,
                            color = MusiqueColors.textSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Text(
                    text = pick.item.name,
                    style = MusiqueType.rowTitle,
                    color = MusiqueColors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = pick.item.subtitle ?: stringResource(R.string.artist_pick_by, artistName),
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AboutCard(overview: ArtistOverview, fallbackImage: String?, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .padding(horizontal = MusiqueDimens.screenPadding)
            .fillMaxWidth()
            .aspectRatio(1.1f)
            .pressScale(interaction, pressedScale = 0.98f)
            .clip(MusiqueShapes.cardLarge)
            .background(MusiqueColors.cardRaised)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
    ) {
        SmartImage(
            url = overview.gallery.firstOrNull() ?: fallbackImage,
            shape = androidx.compose.ui.graphics.RectangleShape,
            alignment = Alignment.TopCenter,
            monochrome = LocalUiSettings.current.monochromeArtists,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.35f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.85f),
                    )
                )
        )
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .padding(16.dp)
        ) {
            if (overview.worldRank != null) {
                Text(
                    text = stringResource(R.string.artist_world_rank, formatCount(overview.worldRank)),
                    style = MusiqueType.button,
                    color = Color.White,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0xFF4CB3FF))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
                Spacer(Modifier.height(8.dp))
            }
            overview.monthlyListeners?.let {
                Text(
                    text = stringResource(R.string.artist_monthly_listeners, formatCount(it)),
                    style = MusiqueType.rowTitle,
                    color = Color.White,
                )
            }
            overview.biography?.let {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = it,
                    style = MusiqueType.body,
                    color = Color.White.copy(alpha = 0.85f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ConcertRow(concert: Concert, onClick: () -> Unit) {
    val date = remember(concert.isoDate) {
        concert.isoDate?.let {
            runCatching { OffsetDateTime.parse(it) }.getOrNull()
        }
    }
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pressScale(interaction, pressedScale = 0.98f)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.White.copy(alpha = 0.1f)),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = date?.format(DateTimeFormatter.ofPattern("MMM"))?.uppercase().orEmpty(),
                style = MusiqueType.caption,
                color = MusiqueColors.textSecondary,
            )
            Text(
                text = date?.dayOfMonth?.toString().orEmpty(),
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = concert.city ?: concert.title,
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOfNotNull(
                    concert.venue,
                    date?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)),
                ).joinToString(" • "),
                style = MusiqueType.rowSubtitle,
                color = MusiqueColors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
