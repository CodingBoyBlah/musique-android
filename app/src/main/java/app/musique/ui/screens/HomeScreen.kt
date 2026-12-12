package app.musique.ui.screens

import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.home.HomeChip
import app.musique.core.home.HomeItem
import app.musique.core.home.hasShowAll
import app.musique.core.model.CoverSize
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.HomeJamCard
import app.musique.ui.components.KeepLandingScrollPosition
import app.musique.ui.components.SkeletonBox
import app.musique.ui.components.SmartImage
import app.musique.ui.components.landingItemKeys
import app.musique.ui.components.musique.BrowseFilterPill
import app.musique.ui.components.musique.FeaturedMediaCard
import app.musique.ui.components.musique.GroupedTrackList
import app.musique.ui.components.musique.LargeTitleTopBar
import app.musique.ui.components.musique.PortraitCard
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.SquareCard
import app.musique.ui.components.musique.TopBarAccountActions
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.navigation.Route
import app.musique.ui.components.rows.LocalRowContainerColor
import app.musique.ui.components.rows.SwipeableTrackRowConfigured
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.pressScale
import app.musique.ui.viewmodel.HomeViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedTransitionScope.HomeScreen(
    backStack: NavBackStack<NavKey>,
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel,
    onShowJam: () -> Unit,
) {
    val state = viewModel.uiState.collectAsState().value
    val avatar by viewModel.userImageUrl.collectAsState()
    val loggedIn by viewModel.isPlaybackLoggedIn.collectAsState()
    val online by viewModel.online.collectAsState(initial = true)
    val current by viewModel.currentAudio.collectAsState()
    val playing by viewModel.isPlaying.collectAsState()
    val jam = viewModel.jam.collectAsState().value
    val metadata by viewModel.trackMetadata.collectAsState()
    val likedIds by viewModel.likedIds.collectAsState()
    val tracks = metadata.takeIf { it.lease == state.lease }?.tracks.orEmpty()

    val listState = rememberLazyListState()
    val showOffline = loggedIn && (!online || state.lease == null) && state.hasContent
    val showLogin = state.lease == null && !state.hasContent
    val showChips = state.chips.isNotEmpty()
    val showWarning = !showOffline && (state.error != null || state.partial)
    val showShortcuts = state.shortcuts.isNotEmpty()
    val showShortcutsLoading = state.refreshing && !state.hasContent
    val showIdleJam = jam == null && state.facet.isEmpty()
    val showSectionsLoading = state.sections.isEmpty() && state.refreshing
    val showEmpty = !state.hasContent && !state.refreshing && state.error == null
    val sectionKeys = remember(state.sections) {
        state.sections.landingItemKeys { section ->
            // Older cached shelves without a Spotify URI use "home-<index>".
            section.id.takeUnless { it.isBlank() || it.startsWith("home-") }
                ?: "${section.kind}:${section.title}:${section.header?.uri.orEmpty()}"
        }
    }
    KeepLandingScrollPosition(listState, buildList {
        if (jam != null) add("jam_active")
        if (showLogin) {
            add("login")
        } else {
            if (showChips) add("chips")
            if (showOffline) add("offline")
            if (showWarning) add("warning")
            if (showShortcuts) add("shortcuts")
            else if (showShortcutsLoading) add("shortcuts_loading")
            if (showIdleJam && sectionKeys.isEmpty()) add("jam_idle")
            sectionKeys.forEachIndexed { index, key ->
                add("section_header_$key")
                add("section_body_$key")
                if (showIdleJam && index == 0) add("jam_idle")
            }
            if (showSectionsLoading) {
                add("sections_loading_header")
                add("sections_loading")
            }
            if (showEmpty) add("empty")
            add("source")
        }
    })
    val collapseFraction = rememberCollapseFraction(listState)
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val screenshotMode = LocalUiSettings.current.screenshotMode

    val open: (HomeItem) -> Unit = { item ->
        if (viewModel.canOpen(state.accountId)) homeItemRoute(item)?.let { backStack.add(it) }
    }
    val play: (HomeItem) -> Unit = { viewModel.play(it, state.accountId) }
    val tap: (HomeItem) -> Unit = { item -> if (item.playsOnTap()) play(item) else open(item) }
    val longPress: (HomeItem) -> (() -> Unit)? = { item ->
        val track = tracks[item.uri] ?: item.track
        when {
            item.kind == "track" -> {
                {
                    if (track != null) GlobalPopupController.show(PopupSpec.TrackInfo(track))
                }
            }
            item.kind == "episode" && item.parentUri != null -> { { open(item) } }
            else -> null
        }
    }

    val trackRow: @Composable (HomeItem) -> Unit = { item ->
        val track = tracks[item.uri] ?: item.track
        SwipeableTrackRowConfigured(
            track = track,
            currentAudio = current,
            isPlaybackPlaying = playing,
            isLiked = track?.id in likedIds,
            onRowClick = { play(item) },
            onArtworkClick = {
                if (viewModel.canOpen(state.accountId)) {
                    track?.album?.uri?.let { backStack.add(Route.AlbumScreen(it)) } ?: open(item)
                }
            },
            onArtistClick = { artist ->
                if (viewModel.canOpen(state.accountId)) backStack.add(Route.ArtistScreen(artist.uri))
            },
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MusiqueColors.canvas)
    ) {
        PullToRefreshBox(
            isRefreshing = state.refreshing && state.hasContent,
            onRefresh = viewModel::refresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(
                    top = statusBarTop + MusiqueDimens.topBarHeight,
                    bottom = ScreenBottomPadding + 24.dp,
                ),
                verticalArrangement = Arrangement.Top,
                modifier = Modifier.fillMaxSize(),
            ) {
                if (jam != null) {
                    item(key = "jam_active") {
                        HomeJamCard(
                            jam = jam,
                            onClick = onShowJam,
                            modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding).padding(top = 8.dp),
                        )
                    }
                }

                when {
                    showLogin -> item(key = "login") {
                        HomeMessage(
                            title = stringResource(if (loggedIn) R.string.home_connecting else R.string.connect_to_spotify),
                            message = stringResource(
                                if (loggedIn) R.string.home_connecting_description
                                else R.string.home_playback_login_description
                            ),
                            action = stringResource(if (loggedIn) R.string.common_retry else R.string.connect_to_spotify),
                            onClick = { if (loggedIn) viewModel.retry() else backStack.add(Route.SettingsScreen) },
                        )
                    }

                    else -> {
                        // Spotify's filter chips: All / Music / Podcasts (and a chip's own sub chips).
                        if (showChips) {
                            item(key = "chips") {
                                HomeChipsRow(
                                    chips = state.chips,
                                    selected = state.facet,
                                    onSelect = viewModel::selectFacet,
                                )
                            }
                        }

                        if (showOffline) {
                            item(key = "offline") {
                                Text(
                                    stringResource(R.string.downloads_offline_title),
                                    style = MusiqueType.rowSubtitle,
                                    color = MusiqueColors.textSecondary,
                                    modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
                                )
                            }
                        }
                        if (showWarning) {
                            item(key = "warning") {
                                Surface(
                                    color = MusiqueColors.cardRaised,
                                    shape = MusiqueShapes.cardLarge,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = MusiqueDimens.screenPadding)
                                        .padding(top = 8.dp, bottom = 8.dp)
                                        .border(
                                            MusiqueDimens.hairlineWidth,
                                            MusiqueColors.hairline,
                                            MusiqueShapes.cardLarge,
                                        ),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = stringResource(
                                                if (state.hasContent) R.string.home_partial_feed
                                                else R.string.home_feed_error
                                            ),
                                            style = MusiqueType.rowSubtitle,
                                            color = MusiqueColors.textSecondary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(onClick = viewModel::refresh) {
                                            Text(
                                                text = stringResource(R.string.common_retry),
                                                color = MusiqueColors.textPrimary,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // The shortcuts grid: Spotify's 8 recent and heavy-rotation items, two per row.
                        if (showShortcuts) {
                            item(key = "shortcuts") {
                                ShortcutsGrid(
                                    items = state.shortcuts.take(8),
                                    tracks = tracks,
                                    onOpen = tap,
                                    onLongClick = longPress,
                                )
                            }
                        } else if (showShortcutsLoading) {
                            item(key = "shortcuts_loading") { ShortcutsGridSkeleton() }
                        }

                        fun idleJam() {
                            item(key = "jam_idle") {
                                HomeJamCard(
                                    jam = null,
                                    onClick = onShowJam,
                                    modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding).padding(top = 22.dp),
                                )
                            }
                        }

                        if (showIdleJam && state.sections.isEmpty()) idleJam()

                        // Every shelf Spotify's home returns, in its order, with its own titles.
                        state.sections.forEachIndexed { index, section ->
                            val sectionKey = sectionKeys[index]
                            val (prefix, title) = splitSectionTitle(section.title)
                            val eyebrow = section.subtitle.takeIf { it.isNotBlank() && prefix == null } ?: prefix
                            val seedImage = section.header?.imageUrl
                                ?: if (prefix != null) section.items.firstOrNull()?.let { resolveHomeArtwork(it, tracks) } else null
                            item(key = "section_header_$sectionKey") {
                                SectionHeader(
                                    modifier = HomeHeaderSpacing,
                                    title = title,
                                    eyebrow = eyebrow,
                                    seedArtworkUrl = seedImage,
                                    onClick = when {
                                        section.hasShowAll() -> { { backStack.add(Route.HomeSectionScreen(section.id, section.title)) } }
                                        section.header != null -> { { open(section.header) } }
                                        else -> null
                                    },
                                )
                            }
                            item(key = "section_body_$sectionKey") {
                                // Cider's tall portrait cards lead the page; the rest are square shelves.
                                if (index == 0 && section.items.any { it.kind != "track" }) {
                                    PortraitCarousel(
                                        items = section.items,
                                        tracks = tracks,
                                        onTap = tap,
                                        onPlay = play,
                                        onLongClick = longPress,
                                    )
                                } else {
                                    HomeSquareSection(
                                        items = section.items,
                                        tracks = tracks,
                                        onTap = tap,
                                        onPlay = play,
                                        onLongClick = longPress,
                                        trackRow = trackRow,
                                    )
                                }
                            }
                            if (showIdleJam && index == 0) idleJam()
                        }

                        if (showSectionsLoading) {
                            item(key = "sections_loading_header") {
                                SkeletonBox(
                                    modifier = HomeHeaderSpacing
                                        .padding(horizontal = MusiqueDimens.screenPadding)
                                        .width(180.dp)
                                        .height(22.dp),
                                    shape = MusiqueShapes.artworkSmall,
                                )
                            }
                            item(key = "sections_loading") { PortraitCarouselSkeleton() }
                        }

                        if (showEmpty) {
                            item(key = "empty") {
                                HomeMessage(
                                    title = stringResource(R.string.home_feed_empty),
                                    message = stringResource(R.string.home_feed_empty_description),
                                    action = stringResource(R.string.common_retry),
                                    onClick = viewModel::refresh,
                                )
                            }
                        }

                        item(key = "source") {
                            Text(
                                text = stringResource(R.string.home_source_description),
                                style = MusiqueType.caption,
                                color = MusiqueColors.textTertiary,
                                modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding).padding(top = 32.dp),
                            )
                        }
                    }
                }
            }
        }

        LargeTitleTopBar(
            title = stringResource(R.string.home_title),
            collapseFraction = collapseFraction,
            trailingContent = {
                TopBarAccountActions(
                    avatarUrl = avatar,
                    screenshotMode = screenshotMode,
                    onDevicesClick = { GlobalPopupController.show(PopupSpec.PlaybackDevices()) },
                    onProfileClick = { backStack.add(Route.SettingsScreen) },
                    onRecentsClick = { backStack.add(Route.RecentsScreen) },
                )
            },
        )
    }
}

