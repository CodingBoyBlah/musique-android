package app.musique.ui.screens.search

import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.musique.R
import app.musique.ui.components.SkeletonBox
import app.musique.ui.components.SmartImage
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.pressScale

/** Subtle 1px outline Cider draws around tiles and cards. */
private val TileOutline = Color.White.copy(alpha = 0.10f)

/** Unselected pill fill (white at 10%). */
private val PillFill = Color.White.copy(alpha = 0.10f)

/** Fallback tile colour when a category has neither artwork nor a colour. */
private val TileFallback = Color(0xFF2C2C2E)

/** Bold section header used across the search page. */
val SearchSectionTitle = MusiqueType.sectionTitle.copy(fontWeight = FontWeight.Bold)

/**
 * One Browse Categories tile. [imageUrl] wins when present, otherwise the tile is a solid [color].
 * [uri] is the Spotify category / page uri once real browse data is wired in.
 */
data class BrowseTileItem(
    val title: String,
    val imageUrl: String?,
    val color: Color?,
    val uri: String? = null,
)

/** Builds a [BrowseTileItem] from raw repository data; [colorHex] is "#RRGGBB" or "RRGGBB". */
fun browseTileItem(title: String, imageUrl: String?, colorHex: String?, uri: String?): BrowseTileItem =
    BrowseTileItem(title = title, imageUrl = imageUrl, color = parseHexColor(colorHex), uri = uri)

fun parseHexColor(hex: String?): Color? {
    val clean = hex?.trim()?.removePrefix("#") ?: return null
    val value = clean.toLongOrNull(16) ?: return null
    return when (clean.length) {
        6 -> Color(0xFF000000 or value)
        8 -> Color(value)
        else -> null
    }
}

/** Apple Music category tile: ~1.6:1, 12dp radius, bold label bottom-left, hairline outline. */
@Composable
fun BrowseCategoryTile(
    title: String,
    imageUrl: String?,
    color: Color?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = MusiqueShapes.tile
    // Apple Music style: the tile takes its colour from its own artwork, held at a lightness where
    // a bold white label stays readable, instead of an arbitrary preset hue.
    val coverPalette = app.musique.ui.theme.rememberArtworkPalette(imageUrl)
    val artColor = remember(coverPalette, imageUrl) {
        if (imageUrl.isNullOrBlank() || coverPalette == app.musique.ui.theme.ArtworkPalette.Default) null
        else coverPalette.mesh.firstOrNull()?.color?.let { c ->
            val hsl = FloatArray(3)
            androidx.core.graphics.ColorUtils.colorToHSL(c.toArgb(), hsl)
            Color(androidx.core.graphics.ColorUtils.HSLToColor(floatArrayOf(hsl[0], maxOf(hsl[1], 0.35f), 0.34f)))
        }
    }
    val tileColor by androidx.compose.animation.animateColorAsState(
        artColor ?: color ?: TileFallback, label = "browseTile",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1.6f)
            .pressScale(interaction, pressedScale = 0.97f)
            .clip(shape)
            .background(tileColor)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = androidx.compose.ui.semantics.Role.Button,
                onClick = onClick,
            ),
    ) {
        if (!imageUrl.isNullOrBlank()) {
            // The category's top playlist cover, tilted into the corner like a record sleeve.
            SmartImage(
                url = imageUrl,
                shape = RoundedCornerShape(6.dp),
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 14.dp, y = 6.dp)
                    .size(76.dp)
                    .graphicsLayer {
                        rotationZ = 22f
                        shadowElevation = 10.dp.toPx()
                        this.shape = RoundedCornerShape(6.dp)
                        clip = true
                    },
            )
        }
        // A soft light from the top-left keeps flat colours from looking like placeholders.
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.linearGradient(
                        0f to Color.White.copy(alpha = 0.10f),
                        0.6f to Color.Transparent,
                    )
                )
        )
        Text(
            text = title,
            style = MusiqueType.cardTitle.copy(fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold),
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 12.dp, end = 40.dp, top = 11.dp),
        )
        Box(
            Modifier
                .fillMaxSize()
                .border(1.dp, TileOutline, shape)
        )
    }
}

