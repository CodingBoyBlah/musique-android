package app.musique.ui.screens.library

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.ProfileCard
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.GroupedTrackItemContainer
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.library.FollowsUiState
import app.musique.ui.viewmodel.library.ProfileFollowsViewModel

private enum class FollowFilter { All, Artists, Profiles }

/** Followers / Following of a profile, like Spotify; "Following" filters artists and profiles. */
@Composable
fun ProfileFollowsScreen(
    viewModel: ProfileFollowsViewModel,
    following: Boolean,
    onBack: () -> Unit,
    onOpen: (ProfileCard) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val lazyList = rememberLazyListState()
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 40.dp)
    var filter by rememberSaveable { mutableStateOf(FollowFilter.All) }
    val title = stringResource(if (following) R.string.profile_following_title else R.string.profile_followers_title)

    Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        when (val s = state) {
            FollowsUiState.Loading -> CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center),
            )
            is FollowsUiState.Error -> ErrorScreen(message = s.message, onRetry = { viewModel.retry() })
            is FollowsUiState.Success -> {
                val hasArtists = following && s.profiles.any { it.isArtist }
                val rows = when (filter) {
                    FollowFilter.All -> s.profiles
                    FollowFilter.Artists -> s.profiles.filter { it.isArtist }
                    FollowFilter.Profiles -> s.profiles.filterNot { it.isArtist }
                }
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
                    if (hasArtists) {
                        item(key = "filters") {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
                            ) {
                                FollowFilter.entries.forEach { option ->
                                    val selected = filter == option
                                    Text(
                                        text = stringResource(
                                            when (option) {
                                                FollowFilter.All -> R.string.profile_filter_all
                                                FollowFilter.Artists -> R.string.profile_filter_artists
                                                FollowFilter.Profiles -> R.string.profile_filter_profiles
                                            }
                                        ),
                                        style = MusiqueType.navLabel,
                                        color = if (selected) MusiqueColors.onDarkPlay else MusiqueColors.textPrimary,
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(if (selected) Color.White else Color.White.copy(alpha = 0.12f))
                                            .clickable { filter = option }
                                            .padding(horizontal = 14.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (rows.isEmpty()) {
                        item(key = "empty") {
                            Text(
                                text = stringResource(if (following) R.string.profile_not_following else R.string.profile_no_followers),
                                style = MusiqueType.cardSubtitle,
                                color = MusiqueColors.textSecondary,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(32.dp),
                            )
                        }
                    }
                    itemsIndexed(rows, key = { _, card -> card.uri }) { index, card ->
                        GroupedTrackItemContainer(
                            index = index,
                            count = rows.size,
                            containerColor = Color.White.copy(alpha = 0.07f),
                            dividerStartInset = 76.dp,
                        ) {
                            ProfileCardRow(card = card, onClick = { onOpen(card) })
                        }
                    }
                }
            }
        }
        DetailFloatingTopBar(title = title, collapseFraction = collapseFraction, onBack = onBack)
    }
}
