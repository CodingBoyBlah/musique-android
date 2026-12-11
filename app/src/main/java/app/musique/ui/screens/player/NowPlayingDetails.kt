package app.musique.ui.screens.player

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.core.catalog.ArtistOverview
import app.musique.core.catalog.TrackCredits
import app.musique.core.model.CoverSize
import app.musique.core.model.OutifyUri
import app.musique.core.model.PlayableAudio
import app.musique.core.model.SpotifyUri
import app.musique.core.model.getCover
import app.musique.ui.components.SmartImage
import app.musique.ui.components.navigation.Route
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import java.text.NumberFormat

internal data class NowPlayingSource(val label: Int, val route: Route?)

internal fun nowPlayingSource(uri: String?, audio: PlayableAudio?): NowPlayingSource? {
    if (uri?.startsWith("spotify:user:") == true && uri.endsWith(":collection")) {
        return NowPlayingSource(R.string.common_liked_songs, Route.LikedScreen())
    }
    return when (val parsed = uri?.let(OutifyUri::fromUriString)) {
        OutifyUri.Liked -> NowPlayingSource(R.string.common_liked_songs, Route.LikedScreen())
        is OutifyUri.ArtistLiked -> NowPlayingSource(
            R.string.now_playing_context_artist, Route.ArtistScreen("spotify:artist:${parsed.artistId}"),
        )
        is SpotifyUri.Album -> NowPlayingSource(R.string.now_playing_context_album, Route.AlbumScreen(uri))
        is SpotifyUri.Artist -> NowPlayingSource(R.string.now_playing_context_artist, Route.ArtistScreen(uri))
        is SpotifyUri.Playlist -> NowPlayingSource(R.string.now_playing_context_playlist, Route.PlaylistScreen(uri))
        is SpotifyUri.Show -> NowPlayingSource(R.string.now_playing_context_show, Route.ShowScreen(uri))
        is SpotifyUri.Unknown -> when (parsed.kind) {
            "search" -> NowPlayingSource(R.string.nav_search, Route.SearchScreen)
            "station" -> NowPlayingSource(R.string.now_playing_context_radio, null)
            else -> albumOrShowSource(audio)
        }
        else -> albumOrShowSource(audio)
    }
}

private fun albumOrShowSource(audio: PlayableAudio?): NowPlayingSource? =
    audio?.sourceTrack?.album?.uri?.let {
        NowPlayingSource(R.string.now_playing_context_album, Route.AlbumScreen(it))
    } ?: audio?.sourceEpisode?.let { NowPlayingSource(R.string.now_playing_context_show, null) }

@Composable
internal fun NowPlayingHeader(
    source: NowPlayingSource?,
    contextName: String?,
    onOpenContext: (() -> Unit)?,
    onCollapse: (() -> Unit)?,
    onMore: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onCollapse != null) {
            PlayerIconButton(
                Icons.Rounded.KeyboardArrowDown,
                stringResource(R.string.now_playing_collapse),
                onCollapse,
            )
        } else {
            Spacer(Modifier.size(MusiqueDimens.minTouchTarget))
        }
        Column(
            modifier = Modifier.weight(1f)
                .then(if (onOpenContext != null) Modifier.clickable(onClick = onOpenContext) else Modifier)
                .padding(vertical = 4.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            source?.let {
                Text(
                    stringResource(R.string.now_playing_from_type, stringResource(it.label)),
                    style = MusiqueType.caption,
                    color = MusiqueColors.textSecondary,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
            contextName?.let {
                Text(
                    it, style = MusiqueType.rowTitle, color = MusiqueColors.textPrimary,
                    textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis, maxLines = 1,
                )
            }
        }
        if (onMore != null) {
            PlayerIconButton(Icons.Rounded.MoreHoriz, stringResource(R.string.player_more_options), onMore)
        } else {
            Spacer(Modifier.size(MusiqueDimens.minTouchTarget))
        }
    }
}

internal fun shareNowPlaying(context: Context, audio: PlayableAudio) {
    val mediaType = if (audio.isEpisode()) "episode" else "track"
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, "https://open.spotify.com/$mediaType/${audio.id}")
    }
    context.startActivity(Intent.createChooser(intent, null))
}

@Composable
internal fun NowPlayingCard(title: String, onClick: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(MusiqueShapes.cardLarge)
            .background(MusiqueColors.fillOnArtwork).clickable(onClick = onClick).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CardHeading(title)
        content()
    }
}

@Composable
internal fun NowPlayingArtistCard(
    artist: ArtistOverview,
    following: Boolean,
    onOpen: () -> Unit,
    onFollow: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().clip(MusiqueShapes.cardLarge)
            .background(MusiqueColors.fillOnArtwork).clickable(onClick = onOpen),
    ) {
        val image = artist.headerImageUrl ?: artist.avatarUrl
        if (image != null) {
            Box(Modifier.fillMaxWidth().height(160.dp)) {
                SmartImage(url = image, modifier = Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent))))
                Box(Modifier.align(Alignment.TopStart).padding(16.dp)) {
                    CardHeading(stringResource(R.string.now_playing_about_artist))
                }
            }
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (image == null) CardHeading(stringResource(R.string.now_playing_about_artist))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(artist.name, style = MusiqueType.cardTitle, color = MusiqueColors.textPrimary)
                    artist.monthlyListeners?.let { count ->
                        Text(
                            stringResource(R.string.now_playing_monthly_listeners, NumberFormat.getIntegerInstance().format(count)),
                            style = MusiqueType.cardSubtitle,
                            color = MusiqueColors.textSecondary,
                        )
                    }
                }
                artist.saved?.let { saved ->
                    TextButton(onClick = onFollow, enabled = !following) {
                        Text(stringResource(if (saved) R.string.artist_following else R.string.common_follow))
                    }
                }
            }
            artist.biography?.takeIf { it.isNotBlank() }?.let { biography ->
                Text(biography, style = MusiqueType.rowSubtitle, color = MusiqueColors.textSecondary,
                    maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun NowPlayingCreditsCard(credits: TrackCredits, onOpen: () -> Unit) {
    NowPlayingCard(stringResource(R.string.now_playing_credits), onOpen) {
        credits.sections.take(3).forEach { section ->
            Text(section.title, style = MusiqueType.caption, color = MusiqueColors.textSecondary)
            Text(section.people.joinToString { it.name }, style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun NowPlayingQueuePreview(audio: PlayableAudio, onOpen: () -> Unit) {
    NowPlayingCard(stringResource(R.string.queue_next_in_queue), onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val art = audio.getCover(CoverSize.SMALL)?.uri
            SmartImage(
                url = art?.let { if (it.startsWith("https://")) it else ALBUM_COVER_URL + it },
                shape = MusiqueShapes.artworkSmall,
                modifier = Modifier.size(MusiqueDimens.queueArtSize),
            )
            Column(Modifier.weight(1f)) {
                Text(audio.name, style = MusiqueType.rowTitle, color = MusiqueColors.textPrimary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(audio.artists?.joinToString { it.name } ?: audio.showName.orEmpty(),
                    style = MusiqueType.rowSubtitle, color = MusiqueColors.textSecondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun CardHeading(title: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MusiqueType.sectionTitle, color = MusiqueColors.textPrimary, modifier = Modifier.weight(1f))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MusiqueColors.textSecondary)
    }
}
