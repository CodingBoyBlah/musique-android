@file:Suppress("COMPOSE_APPLIER_CALL_MISMATCH")

package app.musique.ui.components.rows

import android.annotation.SuppressLint
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.core.model.Artist
import app.musique.core.model.CoverSize
import app.musique.core.model.PlayableAudio
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.core.model.sharedTransitionKey
import app.musique.data.setting.LocalSwipeActionHandler
import app.musique.data.setting.LocalSwipeGestureSettings
import app.musique.data.setting.buildLongPressAction
import app.musique.data.setting.buildSwipeGesturesForTrack
import app.musique.ui.GlobalPopupController
import app.musique.ui.Haptics
import app.musique.ui.PopupSpec
import app.musique.ui.components.musique.RowMoreButton
import app.musique.ui.components.SkeletonBox

@SuppressLint("UnusedBoxWithConstraintsScope")
@Composable
fun SharedTransitionScope.SwipeableTrackRowConfigured(
    track: Track?,
    modifier: Modifier = Modifier,
    currentAudio: PlayableAudio? = null,

    isLiked: Boolean = false,
    isPlaybackPlaying: Boolean = false,
    isTransitioning: Boolean = false,
    isSelected: Boolean = false,

    /**
     * Instead of showing artists names show the album name
     */
    showAlbumName: Boolean = false,

    onRowClick: (() -> Unit)? = null,
    onRowLongClick: (() -> Unit)? = null,
    onArtworkClick: (() -> Unit)? = null,
    onTitleClick: (() -> Unit)? = null,
    onArtistClick: ((Artist) -> Unit)? = null,

    trailingContent: @Composable (() -> Unit)? = null,

    startGestures: List<SwipeGesture>? = null,
    endGestures: List<SwipeGesture>? = null,
) {
    val context = LocalContext.current
    val view = LocalView.current

    if (track == null) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SkeletonBox(
                modifier = Modifier.size(48.dp),
                shape = RoundedCornerShape(8.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                SkeletonBox(
                    modifier = Modifier
                        .fillMaxWidth(0.7f)
                        .height(16.dp),
                    shape = RoundedCornerShape(4.dp)
                )
                SkeletonBox(
                    modifier = Modifier
                        .fillMaxWidth(0.4f)
                        .height(12.dp),
                )
            }
        }
        return
    }

    val wrappedOnRowClick = onRowClick?.let { click ->
        {
            Haptics.confirm(context, view)
            click()
        }
    }

    val artworkUrl = remember(track.uri) {
        val albumUrl = track.album?.getCover(CoverSize.SMALL)?.uri ?: ""
        if (albumUrl.startsWith("https://")) {
            albumUrl
        } else {
            ALBUM_COVER_URL + albumUrl
        }
    }

    BoxWithConstraints(modifier = modifier) {
        val (start, end) = if (startGestures != null && endGestures != null) {
            startGestures to endGestures
        } else {
            rememberTrackGestures(track, isLiked)
        }

        val settings = LocalSwipeGestureSettings.current
        val handler = LocalSwipeActionHandler.current
        val longPressAction = remember(settings, track, startGestures, endGestures) {
            if (startGestures != null && endGestures != null) null
            else buildLongPressAction(settings, handler, track)
        }

        SwipeableRowWithGestures(
            startGestures = start,
            endGestures = end,
            modifier = Modifier
        ) {
            TrackRow(
                title = track.name,
                trackUri = track.uri,
                artists = track.artists,
                artworkUrl = artworkUrl,
                isExplicit = track.explicit,
                isLoaded = currentAudio?.uri.equals(track.uri),
                isPlaying = isPlaybackPlaying,
                isSelected = isSelected,

                showAlbumName = showAlbumName,
                albumName = track.album?.name,

                onRowClick = wrappedOnRowClick,
                onRowLongClick = {
                    if (onRowLongClick != null) {
                        onRowLongClick.invoke()
                    } else {
                        longPressAction?.invoke()
                    }
                },
                onArtistClick = onArtistClick,
                onArtworkClick = onArtworkClick,
                onTitleClick = onTitleClick,

                trailingContent = {
                    if (isLiked) {
                        Icon(
                            Icons.Rounded.Favorite,
                            contentDescription = stringResource(R.string.common_liked),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                    }

                    trailingContent?.invoke()

                    RowMoreButton(
                        onClick = {
                            GlobalPopupController.show(PopupSpec.TrackInfo(track = track, isLiked = isLiked))
                        },
                    )
                },

                sharedTransitionScope = this@SwipeableTrackRowConfigured,
                sharedTransitionKey = if (isTransitioning)
                    track.album?.sharedTransitionKey() else null,
            )
        }
    }
}

@Composable
fun rememberTrackGestures(
    track: Track,
    isLiked: Boolean = false
): Pair<List<SwipeGesture>, List<SwipeGesture>> {
    val settings = LocalSwipeGestureSettings.current
    val handler = LocalSwipeActionHandler.current

    val colorscheme = MaterialTheme.colorScheme

    val (start, end) = remember(settings, track, isLiked) {
        buildSwipeGesturesForTrack(settings, handler, track, colorscheme, isLiked)
    }

    return start to end
}

private fun formatDuration(ms: Int): String {
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}
