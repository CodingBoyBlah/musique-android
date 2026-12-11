package app.musique.ui.screens

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.NoAccounts
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.model.toOutifyUri
import app.musique.core.search.BrowsePage
import app.musique.core.search.SearchFilter
import app.musique.core.search.SearchItem
import app.musique.core.search.SearchResults
import app.musique.core.search.section
import app.musique.core.search.toArtist
import app.musique.core.search.toHomeItem
import app.musique.core.search.toTrack
import app.musique.fabBottomPadding
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.KeepLandingScrollPosition
import app.musique.ui.components.landingItemKeys
import app.musique.ui.components.musique.CapsuleSearchField
import app.musique.ui.components.musique.FloatingRoundButton
import app.musique.ui.components.musique.LargeTitleTopBar
import app.musique.ui.components.musique.SquareCard
import app.musique.ui.components.musique.TopBarIconButton
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.navigation.Route
import app.musique.ui.components.rows.SwipeableTrackRowConfigured
import app.musique.ui.screens.search.BrowseCategoryRow
import app.musique.ui.screens.search.SearchEntityRow
import app.musique.ui.screens.search.SearchHeaderAction
import app.musique.ui.screens.search.SearchLoadingRow
import app.musique.ui.screens.search.SearchMessage
import app.musique.ui.screens.search.SearchPill
import app.musique.ui.screens.search.SearchSectionHeader
import app.musique.ui.screens.search.SearchSkeletonRow
import app.musique.ui.screens.search.SearchTopResultCard
import app.musique.ui.screens.search.browseCategoryGrid
import app.musique.ui.screens.search.browseTileItem
import app.musique.ui.screens.search.searchKindLabel
import app.musique.ui.screens.search.searchSubtitle
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.FilterPage
import app.musique.ui.viewmodel.SearchViewModel
import kotlinx.coroutines.launch