/**
 * Spotify's chip row. With nothing picked it reads All / Music / Podcasts; once a chip is picked it shows a
 * clear button, the picked chip, and that chip's own sub chips (Music > Following), as on Spotify mobile.
 */
@Composable
private fun HomeChipsRow(
    chips: List<HomeChip>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val parent = chips.firstOrNull { it.id == selected || it.subChips.any { sub -> sub.id == selected } }
    LazyRow(
        contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (parent == null) {
            item(key = "chip_all") { BrowseFilterPill(stringResource(R.string.home_filter_all), selected = true, onClick = { }) }
            items(chips, key = { "chip_${it.id}" }) { chip ->
                BrowseFilterPill(chip.label, selected = false, onClick = { onSelect(chip.id) })
            }
        } else {
            item(key = "chip_clear") {
                val clearLabel = stringResource(R.string.home_filter_clear)
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(MusiqueColors.cardRaised)
                        .clickable(role = Role.Button, onClickLabel = clearLabel) { onSelect(selected) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = clearLabel,
                        tint = MusiqueColors.textPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            item(key = "chip_${parent.id}") {
                // Tapping the picked parent while a sub chip is on goes back to the parent alone.
                BrowseFilterPill(parent.label, selected = true, onClick = { onSelect(parent.id) })
            }
            items(parent.subChips, key = { "chip_${it.id}" }) { sub ->
                BrowseFilterPill(sub.label, selected = sub.id == selected, onClick = { onSelect(sub.id) })
            }
        }
    }
}

/** Spotify's shortcuts: up to eight compact tiles, two per row, artwork on the leading edge. */
@Composable
private fun ShortcutsGrid(
    items: List<HomeItem>,
    tracks: Map<String, Track>,
    onOpen: (HomeItem) -> Unit,
    onLongClick: (HomeItem) -> (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MusiqueDimens.screenPadding)
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { item ->
                    key(item.uri) {
                        ShortcutTile(
                            item = item,
                            imageUrl = resolveHomeArtwork(item, tracks),
                            onClick = { onOpen(item) },
                            onLongClick = onLongClick(item),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShortcutTile(
    item: HomeItem,
    imageUrl: String?,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .heightIn(min = 52.dp)
            .pressScale(interaction, pressedScale = 0.97f, pressedAlpha = 0.84f)
            .clip(MusiqueShapes.tile)
            .background(MusiqueColors.card)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val artShape = MusiqueShapes.artworkSmall
        when {
            item.kind == "collection" && imageUrl == null -> CollectionArt(Icons.Rounded.Favorite, LikedSongsGradient, artShape)
            item.kind == "your-episodes" && imageUrl == null -> CollectionArt(Icons.Rounded.Bookmark, YourEpisodesGradient, artShape)
            else -> SmartImage(
                url = imageUrl,
                modifier = Modifier.size(44.dp),
                shape = if (item.kind == "artist") CircleShape else artShape,
            )
        }
        Text(
            text = item.title,
            style = MusiqueType.cardSubtitle,
            fontWeight = FontWeight.SemiBold,
            color = MusiqueColors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 9.dp, end = 5.dp).weight(1f),
        )
    }
}

@Composable
private fun CollectionArt(icon: ImageVector, colors: List<Color>, shape: Shape) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .background(Brush.linearGradient(colors), shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
    }
}

private val LikedSongsGradient = listOf(Color(0xFF450AF5), Color(0xFFC4EFD9))
private val YourEpisodesGradient = listOf(Color(0xFF00644E), Color(0xFF27856A))

@Composable
private fun ShortcutsGridSkeleton() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MusiqueDimens.screenPadding)
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        repeat(4) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(2) {
                    SkeletonBox(
                        modifier = Modifier.weight(1f).height(52.dp),
                        shape = MusiqueShapes.tile,
                    )
                }
            }
        }
    }
}

