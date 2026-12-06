package app.musique.ui.screens.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.search.BrowseSection
import app.musique.core.search.BrowseTile
import app.musique.core.search.SearchItem
import app.musique.core.search.toArtist
import app.musique.core.search.toHomeItem
import app.musique.core.search.toTrack
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.musique.LargeTitleTopBar
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.SquareCard
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.navigation.Route
import app.musique.ui.components.navigation.popKeepingRoot
import app.musique.ui.screens.homeItemRoute
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.BrowseCategoryViewModel
import app.musique.ui.viewmodel.BrowseSectionViewModel

/** Where a browse card leads: its page, a profile or another category. */
private fun browseRoute(item: SearchItem): NavKey? = when (item.kind) {
    "user" -> Route.ProfileScreen(item.uri)
    "genre" -> Route.BrowseCategoryScreen(item.uri, item.title, item.color)
    else -> homeItemRoute(item.toHomeItem())
}

private fun longPressFor(item: SearchItem): (() -> Unit)? = when (item.kind) {
    "track" -> item.toTrack()?.let { track -> { GlobalPopupController.show(PopupSpec.TrackInfo(track)) } }
    "artist" -> item.toArtist()?.let { artist -> { GlobalPopupController.show(PopupSpec.ArtistInfo(artist)) } }
    else -> null
}

/** Songs and episodes play on tap; albums, playlists and tracks get a play button. */
@Composable
private fun BrowseCard(
    item: SearchItem,
    onOpen: (SearchItem) -> Unit,
    onPlay: (SearchItem) -> Unit,
    modifier: Modifier = Modifier,
    fill: Boolean = false,
) {
    SquareCard(
        title = item.title,
        subtitle = searchSubtitle(item, withKind = item.kind == "album").ifBlank { searchKindLabel(item) },
        imageUrl = item.imageUrl,
        isCircular = item.kind == "artist" || item.kind == "user",
        isExplicit = item.explicit,
        size = if (fill) null else MusiqueDimens.squareCardSize,
        onClick = { if (item.kind == "track" || item.kind == "episode") onPlay(item) else onOpen(item) },
        onPlayClick = if (item.kind in setOf("album", "playlist", "track", "episode")) ({ onPlay(item) }) else null,
        onLongClick = longPressFor(item),
        modifier = modifier,
    )
}

/** Loads more when the list is within a few rows of its end. */
@Composable
private fun PageAtEnd(listState: LazyListState, key: Any?, enabled: Boolean, loadMore: () -> Unit) {
    val nearEnd by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - 3
        }
    }
    LaunchedEffect(nearEnd, key, enabled) { if (nearEnd && enabled) loadMore() }
}

private fun LazyListScope.statusFooter(loading: Boolean, error: Boolean, empty: Boolean, onRetry: () -> Unit) {
    when {
        loading -> item(key = "loading") { SearchLoadingRow() }
        error -> item(key = "error") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = MusiqueDimens.screenPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.browse_category_failed),
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRetry) {
                    Text(stringResource(R.string.common_retry), color = MusiqueColors.textPrimary)
                }
            }
        }
        empty -> item(key = "empty") {
            SearchMessage(icon = null, title = stringResource(R.string.browse_category_empty))
        }
    }
}

private fun tileItems(tiles: List<BrowseTile>) = tiles.map { browseTileItem(it.title, it.imageUrl, it.color, it.uri) }

/**
 * A Spotify category page (Pop, Made For You, Charts, New Releases, Podcasts, moods...): a header in
 * the category's colour, then its shelves, more of them loading as you scroll.
 */
