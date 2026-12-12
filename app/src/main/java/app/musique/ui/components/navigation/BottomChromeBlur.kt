package app.musique.ui.components.navigation

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Holds the page's recorded layer so the bottom chrome can blur what scrolls under it. */
@Stable
class PageBackdrop {
    internal var layer: GraphicsLayer? by mutableStateOf(null)
}

@Composable
fun rememberPageBackdrop(): PageBackdrop = remember { PageBackdrop() }

/** Records the page into a layer (drawn once, as normal) that [BottomChromeBlur] draws blurred. */
@Composable
fun Modifier.pageBackdropSource(backdrop: PageBackdrop): Modifier {
    val layer = rememberGraphicsLayer()
    if (backdrop.layer !== layer) backdrop.layer = layer
    return drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }
}

/**
 * Progressive blur bands, Cider style: each band blurs the page harder than the one above and
 * fades in over its own stretch, so the blur grows smoothly towards the bottom of the screen
 * instead of starting at one fixed strength. (start of fade-in, fully in, radius)
 */
private val Bands = listOf(
    Triple(0.00f, 0.34f, 8.dp),
    Triple(0.26f, 0.60f, 20.dp),
    Triple(0.52f, 0.86f, 36.dp),
)

/** Bands are blurred at this fraction of screen resolution: a quarter of the pixels to blur. */
private const val BAND_SCALE = 0.5f

/**
 * Cider's bottom edge: the page scrolls under the opaque mini player and tab bar into a
 * progressive gaussian blur. Each band draws the page's live render node straight under a
 * RenderEffect blur: nothing is recorded or read back per frame, so scrolling costs only the GPU
 * blur itself. The bands only reference the page layer (which itself never contains the bands),
 * so the render tree has no cycle.
 *
 * Below Android 12 there is no RenderEffect, so it falls back to a soft dark scrim.
 */
@Composable
fun BottomChromeBlur(
    backdrop: PageBackdrop,
    height: Dp,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !active) {
        ScrimFallback(height, modifier)
        return
    }
    Box(modifier.fillMaxWidth().height(height)) {
        Bands.forEach { (fadeStart, fadeEnd, radius) ->
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            Brush.verticalGradient(
                                fadeStart to Color.Transparent,
                                fadeEnd to Color.Black,
                                1f to Color.Black,
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    },
            ) {
                // Drawn at half size, blurred there at half radius, then scaled back up: blurred
                // content has no detail to lose, and the GPU blurs a quarter of the pixels.
                Box(
                    Modifier
                        .matchParentSize()
                        // measured at half size so the blurred layer texture really is a quarter
                        .layout { measurable, constraints ->
                            val w = (constraints.maxWidth * BAND_SCALE).toInt().coerceAtLeast(1)
                            val h = (constraints.maxHeight * BAND_SCALE).toInt().coerceAtLeast(1)
                            val placeable = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(w, h))
                            layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, 0) }
                        }
                        .graphicsLayer {
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                            scaleX = 1f / BAND_SCALE
                            scaleY = 1f / BAND_SCALE
                            val r = radius.toPx() * BAND_SCALE
                            renderEffect = BlurEffect(r, r, TileMode.Clamp)
                            clip = true
                        }
                        .drawBehind {
                            val page = backdrop.layer ?: return@drawBehind
                            val pageHeight = page.size.height.toFloat()
                            if (pageHeight <= 0f) return@drawBehind
                            val stripHeight = size.height / BAND_SCALE
                            scale(BAND_SCALE, BAND_SCALE, pivot = androidx.compose.ui.geometry.Offset.Zero) {
                                translate(top = stripHeight - pageHeight) { drawLayer(page) }
                            }
                        },
                )
            }
        }
        // A light shade that deepens downwards, so the chrome's text reads on any content.
        Box(
            Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.4f to Color.Black.copy(alpha = 0.18f),
                        0.78f to Color.Black.copy(alpha = 0.54f),
                        1f to Color.Black,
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
                    1f to Color.Black,
                ),
            ),
    )
}