/** How many rows of each category the "All" view shows before "See all". */
private const val ALL_ROWS = 4

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedTransitionScope.SearchScreen(
    backStack: NavBackStack<NavKey>,
    viewModel: SearchViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsState()
    val browse by viewModel.browse.collectAsState()
    val history by viewModel.history.collectAsState()
    val isLoggedIn by viewModel.isLoggedIn.collectAsState()
    val currentAudio by viewModel.currentAudio.collectAsState()
    val isPlaying by viewModel.isPlaying.collectAsState()

    val listState = rememberLazyListState()
    val collapseFraction = rememberCollapseFraction(listState)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    var fieldFocused by remember { mutableStateOf(false) }
    var showAdvancedSheet by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val query = state.query
    val results = state.results?.takeIf { query.isNotBlank() }
    val browsePage = browse.page
    val browseSectionKeys = remember(browsePage) {
        browsePage?.sections.orEmpty().landingItemKeys { section ->
            section.uri.ifBlank { "${section.kind}:${section.title}" }
        }
    }
    val browseItemKeys = remember(browsePage, browseSectionKeys) {
        buildList {
            browsePage?.sections?.forEachIndexed { index, section ->
                val sectionKey = browseSectionKeys[index]
                add("browse_header_$sectionKey")
                for (tileIndex in section.tiles.indices step 2) {
                    add(browseRowKey(sectionKey, section.tiles[tileIndex].uri))
                }
                if (section.items.isNotEmpty()) add("browse_items_$sectionKey")
            }
        }
    }
    KeepLandingScrollPosition(listState, browseItemKeys.takeIf { query.isBlank() && !fieldFocused })

    val showScrollToTop by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 4 }
    }

    // Typing, focusing or picking a chip starts the list from the top, like Spotify.
    LaunchedEffect(state.filter, results?.query, fieldFocused && query.isBlank()) { listState.scrollToItem(0) }

    BackHandler(enabled = query.isNotEmpty() || fieldFocused) {
        if (query.isNotEmpty()) viewModel.onQueryChange("") else focusManager.clearFocus()
    }

    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { spoken ->
                    viewModel.onQueryChange(spoken)
                    focusManager.clearFocus()
                }
        }
    }
    val voicePrompt = stringResource(R.string.search_what_to_listen)
    val voiceUnavailable = stringResource(R.string.search_voice_unavailable)
    val startVoiceSearch: () -> Unit = {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, voicePrompt)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        try {
            voiceLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, voiceUnavailable, Toast.LENGTH_SHORT).show()
        }
    }

    /** Opens [item] (and remembers it in recent searches when it came from results). */
    val open: (SearchItem, Boolean) -> Unit = { item, remember ->
        if (remember) viewModel.addToHistory(item)
        keyboard?.hide()
        when (item.kind) {
            "user" -> backStack.add(Route.ProfileScreen(item.uri))
            "genre" -> backStack.add(Route.BrowseCategoryScreen(item.uri, item.title, item.color))
            "track", "episode" -> viewModel.play(item)
            else -> homeItemRoute(item.toHomeItem())?.let { backStack.add(it) }
        }
    }
    val play: (SearchItem) -> Unit = { item ->
        viewModel.addToHistory(item)
        when (item.kind) {
            "artist", "show", "audiobook", "user", "genre" -> open(item, false)
            else -> viewModel.play(item)
        }
    }
    val longPress: (SearchItem) -> (() -> Unit)? = { item ->
        when (item.kind) {
            "artist" -> item.toArtist()?.let { artist -> { GlobalPopupController.show(PopupSpec.ArtistInfo(artist)) } }
            "track" -> item.toTrack()?.let { track -> { GlobalPopupController.show(PopupSpec.TrackInfo(track)) } }
            else -> null
        }
    }

    /** A song row with the standard swipe actions and track menu. */
    val trackRow: @Composable (SearchItem, Boolean) -> Unit = { item, fromHistory ->
        val track = remember(item) { item.toTrack() }
        val liked by produceState(false, item.uri) {
            if (track != null) viewModel.isLiked(track.toOutifyUri()).collect { value = it }
        }
        SwipeableTrackRowConfigured(
            track = track,
            currentAudio = currentAudio,
            isPlaybackPlaying = isPlaying,
            isLiked = liked,
            onRowClick = { open(item, !fromHistory) },
            onArtistClick = { backStack.add(Route.ArtistScreen(it.uri)) },
            onArtworkClick = {
                track?.album?.uri?.let { backStack.add(Route.AlbumScreen(it)) } ?: backStack.add(Route.TrackScreen(item.uri))
            },
        )
    }

    /** Any result as a row: songs get the track row, everything else the entity row. */
    val resultRow: @Composable (SearchItem) -> Unit = { item ->
        if (item.kind == "track" && item.artists.isNotEmpty()) {
            trackRow(item, false)
        } else {
            SearchEntityRow(item = item, onClick = { open(item, true) }, onLongClick = longPress(item))
        }
    }

    val card: @Composable (SearchItem) -> Unit = { item ->
        SquareCard(
            title = item.title,
            subtitle = searchSubtitle(item, withKind = item.kind == "album"),
            imageUrl = item.imageUrl,
            isCircular = item.kind == "artist" || item.kind == "user",
            isExplicit = item.explicit,
            onClick = { open(item, true) },
            onPlayClick = if (item.kind in setOf("album", "playlist", "track")) ({ play(item) }) else null,
            onLongClick = longPress(item),
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MusiqueColors.canvas)
    ) {
        Column(Modifier.fillMaxSize()) {
            LargeTitleTopBar(
                title = stringResource(R.string.search),
                collapseFraction = collapseFraction,
                barColor = MusiqueColors.canvas,
            )
            // Pinned under the title while the page scrolls.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = MusiqueDimens.screenPadding, end = 8.dp, top = 4.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CapsuleSearchField(
                    query = query,
                    onQueryChange = viewModel::onQueryChange,
                    placeholder = stringResource(R.string.search_what_to_listen),
                    isLoading = state.loading,
                    onSearch = { focusManager.clearFocus() },
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { fieldFocused = it.hasFocus },
                    trailingContent = if (query.isEmpty()) {
                        {
                            IconButton(onClick = startVoiceSearch, modifier = Modifier.size(36.dp)) {
                                Icon(
                                    Icons.Rounded.Mic,
                                    contentDescription = stringResource(R.string.search_voice),
                                    tint = MusiqueColors.iconInactive,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    } else null,
                )
                if (query.isNotEmpty()) {
                    TopBarIconButton(
                        icon = Icons.Rounded.Tune,
                        contentDescription = stringResource(R.string.cd_advanced_search),
                        onClick = { showAdvancedSheet = true },
                        tint = MusiqueColors.textPrimary,
                    )
                } else if (fieldFocused) {
                    // Leaves recent searches for the browse page, like Spotify's Cancel.
                    TextButton(onClick = { focusManager.clearFocus(); keyboard?.hide() }) {
                        Text(stringResource(R.string.common_cancel), style = MusiqueType.button, color = MusiqueColors.textPrimary)
                    }
                }
            }
            if (results != null && !results.isEmpty) {
                FilterChips(
                    chips = results.chips,
                    selected = state.filter,
                    onSelect = viewModel::selectFilter,
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = ScreenBottomPadding + 16.dp),
            ) {
                when {
                    query.isBlank() && fieldFocused -> recentSearches(
                        history = history,
                        onOpen = { open(it, true) },
                        onRemove = viewModel::removeFromHistory,
                        onClear = viewModel::clearHistory,
                    )

                    query.isBlank() -> {
                        if (!isLoggedIn && browse.page == null) {
                            item(key = "logged_out") {
                                SearchMessage(
                                    icon = Icons.Rounded.NoAccounts,
                                    title = stringResource(R.string.login_required),
                                    action = stringResource(R.string.connect_to_spotify),
                                    onAction = { backStack.add(Route.SettingsScreen) },
                                )
                            }
                        } else {
                            browseLanding(
                                browse = browsePage,
                                sectionKeys = browseSectionKeys,
                                loading = browse.loading,
                                error = browse.error,
                                onRetry = viewModel::retryBrowse,
                                onTile = { uri, title, color -> backStack.add(Route.BrowseCategoryScreen(uri, title, color)) },
                                card = card,
                            )
                        }
                    }

                    !isLoggedIn -> item(key = "logged_out") {
                        SearchMessage(
                            icon = Icons.Rounded.NoAccounts,
                            title = stringResource(R.string.login_required),
                            action = stringResource(R.string.connect_to_spotify),
                            onAction = { backStack.add(Route.SettingsScreen) },
                        )
                    }

                    results == null && state.error -> item(key = "error") {
                        SearchMessage(
                            icon = Icons.Rounded.SearchOff,
                            title = stringResource(R.string.search_failed),
                            action = stringResource(R.string.common_retry),
                            onAction = viewModel::retry,
                        )
                    }

                    results == null -> items(8, key = { "skeleton_$it" }) { SearchSkeletonRow(round = it == 0) }

                    results.isEmpty -> item(key = "no_results") {
                        SearchMessage(
                            icon = Icons.Rounded.SearchOff,
                            title = stringResource(R.string.search_no_results_for, results.query),
                            message = stringResource(R.string.search_no_results_hint),
                        )
                    }

                    state.filter == null -> allResults(
                        results = results,
                        onOpen = { open(it, true) },
                        onPlay = play,
                        onSeeAll = viewModel::selectFilter,
                        resultRow = resultRow,
                        card = card,
                        onGenre = { open(it, true) },
                    )

                    else -> filterResults(
                        filter = state.filter!!,
                        results = results,
                        pages = state.pages,
                        resultRow = resultRow,
                        card = card,
                        onGenre = { open(it, true) },
                        onRetry = viewModel::retryPage,
                    )
                }
            }
        }

        // Infinite scroll for the selected filter (episodes page under Podcasts & Shows).
        val pagedCategory = state.filter?.let { if (it == SearchFilter.PODCASTS) "episodes" else it.category }
        val nearEnd by remember {
            derivedStateOf {
                val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                last >= listState.layoutInfo.totalItemsCount - 6
            }
        }
        val pagedPage = pagedCategory?.let { state.pages[it] }
        LaunchedEffect(nearEnd, pagedCategory, pagedPage?.items?.size, pagedPage?.nextOffset) {
            if (nearEnd && pagedCategory != null && pagedPage != null && pagedPage.items.isNotEmpty()) {
                viewModel.loadMore(pagedCategory)
            }
        }

        AnimatedVisibility(
            visible = showScrollToTop,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = fabBottomPadding(currentAudio != null)),
        ) {
            FloatingRoundButton(
                onClick = { scope.launch { listState.scrollToItem(0) } },
                contentDescription = stringResource(R.string.common_scroll_to_top),
            ) {
                Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = null, modifier = Modifier.size(22.dp))
            }
        }
    }

    if (showAdvancedSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAdvancedSheet = false },
            sheetState = sheetState,
        ) {
            AdvancedSearchContent(
                onSearch = { advancedQuery ->
                    viewModel.onQueryChange(advancedQuery)
                    showAdvancedSheet = false
                },
            )
        }
    }
}

