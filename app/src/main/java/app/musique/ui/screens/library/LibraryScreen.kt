package app.musique.ui.screens.library

import app.musique.core.downloads.DownloadedLibraryFilter
import app.musique.ui.components.musique.rememberDownloadManager
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.library.LibraryEntry
import app.musique.core.library.LibraryKind
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.musique.CapsuleSearchField
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.musique.LargeTitleTopBar
import app.musique.ui.components.musique.TopBarIconButton
import app.musique.ui.components.navigation.Route
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.library.LibraryViewModel

/**
 * Your Library as in Spotify mobile: one list filtered by chips (Playlists, Albums, Artists,
 * Podcasts & Shows and their sub-filters), sorted (Recents, Recently added, Alphabetical, Creator,
 * Custom order), shown as a list or grid, with pins, folders and Liked Songs / Your Episodes on top.
 * With [folderUri] it shows one folder's contents instead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedTransitionScope.LibraryScreen(
    viewModel: LibraryViewModel,
    backStack: NavBackStack<NavKey>,
    modifier: Modifier = Modifier,
    folderUri: String? = null,
    folderName: String? = null,
) {
    val state by viewModel.state.collectAsState()
    val isRefreshing by viewModel.isRefreshing.collectAsState()
    val username by viewModel.username.collectAsState()
    val folders by viewModel.folders.collectAsState()
    val context = LocalContext.current
    val downloads = rememberDownloadManager()
    val online by downloads.isOnline.collectAsState(initial = true)

    LaunchedEffect(folderUri) { viewModel.start(folderUri) }
    LaunchedEffect(Unit) {
        viewModel.messages.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    if (folderUri == null && (state.selectedLocalFilter == DownloadedLibraryFilter.ID ||
            (state.offline && state.items.isEmpty() && state.query.isEmpty()))) {
        DownloadedLibrary(
            online = online && !state.offline,
            onClearFilter = {
                if (state.selectedLocalFilter == DownloadedLibraryFilter.ID) {
                    viewModel.toggleFilter(DownloadedLibraryFilter.ID)
                }
            },
            modifier = modifier,
        )
        return
    }

    var showSearch by rememberSaveable { mutableStateOf(false) }
    var showCreate by remember { mutableStateOf(false) }
    var showSort by remember { mutableStateOf(false) }
    var menuEntry by remember { mutableStateOf<LibraryEntry?>(null) }
    var moveEntry by remember { mutableStateOf<LibraryEntry?>(null) }
    var newFolderFor by remember { mutableStateOf<LibraryEntry?>(null) }
    var creatingFolder by remember { mutableStateOf(false) }
    var renameEntry by remember { mutableStateOf<LibraryEntry?>(null) }
    var deleteFolderEntry by remember { mutableStateOf<LibraryEntry?>(null) }
    var deletePlaylistEntry by remember { mutableStateOf<LibraryEntry?>(null) }

    val goBack: () -> Unit = { backStack.removeLastOrNull() }
    val pinLimit: (Int) -> String = { context.getString(R.string.ylib_pin_limit, it) }

    val open: (LibraryEntry) -> Unit = { entry ->
        when (entry.kind) {
            LibraryKind.Playlist -> backStack.add(Route.PlaylistScreen(entry.uri))
            LibraryKind.Album, LibraryKind.PreRelease -> backStack.add(Route.AlbumScreen(entry.uri))
            LibraryKind.Artist -> backStack.add(Route.ArtistScreen(entry.uri))
            LibraryKind.Show, LibraryKind.Audiobook -> backStack.add(Route.ShowScreen(entry.uri))
            LibraryKind.Folder -> backStack.add(Route.LibraryFolderScreen(entry.uri, entry.name))
            LibraryKind.LikedSongs -> backStack.add(Route.LikedScreen())
            LibraryKind.YourEpisodes -> backStack.add(Route.YourEpisodesScreen)
            LibraryKind.Event -> spotifyWebLink(entry.uri)?.let {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
            }
        }
    }

    val visibleItems = state.visibleItems
    if (state.error != null && visibleItems.isEmpty() && !state.isLoading) {
        Box(modifier.fillMaxSize().background(MusiqueColors.canvas)) {
            ErrorScreen(message = state.error!!, onRetry = { viewModel.retry() })
        }
        return
    }

    val gridState = rememberLazyGridState()
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(gridState)
    val nearEnd by remember {
        derivedStateOf {
            val last = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= gridState.layoutInfo.totalItemsCount - 12
        }
    }
    LaunchedEffect(nearEnd, state.items.size, state.hasMore) {
        if (nearEnd && state.hasMore) viewModel.loadMore()
    }

    val columns = if (state.grid) GridCells.Adaptive(140.dp) else GridCells.Fixed(1)
    val full: (androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> GridItemSpan) = { GridItemSpan(maxLineSpan) }

    Box(modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = { viewModel.refresh() },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyVerticalGrid(
                columns = columns,
                state = gridState,
                horizontalArrangement = Arrangement.spacedBy(if (state.grid) 12.dp else 0.dp),
                contentPadding = PaddingValues(
                    top = topPadding(statusBar),
                    bottom = ScreenBottomPadding + 16.dp,
                    start = if (state.grid) MusiqueDimens.screenPadding else 0.dp,
                    end = if (state.grid) MusiqueDimens.screenPadding else 0.dp,
                ),
                modifier = Modifier.fillMaxSize(),
            ) {
                if (state.offline) {
                    item(key = "offline", span = full) {
                        Text(
                            stringResource(R.string.downloads_offline_title),
                            color = MusiqueColors.textSecondary,
                            style = MusiqueType.rowSubtitle,
                            modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
                        )
                    }
                }
                if (showSearch || state.query.isNotEmpty()) {
                    item(key = "search", span = full) {
                        CapsuleSearchField(
                            query = state.query,
                            onQueryChange = viewModel::setQuery,
                            placeholder = stringResource(R.string.ylib_search_placeholder),
                            autoFocus = state.query.isEmpty(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = if (state.grid) 0.dp else MusiqueDimens.screenPadding)
                                .padding(bottom = 10.dp),
                        )
                    }
                }

                if (folderUri == null && (state.availableFilters.isNotEmpty() ||
                        state.selectedFilters.isNotEmpty() || state.localFilters.isNotEmpty())) {
                    item(key = "chips", span = full) {
                        val context = LocalContext.current
                        FilterChips(
                            available = state.availableFilters.map { it.id to it.name } +
                                state.localFilters.map { it.id to context.getString(it.label) },
                            selected = state.selectedFilters + listOfNotNull(state.selectedLocalFilter),
                            onToggle = viewModel::toggleFilter,
                            onClear = viewModel::clearFilters,
                            gridMode = state.grid,
                        )
                    }
                }

                item(key = "sort", span = full) {
                    SortRow(
                        label = state.sortName ?: stringResource(R.string.ylib_sort_default),
                        grid = state.grid,
                        onSort = { if (state.availableSorts.isNotEmpty()) showSort = true },
                        onToggleGrid = viewModel::toggleGrid,
                    )
                }

                val visible = visibleItems
                val waitingForLocal = !state.offline && state.localPass != null && visible.isEmpty() && state.hasMore
                if ((state.isLoading && visible.isEmpty()) || waitingForLocal) {
                    item(key = "loading", span = full) {
                        Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
                        }
                    }
                } else if (visible.isEmpty()) {
                    item(key = "empty", span = full) {
                        when {
                            state.query.isNotBlank() -> LibraryEmptyState(
                                stringResource(R.string.ylib_no_match, state.query),
                                stringResource(R.string.ylib_no_match_body),
                            )
                            folderUri != null -> LibraryEmptyState(
                                stringResource(R.string.ylib_empty_folder),
                                stringResource(R.string.ylib_empty_folder_body),
                            )
                            else -> LibraryEmptyState(
                                stringResource(R.string.ylib_empty),
                                stringResource(R.string.ylib_empty_body),
                            )
                        }
                    }
                }

                itemsIndexed(
                    items = visible,
                    key = { _, entry -> entry.uri },
                    contentType = { _, _ -> if (state.grid) "tile" else "row" },
                ) { index, entry ->
                    if (state.grid) {
                        LibraryGridTile(entry, onClick = { open(entry) }, onLongClick = { menuEntry = entry })
                    } else {
                        LibraryListRow(
                            entry,
                            onClick = { open(entry) },
                            onLongClick = { menuEntry = entry },
                            showDivider = index != visible.lastIndex,
                        )
                    }
                }

                if (state.isLoadingMore) {
                    item(key = "more", span = full) {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(22.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }

        LargeTitleTopBar(
            title = folderName ?: state.folderName ?: stringResource(R.string.library_title),
            collapseFraction = collapseFraction,
            onBack = goBack.takeIf { folderUri != null },
            trailingContent = {
                TopBarIconButton(
                    icon = Icons.Rounded.Search,
                    contentDescription = stringResource(R.string.ylib_search),
                    onClick = {
                        if (showSearch && state.query.isNotEmpty()) viewModel.setQuery("")
                        showSearch = !showSearch
                    },
                )
                if (folderUri == null) {
                    TopBarIconButton(
                        icon = Icons.Rounded.Insights,
                        contentDescription = stringResource(R.string.ylib_stats),
                        onClick = { backStack.add(Route.StatsScreen) },
                    )
                    TopBarIconButton(
                        icon = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.ylib_create),
                        onClick = { showCreate = true },
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            },
        )
    }

    if (showCreate) {
        LibraryCreateSheet(
            onPlaylist = { GlobalPopupController.show(PopupSpec.CreatePlaylist()) },
            onCollaborativePlaylist = { GlobalPopupController.show(PopupSpec.CreatePlaylist(collaborative = true)) },
            onBlend = { backStack.add(Route.BlendScreen()) },
            onJam = { GlobalPopupController.show(PopupSpec.Jam()) },
            onFolder = { creatingFolder = true },
            onDismiss = { showCreate = false },
        )
    }

    if (showSort) {
        LibrarySortSheet(
            sorts = state.availableSorts,
            selected = state.sort,
            onSelect = viewModel::setSort,
            onDismiss = { showSort = false },
        )
    }

    menuEntry?.let { entry ->
        val own = entry.kind == LibraryKind.Playlist && username != null && entry.ownerUsername == username
        val inLibraryRoot = entry.kind == LibraryKind.Playlist || entry.kind == LibraryKind.Folder
        val actions = LibraryItemActions(
            onPin = if (entry.canPin && entry.depth == 0) ({ viewModel.setPinned(entry, !entry.pinned, pinLimit) }) else null,
            onAddToFolder = if (inLibraryRoot) ({
                viewModel.loadFolders()
                moveEntry = entry
            }) else null,
            onRemoveFromFolder = if (inLibraryRoot && folderUri != null) ({ viewModel.moveToFolder(entry, null) }) else null,
            onEdit = if (own) ({ viewModel.editPlaylist(entry) }) else null,
            onRename = if (entry.kind == LibraryKind.Folder) ({ renameEntry = entry }) else null,
            onRemove = when (entry.kind) {
                LibraryKind.Playlist -> if (own) ({ deletePlaylistEntry = entry }) else ({ viewModel.removeFromLibrary(entry) })
                LibraryKind.Album, LibraryKind.Artist, LibraryKind.Show, LibraryKind.Audiobook ->
                    ({ viewModel.removeFromLibrary(entry) })
                else -> null
            },
            removeIsDelete = own,
            onDeleteFolder = if (entry.kind == LibraryKind.Folder) ({ deleteFolderEntry = entry }) else null,
            canShare = spotifyWebLink(entry.uri) != null,
        )
        LibraryItemSheet(entry = entry, actions = actions, onDismiss = { menuEntry = null })
    }

    moveEntry?.let { entry ->
        MoveToLibraryFolderSheet(
            folders = folders,
            excludeUri = entry.uri,
            showRoot = folderUri != null,
            onSelect = { target -> viewModel.moveToFolder(entry, target) },
            onNewFolder = { newFolderFor = entry },
            onDismiss = { moveEntry = null },
        )
    }

    if (creatingFolder || newFolderFor != null) {
        FolderNameDialog(
            title = stringResource(R.string.ylib_folder_name_title),
            initial = stringResource(R.string.ylib_folder_default_name),
            confirmLabel = stringResource(R.string.ylib_create),
            onConfirm = { name ->
                viewModel.createFolder(name, newFolderFor)
                creatingFolder = false
                newFolderFor = null
            },
            onDismiss = {
                creatingFolder = false
                newFolderFor = null
            },
        )
    }

    renameEntry?.let { entry ->
        FolderNameDialog(
            title = stringResource(R.string.ylib_folder_rename_title),
            initial = entry.name,
            confirmLabel = stringResource(R.string.common_save),
            onConfirm = { name ->
                viewModel.renameFolder(entry, name)
                renameEntry = null
            },
            onDismiss = { renameEntry = null },
        )
    }

    deleteFolderEntry?.let { entry ->
        LibraryConfirmDialog(
            title = stringResource(R.string.ylib_delete_folder),
            body = stringResource(R.string.ylib_delete_folder_body, entry.name),
            confirm = stringResource(R.string.common_delete),
            onConfirm = {
                viewModel.deleteFolder(entry)
                deleteFolderEntry = null
            },
            onDismiss = { deleteFolderEntry = null },
        )
    }

    deletePlaylistEntry?.let { entry ->
        LibraryConfirmDialog(
            title = stringResource(R.string.ylib_delete_playlist),
            body = stringResource(R.string.ylib_delete_playlist_body, entry.name),
            confirm = stringResource(R.string.common_delete),
            onConfirm = {
                viewModel.removeFromLibrary(entry)
                deletePlaylistEntry = null
            },
            onDismiss = { deletePlaylistEntry = null },
        )
    }
}

private fun topPadding(statusBar: Dp) = statusBar + MusiqueDimens.topBarHeight + 4.dp

@Composable
private fun FilterChips(
    available: List<Pair<String, String>>,
    selected: List<String>,
    onToggle: (String) -> Unit,
    onClear: () -> Unit,
    gridMode: Boolean,
) {
    // Selected chips first (with a clear button), then what Spotify offers next (sub-filters).
    val names = available.toMap()
    val chips = selected.map { it to (names[it] ?: it) } + available.filterNot { it.first in selected }
    // Keyed items keep the row anchored on whichever chip was first when it composed; when the
    // chip set changes (Spotify's list arriving after the cache, a filter toggled) start at the left.
    val rowState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(chips.firstOrNull()?.first, selected.isEmpty()) { rowState.scrollToItem(0) }
    LazyRow(
        state = rowState,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = if (gridMode) 0.dp else MusiqueDimens.screenPadding),
        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
    ) {
        if (selected.isNotEmpty()) {
            item(key = "clear") {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(MusiqueColors.cardRaised)
                        .clickable(onClick = onClear),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.ylib_clear_filters),
                        tint = MusiqueColors.textPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        items(chips, key = { it.first }) { (id, name) ->
            LibraryChipPill(label = name, selected = id in selected, onClick = { onToggle(id) })
        }
    }
}

@Composable
private fun SortRow(
    label: String,
    grid: Boolean,
    onSort: () -> Unit,
    onToggleGrid: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = if (grid) 0.dp else MusiqueDimens.screenPadding)
            .padding(bottom = if (grid) 8.dp else 0.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(onClick = onSort)
                .heightIn(min = MusiqueDimens.minTouchTarget),
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.Sort,
                contentDescription = stringResource(R.string.ylib_sort_title),
                tint = MusiqueColors.textSecondary,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(label, style = MusiqueType.navLabel, color = MusiqueColors.textSecondary)
        }
        Spacer(Modifier.weight(1f))
        Icon(
            imageVector = if (grid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
            contentDescription = stringResource(if (grid) R.string.ylib_view_list else R.string.ylib_view_grid),
            tint = MusiqueColors.textPrimary,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(onClick = onToggleGrid)
                .padding(10.dp)
                .size(22.dp),
        )
    }
}