@Composable
private fun PortraitCarousel(
    items: List<HomeItem>,
    tracks: Map<String, Track>,
    onTap: (HomeItem) -> Unit,
    onPlay: (HomeItem) -> Unit,
    onLongClick: (HomeItem) -> (() -> Unit)?,
) {
    val single = items.singleOrNull()
    if (single != null) {
        FeaturedMediaCard(
            title = single.title,
            typeLabel = homeKind(single.kind),
            detail = single.subtitle,
            artworkUrl = resolveHomeArtwork(single, tracks),
            isArtist = single.kind == "artist",
            onOpen = { onTap(single) },
            onPlay = playAction(single, onPlay),
            onLongClick = onLongClick(single),
        )
        return
    }

    LazyRow(
        contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        itemsIndexed(items, key = { index, item -> "portrait_${index}_${item.uri}" }) { _, item ->
            PortraitCard(
                title = item.title,
                eyebrow = homeKind(item.kind),
                subtitle = item.subtitle.ifBlank { null },
                imageUrl = resolveHomeArtwork(item, tracks),
                onClick = { onTap(item) },
                onPlayClick = playAction(item, onPlay),
                onLongClick = onLongClick(item),
            )
        }
    }
}

@Composable
private fun HomeSquareSection(
    items: List<HomeItem>,
    tracks: Map<String, Track>,
    onTap: (HomeItem) -> Unit,
    onPlay: (HomeItem) -> Unit,
    onLongClick: (HomeItem) -> (() -> Unit)?,
    trackRow: @Composable (HomeItem) -> Unit,
) {
    val cards = items.filter { it.kind != "track" }
    val trackItems = items.filter { it.kind == "track" }
    // Until track metadata arrives, show tracks as cards from the feed's own fields.
    val tracksAsCards = cards.isEmpty() && trackItems.all { (tracks[it.uri] ?: it.track) == null }
    val carouselItems = if (tracksAsCards) trackItems else cards

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (carouselItems.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
                horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
            ) {
                itemsIndexed(carouselItems, key = { index, item -> "card_${index}_${item.uri}" }) { _, item ->
                    SquareCard(
                        title = item.title,
                        subtitle = item.subtitle.ifBlank { homeKind(item.kind) },
                        imageUrl = resolveHomeArtwork(item, tracks),
                        isCircular = item.kind == "artist",
                        onClick = { onTap(item) },
                        onPlayClick = playAction(item, onPlay),
                        onLongClick = onLongClick(item),
                    )
                }
            }
        }

        // Swipeable rows stay vertical: a horizontal carousel would steal their swipe gestures.
        if (trackItems.isNotEmpty() && !tracksAsCards) {
            GroupedTrackList(
                containerColor = MusiqueColors.card,
                modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding),
            ) {
                CompositionLocalProvider(LocalRowContainerColor provides MusiqueColors.card) {
                    trackItems.forEachIndexed { index, item ->
                        key(index, item.uri) {
                            trackRow(item)
                        }
                    }
                }
            }
        }
    }
}

