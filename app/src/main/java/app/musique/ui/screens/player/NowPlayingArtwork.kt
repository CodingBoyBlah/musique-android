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

/** One decoded cover shared by the sharp image and its soft continuation behind the title. */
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
    val pausedBottom = titleTop - 22.dp
    val pausedSize = minOf(
        containerWidth - MusiqueDimens.playerHorizontalPadding * 2,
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
        // Blur at quarter resolution. The colour outlasts the detail, so the cover never
        // ends in a horizontal seam. Older devices use the curved mask alone.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val washSize = minOf(titleTop + 66.dp, fullSize * 1.35f)
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                colorFilter = filter,
                modifier = Modifier
                    .requiredSize(washSize / 4)
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = 4f
                        scaleY = 4f
                        translationX = (containerWidth - washSize).toPx() / 2f
                        alpha = feather()
                        compositingStrategy = CompositingStrategy.Offscreen
                    }
                    .drawWithCache {
                        val wash = Brush.verticalGradient(
                            0f to Color.Black,
                            0.62f to Color.Black,
                            0.75f to Color.Black.copy(alpha = 0.86f),
                            0.84f to Color.Black.copy(alpha = 0.42f),
                            0.94f to Color.Black.copy(alpha = 0.06f),
                            1f to Color.Transparent,
                        )
                        onDrawWithContent {
                            drawContent()
                            drawRect(wash, blendMode = BlendMode.DstIn)
                        }
                    }
                    .blur(5.dp),
            )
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
                    // An off-centre arc keeps the middle sharp a little longer than the sides.
                    val end = titleTop.toPx().coerceIn(1f, size.height)
                    val mask = Brush.radialGradient(
                        0.80f to Color.Transparent,
                        0.84f to Color.Black.copy(alpha = 0.06f),
                        0.88f to Color.Black.copy(alpha = 0.29f),
                        0.92f to Color.Black.copy(alpha = 0.69f),
                        0.96f to Color.Black.copy(alpha = 0.95f),
                        1f to Color.Black,
                        center = Offset(size.width * 0.43f, -end * 0.48f),
                        radius = end * 1.48f,
                    )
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
