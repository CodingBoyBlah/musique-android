package app.musique.ui.screens.player

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.components.rememberSmartImageRequest
import app.musique.ui.theme.MusiqueDimens
import coil3.compose.rememberAsyncImagePainter

private data class BlurPass(val divisor: Int, val radius: Dp, val start: Float, val end: Float)

private val coverBlurs = listOf(
    BlurPass(8, 5.dp, 0.73f, 1f),
    BlurPass(4, 2.dp, 0.68f, 0.965f),
)

// Sample a smoothstep curve so the fade starts and finishes with a flat slope.
private fun Size.coverFade(end: Float, startFraction: Float, endFraction: Float): Brush {
    val radius = end * 3f
    val stops = Array(33) { index ->
        val t = index / 32f
        val y = lerp(startFraction, endFraction, t)
        (2f + y) / 3f to Color.Black.copy(alpha = t * t * (3f - 2f * t))
    }
    return Brush.radialGradient(
        *stops,
        center = Offset(width / 2f, -2f * end),
        radius = radius,
    )
}

/** The sharp cover and its Gaussian blur levels share a single decoded image and crop. */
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
    thumbSize: Dp = MusiqueDimens.lyricsCompactArtSize,
    thumbCorner: Dp = 8.dp,
    containerWidth: Dp = fullSize,
    canvasUrl: String? = null,
    playing: Boolean = true,
) {
    val painter = rememberAsyncImagePainter(rememberSmartImageRequest(artworkUrl, null))
    val filter = if (LocalUiSettings.current.monochromePlayer) remember {
        ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
    } else null
    val pausedBottom = titleTop - 26.dp
    val pausedSize = minOf(
        containerWidth - MusiqueDimens.screenPadding * 2,
        pausedBottom - statusTop - 40.dp,
    ).coerceAtLeast(1.dp)
    val feather = {
        (1f - pausedFraction().coerceIn(0f, 1f)) * (1f - lyricsFraction().coerceIn(0f, 1f))
    }

    Box(
        modifier = modifier
            .wrapContentSize(Alignment.TopStart, unbounded = true)
            .requiredSize(fullSize),
    ) {
        // Crossfade through two GPU blur radii. Only the render resolution changes.
        // Align both axes to the exact cover bounds, including fractional pixel rounding.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            for (pass in coverBlurs) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    colorFilter = filter,
                    modifier = Modifier
                        .requiredSize(fullSize / pass.divisor)
                        .graphicsLayer {
                            transformOrigin = TransformOrigin(0f, 0f)
                            scaleX = fullSize.roundToPx() / size.width
                            scaleY = scaleX
                            translationX = (containerWidth - fullSize).toPx() / 2f
                            alpha = feather()
                            compositingStrategy = CompositingStrategy.Offscreen
                        }
                        .drawWithCache {
                            val end = size.height * (titleTop / fullSize).coerceIn(0.01f, 1f)
                            val mask = size.coverFade(end, pass.start, pass.end)
                            onDrawWithContent {
                                drawContent()
                                drawRect(mask, blendMode = BlendMode.DstOut)
                            }
                        }
                        .blur(pass.radius),
                )
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val lyrics = lyricsFraction().coerceIn(0f, 1f)
                    val paused = pausedFraction().coerceIn(0f, 1f)
                    val art = lerp(fullSize.toPx(), pausedSize.toPx(), paused)
                    val scale = lerp(art, thumbSize.toPx(), lyrics) / fullSize.toPx()
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = scale
                    scaleY = scale
                    translationX = lerp((containerWidth.toPx() - art) / 2f, thumbX.toPx(), lyrics)
                    translationY = lerp((pausedBottom - pausedSize).toPx() * paused, thumbY.toPx(), lyrics)
                    val corner = lerp(18.dp.toPx() * paused, thumbCorner.toPx(), lyrics)
                    shape = if (corner < 0.5f) RectangleShape else RoundedCornerShape(corner / scale)
                    clip = true
                    shadowElevation = 16.dp.toPx() * paused * (1f - lyrics)
                    compositingStrategy = CompositingStrategy.Offscreen
                }
                .drawWithCache {
                    val shade = Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.44f), Color.Transparent),
                        endY = statusTop.toPx() + 42.dp.toPx(),
                    )
                    val end = titleTop.toPx().coerceIn(1f, size.height)
                    val mask = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        size.coverFade(end, 0.62f, 0.91f)
                    } else size.coverFade(end, 0.66f, 1f)
                    onDrawWithContent {
                        drawContent()
                        val opacity = feather()
                        if (opacity > 0f) {
                            drawRect(shade, alpha = opacity)
                            drawRect(mask, alpha = opacity, blendMode = BlendMode.DstOut)
                        }
                    }
                },
        ) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                colorFilter = filter,
                modifier = Modifier.fillMaxSize(),
            )
            if (canvasUrl != null && playing) {
                CanvasVideo(url = canvasUrl, playing = true, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