/** Two-column Browse Categories grid laid out as LazyColumn rows; [keyPrefix] keeps grids apart. */
fun LazyListScope.browseCategoryGrid(
    tiles: List<BrowseTileItem>,
    keyPrefix: String = "browse",
    onTileClick: (BrowseTileItem) -> Unit,
) {
    itemsIndexed(tiles.chunked(2), key = { index, row -> "${keyPrefix}_${index}_${row.first().uri ?: row.first().title}" }) { _, row ->
        BrowseCategoryRow(row, onTileClick)
    }
}

@Composable
internal fun BrowseCategoryRow(row: List<BrowseTileItem>, onTileClick: (BrowseTileItem) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MusiqueDimens.screenPadding)
            .padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        row.forEach { tile ->
            BrowseCategoryTile(
                title = tile.title,
                imageUrl = tile.imageUrl,
                color = tile.color,
                onClick = { onTileClick(tile) },
                modifier = Modifier.weight(1f),
            )
        }
        if (row.size == 1) Spacer(Modifier.weight(1f))
    }
}

/** Apple style pill: white@10% with white text, or white with near-black text when selected. */
@Composable
fun SearchPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .height(34.dp)
            .pressScale(interaction, pressedScale = 0.95f)
            .clip(CircleShape)
            .background(if (selected) MusiqueColors.pillSelected else PillFill)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MusiqueType.navLabel.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
            color = if (selected) MusiqueColors.onPillSelected else MusiqueColors.textPrimary,
            maxLines = 1,
        )
    }
}

/** Section header with tight Apple spacing. */
@Composable
fun SearchSectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = MusiqueDimens.screenPadding, end = MusiqueDimens.screenPadding, top = 22.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = SearchSectionTitle,
            color = MusiqueColors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

/** Small text action for a section header, e.g. "Clear". */
@Composable
fun SearchHeaderAction(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        style = MusiqueType.rowSubtitle.copy(fontWeight = FontWeight.Medium),
        color = MusiqueColors.textSecondary,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

/** Placeholder with the exact geometry of a 48dp artwork list row. */
@Composable
fun SearchSkeletonRow(modifier: Modifier = Modifier, round: Boolean = false) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = MusiqueDimens.rowHeight)
            .padding(start = MusiqueDimens.screenPadding, end = MusiqueDimens.screenPadding, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SkeletonBox(
            modifier = Modifier.size(MusiqueDimens.rowArtworkSize),
            shape = if (round) RoundedCornerShape(50) else RoundedCornerShape(8.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SkeletonBox(
                modifier = Modifier.fillMaxWidth(0.58f).height(14.dp),
                shape = RoundedCornerShape(4.dp),
            )
            SkeletonBox(
                modifier = Modifier.fillMaxWidth(0.36f).height(12.dp),
                shape = RoundedCornerShape(4.dp),
            )
        }
    }
}

/**
 * Apple Music Top Result: large artwork, type label, bold title, detail line and a white Play pill.
 * [onPlay] null hides the pill (artists and shows just open).
 */
@Composable
fun SearchTopResultCard(
    title: String,
    typeLabel: String,
    detail: String?,
    artworkUrl: String?,
    isArtist: Boolean,
    onOpen: () -> Unit,
    onPlay: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape: Shape = MusiqueShapes.card
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = MusiqueDimens.screenPadding)
            .pressScale(interaction, pressedScale = 0.98f)
            .clip(shape)
            .background(MusiqueColors.card)
            .border(1.dp, TileOutline, shape)
            .clickable(interactionSource = interaction, indication = null, onClick = onOpen)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmartImage(
            url = artworkUrl,
            imageSize = 96.dp,
            shape = if (isArtist) CircleShape else MusiqueShapes.artworkSmall,
            contentDescription = null,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = typeLabel.uppercase(),
                style = MusiqueType.eyebrow,
                color = MusiqueColors.textTertiary,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = title,
                style = MusiqueType.heroTitle.copy(fontSize = 19.sp, lineHeight = 23.sp, fontWeight = FontWeight.Bold),
                color = MusiqueColors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onPlay != null) {
                Spacer(Modifier.height(10.dp))
                val playInteraction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .height(32.dp)
                        .pressScale(playInteraction, pressedScale = 0.93f)
                        .clip(CircleShape)
                        .background(MusiqueColors.pillSelected)
                        .clickable(interactionSource = playInteraction, indication = null, onClick = onPlay)
                        .padding(start = 10.dp, end = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = MusiqueColors.onPillSelected,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.common_play),
                        style = MusiqueType.navLabel.copy(fontWeight = FontWeight.SemiBold),
                        color = MusiqueColors.onPillSelected,
                    )
                }
            }
        }
    }
}