/** "All", then Spotify's chips in its order (Songs, Artists, Playlists, Albums, Podcasts & Shows...). */
@Composable
private fun FilterChips(chips: List<String>, selected: SearchFilter?, onSelect: (SearchFilter?) -> Unit) {
    val filters = remember(chips) {
        chips.mapNotNull { chip -> if (chip == "EPISODES") SearchFilter.PODCASTS else SearchFilter.fromChip(chip) }
            .distinct()
    }
    Row(
        modifier = Modifier
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = MusiqueDimens.screenPadding, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SearchPill(
            text = stringResource(R.string.search_filter_top_results),
            selected = selected == null,
            onClick = { onSelect(null) },
        )
        filters.forEach { filter ->
            SearchPill(
                text = filterLabel(filter),
                selected = selected == filter,
                onClick = { onSelect(if (selected == filter) null else filter) },
            )
        }
    }
}

@Composable
private fun filterLabel(filter: SearchFilter): String = stringResource(
    when (filter) {
        SearchFilter.SONGS -> R.string.search_filter_songs
        SearchFilter.ARTISTS -> R.string.search_filter_artists
        SearchFilter.PLAYLISTS -> R.string.search_filter_playlists
        SearchFilter.ALBUMS -> R.string.search_filter_albums
        SearchFilter.PODCASTS -> R.string.search_filter_podcasts
        SearchFilter.AUDIOBOOKS -> R.string.search_filter_audiobooks
        SearchFilter.PROFILES -> R.string.search_filter_profiles
        SearchFilter.GENRES -> R.string.search_filter_genres
    }
)