/** Liked Songs and Your Episodes open their page; everything else can be started from its card. */
private fun playAction(item: HomeItem, onPlay: (HomeItem) -> Unit): (() -> Unit)? =
    if (item.kind == "collection" || item.kind == "your-episodes") null else ({ onPlay(item) })

private fun resolveHomeArtwork(item: HomeItem, tracks: Map<String, Track>): String? {
    item.imageUrl?.takeIf { it.isNotBlank() }?.let { return it }
    val track = tracks[item.uri] ?: item.track ?: return null
    val coverUri = track.album?.getCover(CoverSize.LARGE)?.uri
        ?: track.album?.getCover(CoverSize.MEDIUM)?.uri
        ?: track.album?.getCover(CoverSize.SMALL)?.uri
        ?: return null
    return ALBUM_COVER_URL + coverUri
}

private fun splitSectionTitle(rawTitle: String): Pair<String?, String> {
    val prefixes = listOf("More like ", "Similar to ", "Because you listened to ", "New release from ", "New releases from ")
    for (prefix in prefixes) {
        if (rawTitle.startsWith(prefix, ignoreCase = true) && rawTitle.length > prefix.length) {
            return rawTitle.take(prefix.length).trim() to rawTitle.drop(prefix.length).trim()
        }
    }
    return null to rawTitle
}

