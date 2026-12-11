package app.musique.ui.screens.library

import app.musique.core.downloads.DownloadCollection
import app.musique.core.downloads.DownloadKind
import app.musique.core.downloads.DownloadedLibraryFilter
import app.musique.ui.components.musique.DownloadButton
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
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.ui.components.musique.CapsuleSearchField
import app.musique.ui.components.musique.LargeTitleTopBar
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.components.navigation.Route
import app.musique.ui.components.rows.SwipeableEpisodeRowConfigured
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.viewmodel.library.LibraryViewModel
import kotlinx.coroutines.launch

/** Your Episodes: every saved podcast episode, newest saves first, with progress. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun androidx.compose.animation.SharedTransitionScope.YourEpisodesScreen(viewModel: LibraryViewModel, backStack: NavBackStack<NavKey>) {
    val episodes by viewModel.episodes.collectAsState()
    val loading by viewModel.isLoadingEpisodes.collectAsState()
    val showUris by viewModel.episodeShowUris.collectAsState()
    val currentAudio by viewModel.currentAudio.collectAsState()
    val isPlaying by viewModel.isPlaying.collectAsState()
    val isRefreshing by viewModel.isRefreshing.collectAsState()
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) { viewModel.loadEpisodeUris() }

    val listState = rememberLazyListState()
    val collapseFraction = rememberCollapseFraction(listState)
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val filtered = episodes.filter {
        query.isBlank() || it.name.contains(query, ignoreCase = true) || it.showName.contains(query, ignoreCase = true)
    }

    Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = { viewModel.refreshEpisodes() },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(
                    top = statusBar + MusiqueDimens.topBarHeight + 4.dp,
                    bottom = ScreenBottomPadding + 16.dp,
                ),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "download") {
                    DownloadButton(
                        DownloadCollection(
                            DownloadedLibraryFilter.YOUR_EPISODES, DownloadKind.YOUR_EPISODES,
                            stringResource(R.string.ylib_episodes_title),
                        ),
                        enabled = episodes.isNotEmpty(),
                        modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding),
                    )
                }
                item(key = "search") {
                    CapsuleSearchField(
                        query = query,
                        onQueryChange = { query = it },
                        placeholder = stringResource(R.string.ylib_episodes_search),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MusiqueDimens.screenPadding)
                            .padding(bottom = 12.dp),
                    )
                }
                if (filtered.isEmpty()) {
                    item(key = "status") {
                        if (loading) {
                            Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
                            }
                        } else if (query.isNotBlank()) {
                            LibraryEmptyState(
                                stringResource(R.string.ylib_no_match, query),
                                stringResource(R.string.ylib_no_match_body),
                            )
                        } else {
                            LibraryEmptyState(
                                stringResource(R.string.ylib_episodes_empty),
                                stringResource(R.string.ylib_episodes_empty_body),
                            )
                        }
                    }
                }
                items(filtered, key = { it.uri }, contentType = { "episode" }) { episode ->
                    val openShow: () -> Unit = {
                        val known = episode.showUri.ifBlank { showUris[episode.uri].orEmpty() }
                        if (known.isNotBlank()) {
                            backStack.add(Route.ShowScreen(known))
                        } else {
                            scope.launch {
                                viewModel.resolveEpisodeDetails(episode.id)?.showUri
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { backStack.add(Route.ShowScreen(it)) }
                            }
                        }
                    }
                    SwipeableEpisodeRowConfigured(
                        episode = episode,
                        isLoaded = currentAudio?.uri == episode.uri,
                        isPlaybackPlaying = isPlaying,
                        onRowClick = { backStack.add(Route.EpisodeScreen(episode.uri)) },
                        onArtworkClick = { backStack.add(Route.EpisodeScreen(episode.uri)) },
                        onShowNameClick = openShow,
                        isLiked = true,
                        trailingContent = {
                            val playingThis = currentAudio?.uri == episode.uri && isPlaying
                            IconButton(onClick = { viewModel.playOrPauseEpisode(episode) }) {
                                Icon(
                                    if (playingThis) Icons.Rounded.PauseCircle else Icons.Rounded.PlayCircle,
                                    contentDescription = stringResource(if (playingThis) R.string.episode_pause else R.string.detail_play),
                                    tint = MusiqueColors.textPrimary,
                                    modifier = Modifier.size(32.dp),
                                )
                            }
                        },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }

        LargeTitleTopBar(
            title = stringResource(R.string.ylib_episodes_title),
            collapseFraction = collapseFraction,
            onBack = { backStack.removeLastOrNull() },
        )
    }
}