/** Recent searches: everything opened or played from search, newest first. */
private fun LazyListScope.recentSearches(
    history: List<SearchItem>,
    onOpen: (SearchItem) -> Unit,
    onRemove: (String) -> Unit,
    onClear: () -> Unit,
) {
    if (history.isEmpty()) {
        item(key = "recent_empty") {
            SearchMessage(
                icon = null,
                title = stringResource(R.string.search_recent_empty_title),
                message = stringResource(R.string.search_recent_empty_message),
            )
        }
        return
    }
    item(key = "recent_header") {
        SearchSectionHeader(text = stringResource(R.string.search_recent))
    }
    itemsIndexed(history, key = { _, item -> "recent_${item.uri}" }) { _, item ->
        SearchEntityRow(
            item = item,
            onClick = { onOpen(item) },
            trailing = {
                IconButton(onClick = { onRemove(item.uri) }) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.cd_remove_from_history),
                        tint = MusiqueColors.textTertiary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            },
            modifier = Modifier.animateItem(),
        )
    }
    item(key = "recent_clear") {
        Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
            SearchPill(text = stringResource(R.string.search_clear_recent), selected = false, onClick = onClear)
        }
    }
}

/** The landing page: Spotify's own browse sections (Start browsing, Browse all...) as tiles. */
private fun LazyListScope.browseLanding(
    browse: BrowsePage?,
    sectionKeys: List<String>,
    loading: Boolean,
    error: Boolean,
    onRetry: () -> Unit,
    onTile: (String, String, String?) -> Unit,
    card: @Composable (SearchItem) -> Unit,
) {
    if (browse == null) {
        if (error) {
            item(key = "browse_error") {
                SearchMessage(
                    icon = null,
                    title = stringResource(R.string.search_browse_failed),
                    action = stringResource(R.string.common_retry),
                    onAction = onRetry,
                )
            }
        } else if (loading) {
            item(key = "browse_loading") { SearchLoadingRow() }
        }
        return
    }
    browse.sections.forEachIndexed { index, section ->
        val sectionKey = sectionKeys[index]
        item(key = "browse_header_$sectionKey") {
            SearchSectionHeader(text = section.title.ifBlank { stringResource(R.string.search_browse_all) })
        }
        if (section.tiles.isNotEmpty()) {
            val rows = section.tiles.chunked(2)
            itemsIndexed(rows, key = { _, row -> browseRowKey(sectionKey, row.first().uri) }) { _, row ->
                BrowseCategoryRow(row.map { browseTileItem(it.title, it.imageUrl, it.color, it.uri) }) { tile ->
                    row.firstOrNull { it.uri == tile.uri }?.let { onTile(it.uri, it.title, it.color) }
                }
            }
        }
        if (section.items.isNotEmpty()) {
            item(key = "browse_items_$sectionKey") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
                    horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
                ) {
                    itemsIndexed(section.items, key = { _, item -> item.uri }) { _, item -> card(item) }
                }
            }
        }
    }
}

