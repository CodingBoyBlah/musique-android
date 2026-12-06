package app.musique.ui.screens.library.artist

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.musique.R
import app.musique.core.catalog.CatalogRelease
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.components.SmartImage
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.SquareCard
import app.musique.ui.components.navigation.Route
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.pressScale
import java.text.NumberFormat

/** 1234567 -> "1,234,567" in the phone's locale, like Spotify's play and listener counts. */
fun formatCount(count: Long): String = NumberFormat.getIntegerInstance().format(count)

@Composable
fun releaseTypeLabel(type: String?): String = stringResource(
    when (type?.uppercase()) {
        "SINGLE" -> R.string.release_single
        "EP" -> R.string.release_ep
        "COMPILATION" -> R.string.release_compilation
        else -> R.string.release_album
    }
)

/** "2023 • Album", or "Latest release • Single" for the newest release, as Spotify labels them. */
@Composable
fun releaseSubtitle(release: CatalogRelease, latest: Boolean = false): String {
    val first = if (latest) stringResource(R.string.artist_latest_release) else release.date?.year?.toString()
    return listOfNotNull(first, releaseTypeLabel(release.type)).joinToString(" • ")
}

/** Cover, name and "year • type" in a list, like Spotify's popular releases and discography. */
@Composable
fun ReleaseRow(
    release: CatalogRelease,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .pressScale(interaction, pressedScale = 0.98f)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = MusiqueDimens.screenPadding, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmartImage(
            url = release.coverUrl,
            imageSize = 72.dp,
            shape = RoundedCornerShape(6.dp),
            monochrome = LocalUiSettings.current.monochromeAlbums,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = release.name,
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MusiqueType.rowSubtitle,
                color = MusiqueColors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** One card in a horizontal artist-page shelf. */
data class ShelfCard(
    val uri: String,
    val title: String,
    val subtitle: String? = null,
    val imageUrl: String? = null,
    val circular: Boolean = false,
)

/** Header plus horizontal row of cards; hidden when empty. */
fun LazyListScope.cardShelf(
    key: String,
    title: String,
    cards: List<ShelfCard>,
    onClick: (ShelfCard) -> Unit,
    onShowAll: (() -> Unit)? = null,
) {
    if (cards.isEmpty()) return
    item(key = "${key}_header") {
        SectionHeader(
            title = title,
            actionLabel = onShowAll?.let { stringResource(R.string.artist_show_all) },
            onClick = onShowAll,
            modifier = Modifier.padding(top = 28.dp, bottom = 12.dp),
        )
    }
    item(key = "${key}_row") {
        LazyRow(
            contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
            horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
        ) {
            items(cards, key = { "${key}_${it.uri}" }) { card ->
                SquareCard(
                    title = card.title,
                    subtitle = card.subtitle,
                    imageUrl = card.imageUrl,
                    isCircular = card.circular,
                    monochrome = if (card.circular) LocalUiSettings.current.monochromeArtists
                    else LocalUiSettings.current.monochromeAlbums,
                    onClick = { onClick(card) },
                )
            }
        }
    }
}

/** Spotify-style pill filters (All / Albums / Singles and EPs / Compilations). */
@Composable
fun <T> PillFilters(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Text(
                text = label,
                style = MusiqueType.navLabel,
                color = if (isSelected) MusiqueColors.onDarkPlay else MusiqueColors.textPrimary,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (isSelected) Color.White else Color.White.copy(alpha = 0.12f))
                    .clickable(role = Role.Tab) { onSelect(value) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
    }
}

@Composable
fun VerifiedBadge(modifier: Modifier = Modifier) {
    androidx.compose.material3.Icon(
        imageVector = Icons.Rounded.Verified,
        contentDescription = stringResource(R.string.artist_verified),
        tint = Color(0xFF4CB3FF),
        modifier = modifier.size(18.dp),
    )
}

/** Opens any Spotify uri a catalogue page links to on the matching Musique screen. */
fun NavBackStack<NavKey>.openCatalogUri(uri: String) {
    val route: Route = when {
        uri.startsWith("spotify:album:") -> Route.AlbumScreen(uri)
        uri.startsWith("spotify:artist:") -> Route.ArtistScreen(uri)
        uri.startsWith("spotify:track:") -> Route.TrackScreen(uri)
        uri.startsWith("spotify:show:") -> Route.ShowScreen(uri)
        uri.startsWith("spotify:user:") && !uri.contains(":playlist:") -> Route.ProfileScreen(uri)
        uri.contains(":playlist:") -> Route.PlaylistScreen(uri)
        else -> return
    }
    add(route)
}

/** The system share sheet with the open.spotify.com link, as Spotify's Share does. */
fun shareSpotifyLink(context: Context, uri: String) {
    val parts = uri.split(':')
    if (parts.size < 3) return
    val link = "https://open.spotify.com/${parts[parts.size - 2]}/${parts.last()}"
    val intent = Intent(Intent.ACTION_SEND).apply {
        putExtra(Intent.EXTRA_TEXT, link)
        type = "text/plain"
    }
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.common_share)))
}
