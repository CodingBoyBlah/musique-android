package app.musique.ui.screens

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.home.HomeItem
import app.musique.ui.components.musique.LargeTitleTopBar
import app.musique.ui.components.musique.SquareCard
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.navigation.popKeepingRoot
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.HomeSectionViewModel

/** A home shelf's "Show all" page: every item Spotify has for it, two per row. */
@Composable
fun HomeSectionScreen(
    sectionUri: String,
    title: String,
    backStack: NavBackStack<NavKey>,
    viewModel: HomeSectionViewModel,
) {
    LaunchedEffect(sectionUri) { viewModel.load(sectionUri, title) }
    val state by viewModel.state.collectAsState()
    val listState = rememberLazyListState()
    val collapseFraction = rememberCollapseFraction(listState)
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val rows = remember(state.items) { state.items.chunked(2) }
    val nearEnd by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - 3
        }
    }
    LaunchedEffect(nearEnd, state.items.size, state.nextOffset) {
        if (nearEnd && state.nextOffset != null && state.items.isNotEmpty()) viewModel.loadMore()
    }

    val tap: (HomeItem) -> Unit = { item ->
        if (item.playsOnTap()) viewModel.play(item) else homeItemRoute(item)?.let { backStack.add(it) }
    }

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
            verticalArrangement = Arrangement.spacedBy(20.dp),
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
            itemsIndexed(rows, key = { index, _ -> "row_$index" }) { _, row ->
                Row(
                    modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding),
                    horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
                ) {
                    row.forEach { item ->
                        SquareCard(
                            title = item.title,
                            subtitle = item.subtitle.ifBlank { homeKind(item.kind) },
                            imageUrl = item.imageUrl,
                            isCircular = item.kind == "artist",
                            size = null,
                            onClick = { tap(item) },
                            onPlayClick = if (item.kind == "collection" || item.kind == "your-episodes") null
                            else ({ viewModel.play(item) }),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            if (state.loading) {
                item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = MusiqueColors.textSecondary)
                    }
                }
            }
            if (state.error) {
                item(key = "error") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = MusiqueDimens.screenPadding),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.home_feed_error),
                            style = MusiqueType.rowSubtitle,
                            color = MusiqueColors.textSecondary,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = viewModel::retry) {
                            Text(stringResource(R.string.common_retry), color = MusiqueColors.textPrimary)
                        }
                    }
                }
            }
        }

        LargeTitleTopBar(
            title = state.title,
            collapseFraction = collapseFraction,
            onBack = { backStack.popKeepingRoot() },
        )
    }
}