private fun browseRowKey(sectionKey: String, tileUri: String): String = "browse_row_${sectionKey}_$tileUri"

/** "All": the Top result, the rest of Spotify's top hits, Featuring, then a taste of every category. */
private fun LazyListScope.allResults(
    results: SearchResults,
    onOpen: (SearchItem) -> Unit,
    onPlay: (SearchItem) -> Unit,
    onSeeAll: (SearchFilter) -> Unit,
    resultRow: @Composable (SearchItem) -> Unit,
    card: @Composable (SearchItem) -> Unit,
    onGenre: (SearchItem) -> Unit,
) {
    val top = results.top.firstOrNull() ?: results.artists.items.firstOrNull() ?: results.tracks.items.firstOrNull()
    val shown = mutableSetOf<String>()
    if (top != null) {
        shown += top.uri
        item(key = "top_header") { SearchSectionHeader(text = stringResource(R.string.search_top_result)) }
        item(key = "top_${top.uri}") {
            SearchTopResultCard(
                title = top.title,
                typeLabel = searchKindLabel(top),
                detail = searchSubtitle(top, withKind = false).takeIf { top.kind !in setOf("artist", "user", "genre") },
                artworkUrl = top.imageUrl,
                isArtist = top.kind == "artist" || top.kind == "user",
                onOpen = { onOpen(top) },
                onPlay = if (top.kind in setOf("track", "album", "playlist", "episode")) ({ onPlay(top) }) else null,
            )
        }
        val more = results.top.drop(1).filter { shown.add(it.uri) }
        if (more.isNotEmpty()) {
            item(key = "top_more_spacer") { Spacer(Modifier.height(8.dp)) }
            itemsIndexed(more, key = { _, item -> "top_more_${item.uri}" }) { _, item -> resultRow(item) }
        }
    }

    if (results.featuring.isNotEmpty()) {
        item(key = "featuring_header") {
            SearchSectionHeader(
                text = if (results.featuringArtist.isNotBlank()) stringResource(R.string.search_featuring, results.featuringArtist)
                else stringResource(R.string.search_section_playlists),
            )
        }
        item(key = "featuring_row") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
                horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
            ) {
                itemsIndexed(results.featuring, key = { i, item -> "${i}_${item.uri}" }) { _, item -> card(item) }
            }
        }
    }

    val order = results.chips.mapNotNull { if (it == "EPISODES") SearchFilter.PODCASTS else SearchFilter.fromChip(it) }
        .distinct()
        .ifEmpty { SearchFilter.entries }
    order.forEach { filter ->
        val items = results.section(filter).items.filter { it.uri !in shown }
        if (items.isNotEmpty()) {
            item(key = "all_header_${filter.name}") {
                SearchSectionHeader(
                    text = if (filter == SearchFilter.PODCASTS) stringResource(R.string.search_section_podcasts) else filterLabel(filter),
                    trailing = { SearchHeaderAction(text = stringResource(R.string.search_see_all), onClick = { onSeeAll(filter) }) },
                )
            }
            when (filter) {
                SearchFilter.SONGS -> itemsIndexed(items.take(ALL_ROWS), key = { _, item -> "all_song_${item.uri}" }) { _, item -> resultRow(item) }
                SearchFilter.GENRES -> browseCategoryGrid(
                    tiles = items.take(ALL_ROWS).map { browseTileItem(it.title, it.imageUrl, it.color, it.uri) },
                    keyPrefix = "all_genres",
                ) { tile -> items.firstOrNull { it.uri == tile.uri }?.let(onGenre) }
                else -> item(key = "all_row_${filter.name}") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
                        horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
                    ) {
                        itemsIndexed(items, key = { i, item -> "${i}_${item.uri}" }) { _, item -> card(item) }
                    }
                }
            }
        }
        // Spotify keeps episodes with podcasts: a few rows under the shows.
        if (filter == SearchFilter.PODCASTS) {
            val episodes = results.episodes.items.filter { it.uri !in shown }.take(ALL_ROWS - 1)
            if (episodes.isNotEmpty()) {
                item(key = "all_episodes_header") {
                    SearchSectionHeader(
                        text = stringResource(R.string.search_section_episodes),
                        trailing = { SearchHeaderAction(text = stringResource(R.string.search_see_all), onClick = { onSeeAll(filter) }) },
                    )
                }
                itemsIndexed(episodes, key = { _, item -> "all_episode_${item.uri}" }) { _, item -> resultRow(item) }
            }
        }
    }
}

