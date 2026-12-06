package app.musique.ui.screens.library.artist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.catalog.DiscographyFilter
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.library.ArtistViewModel

/** An artist's whole discography, newest first, filtered like Spotify (All / Albums / Singles and EPs / Compilations). */
@Composable
fun ArtistDiscographyScreen(
    viewModel: ArtistViewModel,
    onBack: () -> Unit,
    onOpenRelease: (String) -> Unit,
) {
    val state by viewModel.discography.collectAsState()
    val lazyList = rememberLazyListState()
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 40.dp)
    val title = stringResource(R.string.artist_discography)

    val nearEnd by remember {
        derivedStateOf {
            val last = lazyList.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= lazyList.layoutInfo.totalItemsCount - 6
        }
    }
    LaunchedEffect(nearEnd, state.releases.size, state.canLoadMore) {
        if (nearEnd && state.canLoadMore) viewModel.loadMore()
    }
    LaunchedEffect(state.filter) { lazyList.scrollToItem(0) }

    val labels = mapOf(
        DiscographyFilter.All to stringResource(R.string.artist_filter_all),
        DiscographyFilter.Albums to stringResource(R.string.artist_filter_albums),
        DiscographyFilter.Singles to stringResource(R.string.artist_filter_singles),
        DiscographyFilter.Compilations to stringResource(R.string.artist_filter_compilations),
    )
    // Only filters with releases, once Spotify has told us the counts.
    val options = DiscographyFilter.entries
        .filter { it == DiscographyFilter.All || it == state.filter || (state.totals[it] ?: 1) > 0 }
        .map { it to labels.getValue(it) }

    Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        LazyColumn(
            state = lazyList,
            contentPadding = PaddingValues(
                top = statusBarTop + MusiqueDimens.collapsedBarHeight + 8.dp,
                bottom = ScreenBottomPadding + 24.dp,
            ),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "title") {
                Text(
                    text = title,
                    style = MusiqueType.largeTitle,
                    color = MusiqueColors.textPrimary,
                    modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
                )
            }
            item(key = "filters") {
                PillFilters(options = options, selected = state.filter, onSelect = viewModel::selectFilter)
            }
            items(state.releases, key = { it.uri }) { release ->
                ReleaseRow(
                    release = release,
                    subtitle = releaseSubtitle(release),
                    onClick = { onOpenRelease(release.uri) },
                )
            }
            when {
                state.error != null && state.releases.isEmpty() -> item(key = "error") {
                    Box(Modifier.fillMaxWidth().padding(top = 48.dp)) {
                        ErrorScreen(message = stringResource(R.string.catalog_load_failed), onRetry = viewModel::retryDiscography)
                    }
                }
                state.loading -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Color.White)
                    }
                }
                state.releases.isEmpty() -> item(key = "empty") {
                    Text(
                        text = stringResource(R.string.artist_no_releases),
                        style = MusiqueType.cardSubtitle,
                        color = MusiqueColors.textSecondary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(32.dp),
                    )
                }
            }
        }
        DetailFloatingTopBar(title = title, collapseFraction = collapseFraction, onBack = onBack)
    }
}