@Composable
fun BrowseCategoryScreen(
    pageUri: String,
    title: String,
    color: String?,
    backStack: NavBackStack<NavKey>,
    viewModel: BrowseCategoryViewModel,
) {
    LaunchedEffect(pageUri) { viewModel.load(pageUri, title, color) }
    val state by viewModel.state.collectAsState()
    val listState = rememberLazyListState()
    val collapseFraction = rememberCollapseFraction(listState)
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val tint = parseHexColor(state.color) ?: MusiqueColors.cardRaised

    PageAtEnd(listState, state.sections.size, state.nextOffset != null && state.sections.isNotEmpty(), viewModel::loadMore)

    val open: (SearchItem) -> Unit = { item -> browseRoute(item)?.let { backStack.add(it) } }
    val openTile: (BrowseTile) -> Unit = { tile -> backStack.add(Route.BrowseCategoryScreen(tile.uri, tile.title, tile.color)) }
    val openSection: (BrowseSection) -> Unit = { section -> backStack.add(Route.BrowseSectionScreen(section.uri, section.title)) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MusiqueColors.canvas)
    ) {
        // The category's colour washes the top of the page, like Spotify's genre headers.
        Box(
            Modifier
                .fillMaxWidth()
                .height(statusBarTop + 300.dp)
                .background(Brush.verticalGradient(listOf(tint.copy(alpha = 0.75f), MusiqueColors.canvas)))
        )
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(
                top = statusBarTop + MusiqueDimens.topBarHeight,
                bottom = ScreenBottomPadding + 24.dp,
            ),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (state.subtitle.isNotBlank()) {
                item(key = "subtitle") {
                    Text(
                        text = state.subtitle,
                        style = MusiqueType.rowSubtitle,
                        color = MusiqueColors.textSecondary,
                        modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding),
                    )
                }
            }
            state.sections.forEachIndexed { index, section ->
                item(key = "header_${index}_${section.uri}") {
                    SectionHeader(
                        title = section.title.ifBlank { state.title },
                        eyebrow = section.subtitle.ifBlank { null },
                        modifier = Modifier.padding(top = 22.dp, bottom = 8.dp),
                        onClick = if (section.hasShowAll) ({ openSection(section) }) else null,
                    )
                }
                if (section.tiles.isNotEmpty()) {
                    browseCategoryGrid(tileItems(section.tiles), keyPrefix = "tiles_$index") { tile ->
                        section.tiles.firstOrNull { it.uri == tile.uri }?.let(openTile)
                    }
                }
                if (section.items.isNotEmpty()) {
                    item(key = "shelf_${index}_${section.uri}") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
                            horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
                        ) {
                            itemsIndexed(section.items, key = { i, item -> "${i}_${item.uri}" }) { _, item ->
                                BrowseCard(item, onOpen = open, onPlay = viewModel::play)
                            }
                        }
                    }
                }
            }
            statusFooter(
                loading = state.loading,
                error = state.error,
                empty = !state.loading && !state.error && state.sections.isEmpty() && state.nextOffset == null,
                onRetry = viewModel::retry,
            )
        }

        LargeTitleTopBar(
            title = state.title,
            collapseFraction = collapseFraction,
            onBack = { backStack.popKeepingRoot() },
            barColor = MusiqueColors.canvas,
        )
    }
}

/** A category shelf's "Show all": every card, two per row, paged as you scroll. */
@Composable
fun BrowseSectionScreen(
    sectionUri: String,
    title: String,
    backStack: NavBackStack<NavKey>,
    viewModel: BrowseSectionViewModel,
) {
    LaunchedEffect(sectionUri) { viewModel.load(sectionUri, title) }
    val state by viewModel.state.collectAsState()
    val listState = rememberLazyListState()
    val collapseFraction = rememberCollapseFraction(listState)
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val section = state.section
    val rows = remember(section?.items) { section?.items.orEmpty().chunked(2) }
    val count = section?.items.orEmpty().size + section?.tiles.orEmpty().size

    PageAtEnd(listState, count, state.nextOffset != null && count > 0, viewModel::loadMore)

    val open: (SearchItem) -> Unit = { item -> browseRoute(item)?.let { backStack.add(it) } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MusiqueColors.canvas)
    ) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(
                top = statusBarTop + MusiqueDimens.topBarHeight,
                bottom = ScreenBottomPadding + 24.dp,
            ),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (state.subtitle.isNotBlank()) {
                item(key = "subtitle") {
                    Text(
                        text = state.subtitle,
                        style = MusiqueType.rowSubtitle,
                        color = MusiqueColors.textSecondary,
                        modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding).padding(bottom = 12.dp),
                    )
                }
            }
            section?.tiles?.takeIf { it.isNotEmpty() }?.let { tiles ->
                browseCategoryGrid(tileItems(tiles), keyPrefix = "tiles") { tile ->
                    tiles.firstOrNull { it.uri == tile.uri }?.let { backStack.add(Route.BrowseCategoryScreen(it.uri, it.title, it.color)) }
                }
            }
            itemsIndexed(rows, key = { index, _ -> "row_$index" }) { _, row ->
                Row(
                    modifier = Modifier
                        .padding(horizontal = MusiqueDimens.screenPadding)
                        .padding(bottom = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
                ) {
                    row.forEach { item ->
                        BrowseCard(item, onOpen = open, onPlay = viewModel::play, fill = true, modifier = Modifier.weight(1f))
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            statusFooter(
                loading = state.loading,
                error = state.error,
                empty = !state.loading && !state.error && count == 0 && state.nextOffset == null,
                onRetry = viewModel::retry,
            )
        }

        LargeTitleTopBar(
            title = state.title,
            collapseFraction = collapseFraction,
            onBack = { backStack.popKeepingRoot() },
        )
    }
}
