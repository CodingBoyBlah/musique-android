package app.musique.ui.screens.player

import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.components.SmartImage

/** A single cover layer extends under the status bar and contracts into the lyrics thumbnail. */
@Composable
internal fun NowPlayingArtwork(
    artworkUrl: String?,
    fullSize: Dp,
    statusTop: Dp,
    titleTop: Dp,
    thumbX: Dp,
    thumbY: Dp,
    pausedFraction: () -> Float,
    lyricsFraction: () -> Float,
    modifier: Modifier = Modifier,
    thumbSize: Dp = 48.dp,
    thumbCorner: Dp = 8.dp,
    /** Screen width. [fullSize] may be wider (the cover fills down to the title), so it is centred. */
    containerWidth: Dp = fullSize,
    /** Spotify Canvas video drawn over the cover while it loops. */
    canvasUrl: String? = null,
    playing: Boolean = true,
) {
    Box(
        modifier = modifier
            .wrapContentSize(Alignment.TopStart, unbounded = true)
            .requiredSize(fullSize)
            .graphicsLayer {
                val lyrics = lyricsFraction().coerceIn(0f, 1f)
                val full = fullSize.toPx()
                val width = containerWidth.toPx()
                // Ease out slightly on pause, always keeping both edges against the glass.
                val artScale = maxOf(width / full, 1f - 0.035f * pausedFraction())
                val artX = (width - full * artScale) / 2f
                val thumbScale = thumbSize.toPx() / full
                val s = lerp(artScale, thumbScale, lyrics)

                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = s
                scaleY = s
                translationX = lerp(artX, thumbX.toPx(), lyrics)
                translationY = thumbY.toPx() * lyrics

                val corner = thumbCorner.toPx() * lyrics
                // The shape is drawn before scaling, so divide to keep the on-screen radius.
                val radius = corner / s.coerceAtLeast(0.01f)
                shape = if (radius < 0.5f) RectangleShape else RoundedCornerShape(radius)
                clip = true
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .drawWithContent {
                drawContent()
                val strength = (1f - lyricsFraction()).coerceIn(0f, 1f)
                if (strength > 0f) {
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.44f * strength),
                            1f to Color.Transparent,
                            endY = statusTop.toPx() + 42.dp.toPx(),
                        ),
                    )
                    // Finish fading at the title even on short screens and with large text.
                    val end = titleTop.toPx().coerceIn(1f, size.height)
                    drawRect(
                        brush = Brush.verticalGradient(
                            0.64f to Color.Black,
                            0.75f to Color.Black.copy(alpha = 1f - strength * 0.12f),
                            0.84f to Color.Black.copy(alpha = 1f - strength * 0.52f),
                            0.93f to Color.Black.copy(alpha = 1f - strength * 0.90f),
                            1f to Color.Black.copy(alpha = 1f - strength),
                            endY = end,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
            },
    ) {
        SmartImage(
            url = artworkUrl,
            monochrome = LocalUiSettings.current.monochromePlayer,
            shape = RectangleShape,
            modifier = Modifier.fillMaxSize(),
        )
        if (canvasUrl != null) {
            CanvasVideo(url = canvasUrl, playing = playing, modifier = Modifier.fillMaxSize())
        }
    }
}