/** One filter chip: its own list, paged as you scroll. */
private fun LazyListScope.filterResults(
    filter: SearchFilter,
    results: SearchResults,
    pages: Map<String, FilterPage>,
    resultRow: @Composable (SearchItem) -> Unit,
    card: @Composable (SearchItem) -> Unit,
    onGenre: (SearchItem) -> Unit,
    onRetry: (String) -> Unit,
) {
    fun pagedItems(category: String, seed: List<SearchItem>): Pair<List<SearchItem>, FilterPage?> {
        val page = pages[category]
        return (page?.items?.ifEmpty { seed } ?: seed) to page
    }

    fun footer(category: String, page: FilterPage?) {
        when {
            page?.error == true -> item(key = "error_$category") {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    TextButton(onClick = { onRetry(category) }) {
                        Text(stringResource(R.string.common_retry), color = MusiqueColors.textPrimary)
                    }
                }
            }
            page == null || page.loading -> item(key = "loading_$category") { SearchLoadingRow() }
        }
    }

    when (filter) {
        SearchFilter.PODCASTS -> {
            val (shows, showPage) = pagedItems("podcasts", results.podcasts.items)
            if (shows.isNotEmpty()) {
                item(key = "podcasts_header") { SearchSectionHeader(text = stringResource(R.string.search_section_podcasts)) }
                item(key = "podcasts_row") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
                        horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
                    ) {
                        itemsIndexed(shows, key = { i, item -> "${i}_${item.uri}" }) { _, item -> card(item) }
                    }
                }
            } else if (showPage?.loading == true) {
                item(key = "podcasts_loading") { SearchLoadingRow() }
            }
            val (episodes, episodePage) = pagedItems("episodes", results.episodes.items)
            if (episodes.isNotEmpty()) {
                item(key = "episodes_header") { SearchSectionHeader(text = stringResource(R.string.search_section_episodes)) }
                itemsIndexed(episodes, key = { _, item -> "episode_${item.uri}" }) { _, item -> resultRow(item) }
            }
            footer("episodes", episodePage)
        }

        SearchFilter.GENRES -> {
            val (genres, page) = pagedItems("genres", results.genres.items)
            item(key = "genres_spacer") { Spacer(Modifier.height(8.dp)) }
            browseCategoryGrid(
                tiles = genres.map { browseTileItem(it.title, it.imageUrl, it.color, it.uri) },
                keyPrefix = "genres",
            ) { tile -> genres.firstOrNull { it.uri == tile.uri }?.let(onGenre) }
            footer("genres", page)
        }

        else -> {
            val (items, page) = pagedItems(filter.category, results.section(filter).items)
            itemsIndexed(items, key = { _, item -> "${filter.name}_${item.uri}" }) { _, item -> resultRow(item) }
            footer(filter.category, page)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdvancedSearchContent(onSearch: (String) -> Unit) {
    var title by remember { mutableStateOf("") }
    var artist by remember { mutableStateOf("") }
    var album by remember { mutableStateOf("") }
    var year by remember { mutableStateOf("") }
    var genre by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var matchAll by remember { mutableStateOf(true) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp)
    ) {
        Text(
            text = stringResource(R.string.search_advanced),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(16.dp))
        listOf(
            Triple(title, R.string.adv_title) { v: String -> title = v },
            Triple(artist, R.string.common_artist) { v: String -> artist = v },
            Triple(album, R.string.common_album) { v: String -> album = v },
            Triple(year, R.string.adv_year) { v: String -> year = v },
            Triple(genre, R.string.adv_genre) { v: String -> genre = v },
            Triple(label, R.string.adv_label) { v: String -> label = v },
        ).forEach { (value, labelRes, onChange) ->
            OutlinedTextField(
                value = value,
                onValueChange = onChange,
                label = { Text(stringResource(labelRes)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.adv_match), style = MusiqueType.body, color = MusiqueColors.textPrimary)
            Spacer(Modifier.width(12.dp))
            SearchPill(text = stringResource(R.string.adv_all_and), selected = matchAll, onClick = { matchAll = true })
            Spacer(Modifier.width(8.dp))
            SearchPill(text = stringResource(R.string.adv_any_or), selected = !matchAll, onClick = { matchAll = false })
        }
        Spacer(Modifier.height(24.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = {
                title = ""; artist = ""; album = ""; year = ""; genre = ""; label = ""; matchAll = true
            }) { Text(stringResource(R.string.common_clear)) }
            Spacer(Modifier.width(12.dp))
            Button(onClick = { onSearch(buildAdvancedQuery(title, artist, album, year, genre, label, matchAll)) }) {
                Text(stringResource(R.string.search))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** Spotify's field filters (artist:, album:, year:, genre:, label:). */
private fun buildAdvancedQuery(
    title: String,
    artist: String,
    album: String,
    year: String,
    genre: String,
    label: String,
    matchAll: Boolean,
): String {
    val parts = mutableListOf<String>()
    fun add(field: String, value: String) {
        if (value.isNotBlank()) {
            val quoted = if (value.contains(" ") && field != "year") "\"$value\"" else value
            parts.add("$field:$quoted")
        }
    }
    add("title", title)
    add("artist", artist)
    add("album", album)
    add("year", year)
    add("genre", genre)
    add("label", label)
    return when {
        parts.isEmpty() -> ""
        parts.size == 1 || matchAll -> parts.joinToString(" ")
        else -> parts.joinToString(" OR ")
    }
}
