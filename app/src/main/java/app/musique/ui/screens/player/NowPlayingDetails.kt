package app.musique.ui.screens.player

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.remember
import app.musique.ui.theme.pressScale
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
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
internal fun NowPlayingContext(
    source: NowPlayingSource?,
    contextName: String?,
    onOpenContext: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = modifier
            .heightIn(min = MusiqueDimens.minTouchTarget)
            .then(
                if (onOpenContext == null) Modifier else Modifier
                    .pressScale(interaction, pressedScale = 0.97f, pressedAlpha = 0.7f)
                    .clickable(interaction, indication = null, onClick = onOpenContext)
            ),
        verticalArrangement = Arrangement.Center,
    ) {
        val label = source?.let { stringResource(it.label) }
        if (label != null && label != contextName) {
            Text(
                stringResource(R.string.now_playing_from_type, label),
                style = MusiqueType.caption,
                color = MusiqueColors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        contextName?.let {
            Text(
                it, style = MusiqueType.cardTitle, color = MusiqueColors.textPrimary,
                overflow = TextOverflow.Ellipsis, maxLines = 1,
            )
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
