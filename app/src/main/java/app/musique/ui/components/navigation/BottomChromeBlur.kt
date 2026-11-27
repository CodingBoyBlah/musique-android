package app.musique.ui.components.navigation

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

/** Holds the page's recorded layer so the bottom chrome can sample what scrolls under it. */
@Stable
class PageBackdrop {
    internal var layer: GraphicsLayer? = null
}

@Composable
fun rememberPageBackdrop(): PageBackdrop = remember { PageBackdrop() }

/** Records the page into a layer (drawn once, as normal) that [BottomChromeBlur] samples. */
@Composable
fun Modifier.pageBackdropSource(backdrop: PageBackdrop): Modifier {
    val layer = rememberGraphicsLayer()
    backdrop.layer = layer
    return drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }
}

/** How much smaller the sampled strip is than the screen; the blur hides the low resolution. */
private const val DOWNSAMPLE = 4f

/**
 * Cider's bottom edge: the page scrolls under the opaque mini player and tab bar into a real
 * gaussian blur. Each frame the strip of page behind the chrome is rendered offscreen at quarter
 * resolution and that small bitmap is blurred here. Sampling a bitmap (rather than drawing the
 * page's render node a second time under a blur, as a backdrop library does) keeps MIUI's
 * renderer happy: that combination overflowed its render thread.
 *
 * Below Android 12 there is no RenderEffect blur, so it falls back to a soft dark scrim.
 */
@Composable
fun BottomChromeBlur(
    backdrop: PageBackdrop,
    height: Dp,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        ScrimFallback(height, modifier)
        return
    }
    val density = LocalDensity.current
    val strip = rememberGraphicsLayer()
    var sample by remember { mutableStateOf<ImageBitmap?>(null) }
    val stripHeightPx = with(density) { height.toPx() }
    val currentStripHeight by rememberUpdatedState(stripHeightPx)

    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        while (isActive) {
            withFrameNanos { }
            val page = backdrop.layer ?: continue
            val pageSize = page.size
            val stripPx = currentStripHeight
            if (pageSize.width <= 0 || pageSize.height <= 0 || stripPx <= 0f) continue
            val w = (pageSize.width / DOWNSAMPLE).roundToInt().coerceAtLeast(1)
            val h = (stripPx / DOWNSAMPLE).roundToInt().coerceAtLeast(1)
            val top = pageSize.height - stripPx
            strip.record(density, LayoutDirection.Ltr, IntSize(w, h)) {
                scale(1f / DOWNSAMPLE, 1f / DOWNSAMPLE, pivot = Offset.Zero) {
                    translate(top = -top) { drawLayer(page) }
                }
            }
            sample = try {
                strip.toImageBitmap()
            } catch (e: Exception) {
                null
            }
        }
    }

    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .height(height)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                // fade the whole effect in from its top edge so there is no seam
                drawRect(
                    Brush.verticalGradient(0f to Color.Transparent, 0.32f to Color.Black, 1f to Color.Black),
                    blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                )
            },
    ) {
        sample?.let { bitmap ->
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                filterQuality = FilterQuality.Low,
                modifier = Modifier
                    .fillMaxSize()
                    .blur(22.dp, BlurredEdgeTreatment.Rectangle),
            )
        }
        // darken a touch so the opaque chrome and its text sit clearly on the wash
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.18f),
                        1f to Color.Black.copy(alpha = 0.42f),
                    ),
                ),
        )
    }
}

@Composable
private fun ScrimFallback(height: Dp, modifier: Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .background(
                Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.30f to Color.Black.copy(alpha = 0.55f),
                    0.60f to Color.Black.copy(alpha = 0.85f),
                    1f to Color.Black.copy(alpha = 0.94f),
                ),
            ),
    )
}