@Composable
internal fun homeKind(kind: String): String = stringResource(
    when (kind) {
        "album" -> R.string.home_kind_album
        "playlist" -> R.string.home_kind_playlist
        "artist" -> R.string.home_kind_artist
        "show" -> R.string.home_kind_show
        "episode" -> R.string.home_kind_episode
        "audiobook" -> R.string.home_kind_audiobook
        "collection", "your-episodes" -> R.string.home_kind_playlist
        else -> R.string.home_kind_track
    }
)

@Composable
private fun PortraitCarouselSkeleton() {
    LazyRow(
        contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
        horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
    ) {
        items(3) {
            SkeletonBox(
                modifier = Modifier
                    .width(MusiqueDimens.portraitCardWidth)
                    .height(MusiqueDimens.portraitCardHeight),
                shape = MusiqueShapes.cardLarge,
            )
        }
    }
}

@Composable
private fun HomeMessage(
    title: String,
    message: String,
    action: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = MusiqueShapes.cardLarge,
        color = MusiqueColors.card,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MusiqueDimens.screenPadding)
            .border(MusiqueDimens.hairlineWidth, MusiqueColors.hairline, MusiqueShapes.cardLarge),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .background(MusiqueColors.fillOnArtwork, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = title,
                style = MusiqueType.sectionTitle,
                color = MusiqueColors.textPrimary,
            )
            Text(
                text = message,
                style = MusiqueType.rowSubtitle,
                color = MusiqueColors.textSecondary,
            )
            Button(
                onClick = onClick,
                shape = MusiqueShapes.actionButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White,
                    contentColor = MusiqueColors.onDarkPlay,
                ),
            ) {
                Text(
                    text = action,
                    style = MusiqueType.button,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private val HomeHeaderSpacing = Modifier.padding(top = MusiqueDimens.sectionSpacing, bottom = 12.dp)
