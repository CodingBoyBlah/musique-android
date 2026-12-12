package app.musique.ui.screens.player

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.core.model.OutifyUri
import app.musique.core.model.PlayableAudio
import app.musique.core.model.SpotifyUri
import app.musique.ui.components.navigation.Route
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType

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
