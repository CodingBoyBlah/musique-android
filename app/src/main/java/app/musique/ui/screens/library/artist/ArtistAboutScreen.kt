package app.musique.ui.screens.library.artist

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.catalog.ArtistOverview
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.SmartImage
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.library.ArtistPageState
import app.musique.ui.viewmodel.library.ArtistViewModel
import java.util.Locale

/** Spotify's artist About page: gallery, stats, biography, where people listen and links. */
@Composable
fun ArtistAboutScreen(
    viewModel: ArtistViewModel,
    artistUri: String,
    onBack: () -> Unit,
) {
    val state by viewModel.overview.collectAsState()
    val lazyList = rememberLazyListState()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 280.dp)
    val name = (state as? ArtistPageState.Ready)?.value?.name.orEmpty()

    Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        when (val s = state) {
            ArtistPageState.Loading -> CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center),
            )
            is ArtistPageState.Error -> ErrorScreen(
                message = stringResource(R.string.catalog_load_failed),
                onRetry = { viewModel.loadOverview(artistUri) },
            )
            is ArtistPageState.Ready -> AboutContent(s.value, lazyList)
        }
        DetailFloatingTopBar(title = name, collapseFraction = collapseFraction, onBack = onBack)
    }
}

@Composable
private fun AboutContent(overview: ArtistOverview, lazyList: androidx.compose.foundation.lazy.LazyListState) {
    val context = LocalContext.current
    val images = overview.gallery.ifEmpty { listOfNotNull(overview.headerImageUrl ?: overview.avatarUrl) }
    LazyColumn(
        state = lazyList,
        contentPadding = PaddingValues(bottom = ScreenBottomPadding + 24.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "hero") {
            Box(Modifier.fillMaxWidth().aspectRatio(0.9f)) {
                SmartImage(
                    url = images.firstOrNull(),
                    shape = RectangleShape,
                    alignment = Alignment.TopCenter,
                    monochrome = LocalUiSettings.current.monochromeArtists,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Brush.verticalGradient(0.5f to Color.Transparent, 1f to MusiqueColors.canvas))
                )
                Column(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(horizontal = MusiqueDimens.screenPadding, vertical = 12.dp)
                ) {
                    if (overview.verified) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            VerifiedBadge()
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.artist_verified),
                                style = MusiqueType.eyebrow,
                                color = MusiqueColors.textSecondary,
                            )
                        }
                    }
                    Text(
                        text = overview.name,
                        style = MusiqueType.artistName,
                        color = MusiqueColors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        item(key = "stats") {
            Column(
                Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                overview.worldRank?.let {
                    Text(
                        text = stringResource(R.string.artist_world_rank, formatCount(it)),
                        style = MusiqueType.button,
                        color = Color.White,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xFF4CB3FF))
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                    overview.monthlyListeners?.let { Stat(formatCount(it), stringResource(R.string.artist_monthly_listeners, "").trim()) }
                    overview.followers?.let { Stat(formatCount(it), stringResource(R.string.artist_followers, "").trim()) }
                }
            }
        }

        overview.biography?.let { bio ->
            item(key = "bio") {
                Text(
                    text = bio,
                    style = MusiqueType.body,
                    color = MusiqueColors.textSecondary,
                    modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 12.dp),
                )
            }
        }

        if (images.size > 1) {
            item(key = "gallery_header") {
                SectionHeader(title = stringResource(R.string.artist_gallery), modifier = Modifier.padding(top = 20.dp, bottom = 12.dp))
            }
            item(key = "gallery") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = MusiqueDimens.screenPadding),
                    horizontalArrangement = Arrangement.spacedBy(MusiqueDimens.cardSpacing),
                ) {
                    items(images, key = { it }) { url ->
                        SmartImage(
                            url = url,
                            imageSize = 220.dp,
                            shape = MusiqueShapes.card,
                            monochrome = LocalUiSettings.current.monochromeArtists,
                        )
                    }
                }
            }
        }

        if (overview.topCities.isNotEmpty()) {
            item(key = "cities_header") {
                SectionHeader(title = stringResource(R.string.artist_top_cities), modifier = Modifier.padding(top = 24.dp, bottom = 8.dp))
            }
            items(overview.topCities, key = { "city_${it.city}_${it.country}" }) { city ->
                Column(Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 6.dp)) {
                    Text(
                        text = listOfNotNull(city.city, city.country?.let(::countryName)).joinToString(", "),
                        style = MusiqueType.rowTitle,
                        color = MusiqueColors.textPrimary,
                    )
                    city.listeners?.let {
                        Text(
                            text = stringResource(R.string.artist_city_listeners, formatCount(it)),
                            style = MusiqueType.rowSubtitle,
                            color = MusiqueColors.textSecondary,
                        )
                    }
                }
            }
        }

        if (overview.externalLinks.isNotEmpty()) {
            item(key = "links_header") {
                SectionHeader(title = stringResource(R.string.artist_links), modifier = Modifier.padding(top = 24.dp, bottom = 8.dp))
            }
            items(overview.externalLinks, key = { it.url }) { link ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.url))) }
                        .padding(horizontal = MusiqueDimens.screenPadding, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = link.name.lowercase().replaceFirstChar { it.titlecase() },
                        style = MusiqueType.rowTitle,
                        color = MusiqueColors.textPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        tint = MusiqueColors.textTertiary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        item(key = "end") { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun Stat(value: String, label: String) {
    Column {
        Text(
            text = value,
            style = MusiqueType.sectionTitle.copy(fontWeight = FontWeight.Bold),
            color = MusiqueColors.textPrimary,
        )
        Text(text = label, style = MusiqueType.rowSubtitle, color = MusiqueColors.textSecondary)
    }
}

private fun countryName(code: String): String =
    if (code.length == 2) Locale("", code).displayCountry.ifBlank { code } else code
