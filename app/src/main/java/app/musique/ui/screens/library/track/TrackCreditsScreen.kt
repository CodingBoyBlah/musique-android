package app.musique.ui.screens.library.track

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.catalog.CreditPerson
import app.musique.core.catalog.TrackCredits
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.SmartImage
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.GroupedTrackItemContainer
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.detail.CreditsUiState
import app.musique.ui.viewmodel.detail.TrackCreditsViewModel

/** Spotify's "View credits": performers, writers, producers and the sources that supplied them. */
@Composable
fun TrackCreditsScreen(
    viewModel: TrackCreditsViewModel,
    onBack: () -> Unit,
    onArtistClick: (String) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val lazyList = rememberLazyListState()
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 40.dp)
    val title = stringResource(R.string.credits_title)

    Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        when (val s = state) {
            CreditsUiState.Loading -> CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center),
            )
            is CreditsUiState.Error -> ErrorScreen(
                message = stringResource(R.string.catalog_load_failed),
                onRetry = viewModel::retry,
            )
            is CreditsUiState.Ready -> LazyColumn(
                state = lazyList,
                contentPadding = PaddingValues(
                    top = statusBarTop + MusiqueDimens.collapsedBarHeight + 8.dp,
                    bottom = ScreenBottomPadding + 24.dp,
                ),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "title") {
                    Column(Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp)) {
                        Text(text = title, style = MusiqueType.largeTitle, color = MusiqueColors.textPrimary)
                        s.credits.trackName?.let {
                            Text(
                                text = it,
                                style = MusiqueType.rowSubtitle,
                                color = MusiqueColors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                creditSections(s.credits, onArtistClick)
            }
        }
        DetailFloatingTopBar(title = title, collapseFraction = collapseFraction, onBack = onBack)
    }
}

/** Every credit section with its people, then the "Source:" lines; shared with the song page. */
fun LazyListScope.creditSections(credits: TrackCredits, onArtistClick: (String) -> Unit, limit: Int? = null) {
    if (credits.sections.isEmpty()) {
        item(key = "credits_empty") {
            Text(
                text = stringResource(R.string.credits_empty),
                style = MusiqueType.cardSubtitle,
                color = MusiqueColors.textSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(32.dp),
            )
        }
        return
    }
    credits.sections.forEach { section ->
        val people = limit?.let { section.people.take(it) } ?: section.people
        item(key = "credits_${section.title}_header") {
            SectionHeader(title = section.title, modifier = Modifier.padding(top = 20.dp, bottom = 10.dp))
        }
        itemsIndexed(people, key = { index, person -> "credits_${section.title}_${person.name}_$index" }) { index, person ->
            GroupedTrackItemContainer(
                index = index,
                count = people.size,
                containerColor = Color.White.copy(alpha = 0.07f),
                dividerStartInset = 72.dp,
            ) {
                CreditRow(person = person, onClick = person.artistUri?.let { uri -> { onArtistClick(uri) } })
            }
        }
    }
    if (limit == null && credits.sources.isNotEmpty()) {
        item(key = "credits_sources") {
            Column(Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 20.dp)) {
                credits.sources.forEach {
                    Text(
                        text = stringResource(R.string.credits_source, it),
                        style = MusiqueType.caption,
                        color = MusiqueColors.textTertiary,
                    )
                }
            }
        }
    }
}

@Composable
private fun CreditRow(person: CreditPerson, onClick: (() -> Unit)?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (person.imageUrl != null) {
            SmartImage(
                url = person.imageUrl,
                imageSize = 44.dp,
                shape = CircleShape,
                monochrome = LocalUiSettings.current.monochromeArtists,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MusiqueColors.avatarPlaceholder),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = person.name.take(1).uppercase(),
                    style = MusiqueType.rowTitle,
                    color = MusiqueColors.textPrimary,
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = person.name,
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (person.roles.isNotEmpty()) {
                Text(
                    text = person.roles.joinToString(", "),
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
