package app.musique.ui.screens.library.artist

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.SmartImage
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.pressScale
import app.musique.ui.viewmodel.library.ArtistPageState
import app.musique.ui.viewmodel.library.ArtistViewModel
import app.musique.ui.viewmodel.library.ShelfEntry

@Composable
fun artistShelfTitle(shelf: String, artistName: String?): String = when (shelf) {
    ArtistShelf.RELATED -> stringResource(R.string.artist_fans_also_like)
    ArtistShelf.APPEARS_ON -> stringResource(R.string.artist_appears_on)
    ArtistShelf.FEATURING -> stringResource(R.string.artist_featuring, artistName.orEmpty()).trim()
    ArtistShelf.DISCOVERED_ON -> stringResource(R.string.artist_discovered_on)
    else -> stringResource(R.string.artist_playlists)
}

/** "Show all" of an artist shelf: Fans also like, Appears on, Featuring, Discovered on, playlists. */
@Composable
fun ArtistShelfScreen(
    viewModel: ArtistViewModel,
    artistUri: String,
    shelf: String,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val state by viewModel.shelf.collectAsState()
    val lazyList = rememberLazyListState()
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 40.dp)
    val title = artistShelfTitle(shelf, null)

    Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        when (val s = state) {
            ArtistPageState.Loading -> CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center),
            )
            is ArtistPageState.Error -> ErrorScreen(
                message = stringResource(R.string.catalog_load_failed),
                onRetry = { viewModel.loadShelf(artistUri, shelf, force = true) },
            )
            is ArtistPageState.Ready -> LazyColumn(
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
                if (s.value.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            text = stringResource(R.string.artist_no_releases),
                            style = MusiqueType.cardSubtitle,
                            color = MusiqueColors.textSecondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(32.dp),
                        )
                    }
                }
                items(s.value, key = { it.uri }) { entry ->
                    ShelfEntryRow(entry = entry, onClick = { onOpen(entry.uri) })
                }
            }
        }
        DetailFloatingTopBar(title = title, collapseFraction = collapseFraction, onBack = onBack)
    }
}

@Composable
private fun ShelfEntryRow(entry: ShelfEntry, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pressScale(interaction, pressedScale = 0.98f)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = MusiqueDimens.screenPadding, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmartImage(
            url = entry.imageUrl,
            imageSize = 64.dp,
            shape = if (entry.circular) CircleShape else RoundedCornerShape(6.dp),
            monochrome = if (entry.circular) LocalUiSettings.current.monochromeArtists
            else LocalUiSettings.current.monochromeAlbums,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = entry.title,
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!entry.subtitle.isNullOrBlank()) {
                Text(
                    text = entry.subtitle,
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
