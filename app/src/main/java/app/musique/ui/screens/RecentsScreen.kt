package app.musique.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Explicit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.recents.RecentItem
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.SkeletonBox
import app.musique.ui.components.SmartImage
import app.musique.ui.components.musique.GroupedListDivider
import app.musique.ui.components.musique.GroupedTrackItemContainer
import app.musique.ui.components.musique.LargeTitleTopBar
import app.musique.ui.components.musique.RowMoreButton
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.pressScale
import app.musique.ui.viewmodel.RecentsFilter
import app.musique.ui.viewmodel.RecentsUiState
import app.musique.ui.viewmodel.RecentsViewModel
import app.musique.ui.Haptics
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private data class RecentsDateGroup(
    val key: String,
    val label: String,
    val items: List<RecentItem>,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecentsScreen(
    viewModel: RecentsViewModel,
    onBack: () -> Unit,
    onOpenUri: (String) -> Unit,
    onOpenLiked: () -> Unit,
    onOpenYourEpisodes: () -> Unit,
    onOpenEpisode: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsState()
    val isRefreshing by viewModel.isRefreshing.collectAsState()
    val likedIds by viewModel.likedTrackIds.collectAsState()
    val listState = rememberLazyListState()
    val collapseFraction = rememberCollapseFraction(listState)
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val scope = rememberCoroutineScope()
    val expandedGroups = remember { mutableStateMapOf<String, Boolean>() }

    fun openTrackMenu(trackUri: String) {
        scope.launch {
            val track = viewModel.fetchTrackForMenu(trackUri) ?: return@launch
            GlobalPopupController.show(
                PopupSpec.TrackInfo(
                    track = track,
                    isLiked = track.id in likedIds,
                )
            )
        }
    }

    fun activateItem(item: RecentItem) {
        when (item.kind) {
            "collection" -> onOpenLiked()
            "your-episodes" -> onOpenYourEpisodes()
            "episode" -> onOpenEpisode(item.uri)
            "audiobook" -> onOpenUri(item.uri.replace(":audiobook:", ":show:"))
            "track" -> viewModel.playTrack(item)
            else -> onOpenUri(item.uri)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MusiqueColors.canvas)
    ) {
        when (val state = uiState) {
            is RecentsUiState.Loading -> {
                RecentsLoadingList(
                    topInset = statusBarTop + MusiqueDimens.topBarHeight + 8.dp,
                )
            }

            is RecentsUiState.Error -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            tint = MusiqueColors.textTertiary,
                            modifier = Modifier.size(40.dp),
                        )
                        Text(
                            text = state.message,
                            style = MusiqueType.body,
                            color = MusiqueColors.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                        Button(
                            onClick = { viewModel.retry() },
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MusiqueColors.pillSelected,
                                contentColor = MusiqueColors.onPillSelected,
                            ),
                        ) {
                            Text(text = stringResource(R.string.common_retry))
                        }
                    }
                }
            }

            is RecentsUiState.Success -> {
                val contentTypesPresent = remember(state.items) {
                    state.items.mapNotNull { it.contentType }.toSet()
                }
                val visibleItems = remember(state.items, state.filter) {
                    val key = state.filter.contentTypeKey
                    if (key == null) state.items
                    else state.items.filter { it.contentType == key }
                }
                val todayIso = LocalDate.now(ZoneId.systemDefault()).toString()
                val yesterdayIso = LocalDate.now(ZoneId.systemDefault()).minusDays(1).toString()
                val todayLabel = stringResource(R.string.recents_today)
                val yesterdayLabel = stringResource(R.string.recents_yesterday)
                val earlierLabel = stringResource(R.string.recents_earlier)

                val dateGroups = remember(visibleItems, todayIso, yesterdayIso, todayLabel, yesterdayLabel, earlierLabel) {
                    buildDateGroups(visibleItems, todayIso, yesterdayIso, todayLabel, yesterdayLabel, earlierLabel)
                }

                val shouldLoadMore by remember {
                    derivedStateOf {
                        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                        val total = listState.layoutInfo.totalItemsCount
                        total > 0 && lastVisible >= total - 4
                    }
                }
                LaunchedEffect(shouldLoadMore, state.nextOffset, state.loadingMore) {
                    if (shouldLoadMore && state.nextOffset != null && !state.loadingMore) {
                        viewModel.loadMore()
                    }
                }

                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = { viewModel.refresh() },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(
                            top = statusBarTop + MusiqueDimens.topBarHeight + 8.dp,
                            bottom = ScreenBottomPadding + 24.dp,
                        ),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (contentTypesPresent.size > 1) {
                            item(key = "recents_filters") {
                                RecentsFilterRow(
                                    selected = state.filter,
                                    availableContentTypes = contentTypesPresent,
                                    onSelect = { viewModel.selectFilter(it) },
                                )
                            }
                        }

                        if (dateGroups.isEmpty()) {
                            item(key = "recents_empty") {
                                Box(
                                    modifier = Modifier
                                        .fillParentMaxHeight(0.65f)
                                        .fillMaxWidth()
                                        .padding(horizontal = 32.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.History,
                                            contentDescription = null,
                                            tint = MusiqueColors.textTertiary,
                                            modifier = Modifier.size(44.dp),
                                        )
                                        Text(
                                            text = if (state.items.isEmpty()) {
                                                stringResource(R.string.recents_empty_title)
                                            } else {
                                                stringResource(R.string.recents_empty_filtered)
                                            },
                                            style = MusiqueType.sectionTitle,
                                            color = MusiqueColors.textPrimary,
                                            textAlign = TextAlign.Center,
                                        )
                                        if (state.items.isEmpty()) {
                                            Text(
                                                text = stringResource(R.string.recents_empty_body),
                                                style = MusiqueType.body,
                                                color = MusiqueColors.textSecondary,
                                                textAlign = TextAlign.Center,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            dateGroups.forEach { group ->
                                item(key = "header_${group.key}") {
                                    SectionHeader(
                                        title = group.label,
                                        modifier = Modifier.padding(top = 18.dp, bottom = 10.dp),
                                    )
                                }

                                itemsIndexed(
                                    items = group.items,
                                    key = { index, item -> "${group.key}_${item.uri}_$index" },
                                ) { index, item ->
                                    val expandKey = "${group.key}_${item.uri}_$index"
                                    val expanded = expandedGroups[expandKey] == true
                                    GroupedTrackItemContainer(
                                        index = index,
                                        count = group.items.size,
                                        containerColor = MusiqueColors.card,
                                    ) {
                                        Column(modifier = Modifier.animateContentSize()) {
                                            RecentEntityRow(
                                                item = item,
                                                expanded = expanded,
                                                onClick = { activateItem(item) },
                                                onLongClick = if (item.kind == "track") {
                                                    { openTrackMenu(item.uri) }
                                                } else null,
                                                onMoreClick = if (item.kind == "track") {
                                                    { openTrackMenu(item.uri) }
                                                } else null,
                                                onToggleExpand = if (item.children.isNotEmpty()) {
                                                    { expandedGroups[expandKey] = !expanded }
                                                } else null,
                                            )
                                            AnimatedVisibility(visible = expanded && item.children.isNotEmpty()) {
                                                Column(modifier = Modifier.fillMaxWidth()) {
                                                    item.children.forEach { child ->
                                                        GroupedListDivider(startInset = 68.dp)
                                                        RecentChildRow(
                                                            item = child,
                                                            onClick = {
                                                                when (child.kind) {
                                                                    "track" -> viewModel.playTrack(child)
                                                                    "episode" -> viewModel.playEpisode(child)
                                                                    else -> activateItem(child)
                                                                }
                                                            },
                                                            onMoreClick = if (child.kind == "track") {
                                                                { openTrackMenu(child.uri) }
                                                            } else null,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (state.loadingMore) {
                            item(key = "recents_loading_more") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 20.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        color = MusiqueColors.textPrimary,
                                        strokeWidth = 2.5.dp,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        LargeTitleTopBar(
            title = stringResource(R.string.recents_title),
            collapseFraction = collapseFraction,
            onBack = onBack,
        )
    }
}

@Composable
private fun RecentsFilterRow(
    selected: RecentsFilter,
    availableContentTypes: Set<String>,
    onSelect: (RecentsFilter) -> Unit,
) {
    val chips = buildList {
        add(RecentsFilter.All to stringResource(R.string.recents_filter_all))
        if ("music" in availableContentTypes) {
            add(RecentsFilter.Music to stringResource(R.string.recents_filter_music))
        }
        if ("podcasts" in availableContentTypes) {
            add(RecentsFilter.Podcasts to stringResource(R.string.recents_filter_podcasts))
        }
        if ("audiobooks" in availableContentTypes) {
            add(RecentsFilter.Audiobooks to stringResource(R.string.recents_filter_audiobooks))
        }
    }
    LazyRow(
        contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(chips, key = { it.first.name }) { (filter, label) ->
            val isSelected = selected == filter
            val interaction = remember { MutableInteractionSource() }
            Surface(
                shape = RoundedCornerShape(50),
                color = if (isSelected) MusiqueColors.pillSelected else MusiqueColors.cardRaised,
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .pressScale(interaction, pressedScale = 0.94f)
                    .clip(RoundedCornerShape(50))
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        role = Role.Tab,
                        onClick = { onSelect(filter) },
                    ),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = label,
                        style = MusiqueType.cardSubtitle.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = if (isSelected) MusiqueColors.onPillSelected else MusiqueColors.textPrimary,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentEntityRow(
    item: RecentItem,
    expanded: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    onMoreClick: (() -> Unit)?,
    onToggleExpand: (() -> Unit)?,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val kindLabel = kindDisplayLabel(item.kind)
    val childSummary = when (val count = item.children.size) {
        0 -> null
        1 -> stringResource(R.string.recents_child_count_one)
        else -> stringResource(R.string.recents_child_count_many, count)
    }
    val subtitleText = listOfNotNull(
        kindLabel.takeIf { it.isNotBlank() },
        item.subtitle.takeIf { it.isNotBlank() && !it.equals(kindLabel, ignoreCase = true) },
        childSummary,
    ).joinToString(" · ")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 66.dp)
            .combinedClickable(
                onClick = {
                    Haptics.confirm(context, view)
                    onClick()
                },
                onLongClick = onLongClick,
            )
            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RecentArtwork(item = item, size = 50.dp)

        Spacer(modifier = Modifier.width(12.dp))

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 6.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.title,
                    style = MusiqueType.rowTitle,
                    color = MusiqueColors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.explicit) {
                    Spacer(modifier = Modifier.width(5.dp))
                    Icon(
                        imageVector = Icons.Rounded.Explicit,
                        contentDescription = null,
                        tint = MusiqueColors.textTertiary,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            if (subtitleText.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitleText,
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (onToggleExpand != null) {
            IconButton(
                onClick = onToggleExpand,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = stringResource(
                        if (expanded) R.string.recents_collapse_tracks else R.string.recents_expand_tracks
                    ),
                    tint = MusiqueColors.textSecondary,
                    modifier = Modifier.size(22.dp),
                )
            }
        } else if (onMoreClick != null) {
            RowMoreButton(onClick = onMoreClick)
        } else {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MusiqueColors.textTertiary,
                modifier = Modifier
                    .padding(end = 8.dp)
                    .size(20.dp),
            )
        }
    }
}

@Composable
private fun RecentChildRow(
    item: RecentItem,
    onClick: () -> Unit,
    onMoreClick: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(onClick = onClick)
            .padding(start = 24.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RecentArtwork(item = item, size = 36.dp)
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.title,
                    style = MusiqueType.rowTitle.copy(fontSize = 15.sp),
                    color = MusiqueColors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.explicit) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Rounded.Explicit,
                        contentDescription = null,
                        tint = MusiqueColors.textTertiary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            if (item.subtitle.isNotBlank()) {
                Text(
                    text = item.subtitle,
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onMoreClick != null) {
            RowMoreButton(onClick = onMoreClick)
        }
    }
}

@Composable
private fun RecentArtwork(item: RecentItem, size: androidx.compose.ui.unit.Dp) {
    val shape = when (item.kind) {
        "artist" -> CircleShape
        else -> RoundedCornerShape(10.dp)
    }
    if (item.imageUrl != null) {
        SmartImage(
            url = item.imageUrl,
            imageSize = size,
            shape = shape,
            contentDescription = item.title,
        )
    } else if (item.kind == "collection") {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(
                    Brush.linearGradient(
                        listOf(Color(0xFF450AF5), Color(0xFFC4EFD9))
                    )
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Favorite,
                contentDescription = item.title,
                tint = Color.White,
                modifier = Modifier.size(size * 0.45f),
            )
        }
    } else if (item.kind == "your-episodes") {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(Color(0xFF065645)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Bookmark,
                contentDescription = item.title,
                tint = Color(0xFF1ED760),
                modifier = Modifier.size(size * 0.45f),
            )
        }
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(MusiqueColors.cardRaised),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = iconForKind(item.kind),
                contentDescription = null,
                tint = MusiqueColors.textSecondary,
                modifier = Modifier.size(size * 0.45f),
            )
        }
    }
}

@Composable
private fun RecentsLoadingList(topInset: androidx.compose.ui.unit.Dp) {
    LazyColumn(
        contentPadding = PaddingValues(
            top = topInset,
            bottom = ScreenBottomPadding + 24.dp,
            start = MusiqueDimens.screenPadding,
            end = MusiqueDimens.screenPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        userScrollEnabled = false,
        modifier = Modifier.fillMaxSize(),
    ) {
        item {
            SkeletonBox(
                modifier = Modifier
                    .width(96.dp)
                    .height(22.dp)
                    .padding(bottom = 4.dp),
            )
        }
        items(8) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SkeletonBox(
                    modifier = Modifier.size(50.dp),
                    shape = RoundedCornerShape(10.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SkeletonBox(modifier = Modifier.width(190.dp).height(15.dp))
                    SkeletonBox(modifier = Modifier.width(120.dp).height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun kindDisplayLabel(kind: String): String = when (kind) {
    "album" -> stringResource(R.string.recents_kind_album)
    "playlist" -> stringResource(R.string.recents_kind_playlist)
    "artist" -> stringResource(R.string.recents_kind_artist)
    "track" -> stringResource(R.string.recents_kind_track)
    "show" -> stringResource(R.string.recents_kind_show)
    "episode" -> stringResource(R.string.recents_kind_episode)
    "audiobook" -> stringResource(R.string.recents_kind_audiobook)
    "collection", "your-episodes" -> stringResource(R.string.recents_kind_collection)
    else -> ""
}

private fun iconForKind(kind: String): ImageVector = when (kind) {
    "album" -> Icons.Rounded.Album
    "artist" -> Icons.Rounded.Person
    "playlist" -> Icons.Rounded.LibraryMusic
    "show", "episode" -> Icons.Rounded.Podcasts
    "audiobook" -> Icons.Rounded.MenuBook
    else -> Icons.Rounded.MusicNote
}

private fun buildDateGroups(
    items: List<RecentItem>,
    todayIso: String,
    yesterdayIso: String,
    todayLabel: String,
    yesterdayLabel: String,
    earlierLabel: String,
): List<RecentsDateGroup> {
    val grouped = LinkedHashMap<String, MutableList<RecentItem>>()
    for (item in items) {
        val key = item.dateIso?.takeIf { it.isNotBlank() } ?: "earlier"
        grouped.getOrPut(key) { ArrayList() }.add(item)
    }
    val currentYear = runCatching { LocalDate.parse(todayIso).year }.getOrNull()
    val sameYearFormatter = DateTimeFormatter.ofPattern("MMMM d", Locale.getDefault())
    val fullFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    return grouped.entries.map { (key, groupItems) ->
        val label = when (key) {
            todayIso -> todayLabel
            yesterdayIso -> yesterdayLabel
            "earlier" -> earlierLabel
            else -> runCatching {
                val date = LocalDate.parse(key)
                if (currentYear != null && date.year == currentYear) {
                    date.format(sameYearFormatter)
                } else {
                    date.format(fullFormatter)
                }
            }.getOrDefault(key)
        }
        RecentsDateGroup(key = key, label = label, items = groupItems)
    }
}