/** "Song", "Album", "Playlist"... the kind line Spotify shows under a search result. */
@Composable
fun searchKindLabel(item: app.musique.core.search.SearchItem): String = stringResource(
    when (item.kind) {
        "track" -> R.string.search_kind_song
        "artist" -> R.string.home_kind_artist
        "album" -> when (item.albumType) {
            "SINGLE" -> R.string.search_kind_single
            "EP" -> R.string.search_kind_ep
            "COMPILATION" -> R.string.search_kind_compilation
            else -> R.string.home_kind_album
        }
        "playlist" -> R.string.home_kind_playlist
        "show" -> R.string.home_kind_show
        "episode" -> R.string.home_kind_episode
        "audiobook" -> R.string.home_kind_audiobook
        "user" -> R.string.search_kind_profile
        else -> R.string.search_kind_genre
    }
)

/** "Album • Artist", "Playlist • Owner", "Profile": Spotify's second line for a result row. */
@Composable
fun searchSubtitle(item: app.musique.core.search.SearchItem, withKind: Boolean = true): String {
    val kind = searchKindLabel(item)
    val detail = when (item.kind) {
        "album" -> listOfNotNull(item.year?.toString(), item.subtitle.ifBlank { null }).joinToString(" • ")
        "artist", "user", "genre" -> ""
        else -> item.subtitle
    }
    return when {
        !withKind -> detail.ifBlank { kind }
        detail.isBlank() -> kind
        else -> "$kind • $detail"
    }
}

/** One non-song result row: artwork (round for artists and profiles), title and kind line. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SearchEntityRow(
    item: app.musique.core.search.SearchItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String = searchSubtitle(item),
    onLongClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val round = item.kind == "artist" || item.kind == "user"
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = MusiqueDimens.rowHeight)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = MusiqueDimens.screenPadding, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item.kind == "genre" && item.imageUrl.isNullOrBlank()) {
            Box(
                Modifier
                    .size(MusiqueDimens.rowArtworkSize)
                    .clip(RoundedCornerShape(8.dp))
                    .background(parseHexColor(item.color) ?: TileFallback)
            )
        } else {
            SmartImage(
                url = item.imageUrl,
                imageSize = MusiqueDimens.rowArtworkSize,
                shape = if (round) CircleShape else RoundedCornerShape(8.dp),
                contentDescription = null,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (item.explicit) {
                    Box(
                        Modifier
                            .padding(end = 4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MusiqueColors.textTertiary)
                            .padding(horizontal = 3.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("E", style = MusiqueType.eyebrow.copy(fontSize = 9.sp), color = MusiqueColors.canvas)
                    }
                }
                Text(
                    text = subtitle,
                    style = MusiqueType.rowSubtitle,
                    color = MusiqueColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.invoke()
    }
}

/** Centered icon, title, message and action for empty, error and logged-out states. */
@Composable
fun SearchMessage(
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    title: String,
    message: String? = null,
    action: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = MusiqueColors.textTertiary, modifier = Modifier.size(48.dp))
        }
        Text(
            text = title,
            style = MusiqueType.rowTitle.copy(fontWeight = FontWeight.Bold),
            color = MusiqueColors.textPrimary,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        if (message != null) {
            Text(
                text = message,
                style = MusiqueType.cardSubtitle,
                color = MusiqueColors.textSecondary,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        if (action != null && onAction != null) {
            androidx.compose.material3.TextButton(onClick = onAction) {
                Text(text = action, style = MusiqueType.button, color = MusiqueColors.textPrimary)
            }
        }
    }
}

/** Spinner row at the end of a paged list. */
@Composable
fun SearchLoadingRow() {
    Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
        androidx.compose.material3.CircularProgressIndicator(
            modifier = Modifier.size(24.dp),
            strokeWidth = 2.dp,
            color = MusiqueColors.textSecondary,
        )
    }
}
