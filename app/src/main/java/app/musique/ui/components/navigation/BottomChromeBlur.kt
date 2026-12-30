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
import androidx.compose.ui.draw.drawWithCache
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Holds the page's recorded layer so the bottom chrome can blur what scrolls under it. */
@Stable
class PageBackdrop {
    internal var layer: GraphicsLayer? by mutableStateOf(null)
}

@Composable
fun rememberPageBackdrop(): PageBackdrop = remember { PageBackdrop() }

/**
 * Records the page into a layer (drawn once, as normal) that [BottomChromeBlur] draws blurred.
 * Skips recording completely when [active] is false (e.g. Now Playing sheet expanded) or below API 31.
 */
@Composable
fun Modifier.pageBackdropSource(backdrop: PageBackdrop, active: Boolean = true): Modifier {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !active) {
        return this
    }
    val layer = rememberGraphicsLayer()
    if (backdrop.layer !== layer) backdrop.layer = layer
    return drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }
}

/**
 * Single lightweight blur band at quarter resolution (1/16th pixel count): visually indistinguishable
 * behind the bottom scrim while eliminating multi-pass Offscreen RenderEffect frame drops.
 */
private const val BAND_SCALE = 0.25f
private val BLUR_RADIUS = 24.dp

private val ChromeMaskStops = arrayOf(
    0.00f to Color.Transparent,
    0.42f to Color.Black,
    1.00f to Color.Black,
)

private val ChromeShadeStops = arrayOf(
    0.00f to Color.Transparent,
    0.38f to Color.Black.copy(alpha = 0.24f),
    0.76f to Color.Black.copy(alpha = 0.62f),
    1.00f to Color.Black,
)

private val FallbackScrimStops = arrayOf(
    0.00f to Color.Transparent,
    0.30f to Color.Black.copy(alpha = 0.55f),
    0.60f to Color.Black.copy(alpha = 0.85f),
    1.00f to Color.Black,
)

/**
 * Cider's bottom edge: the page scrolls under the opaque mini player and tab bar into a soft
 * quarter-resolution gaussian blur and deepening scrim.
 *
 * Below Android 12 (or when inactive) there is no RenderEffect, so it falls back to a soft dark scrim.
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
    val density = LocalDensity.current
    val blurEffect = remember(density) {
        val r = with(density) { BLUR_RADIUS.toPx() * BAND_SCALE }
        BlurEffect(r, r, TileMode.Clamp)
    }
    Box(modifier.fillMaxWidth().height(height)) {
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithCache {
                    val mask = Brush.verticalGradient(colorStops = ChromeMaskStops)
                    onDrawWithContent {
                        drawContent()
                        drawRect(mask, blendMode = BlendMode.DstIn)
                    }
                },
        ) {
            // Drawn at quarter size, blurred there at quarter radius, then scaled back up:
            // blurred content has no high-frequency detail to lose, and the GPU blurs 1/16th the pixels.
            Box(
                Modifier
                    .matchParentSize()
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
                        renderEffect = blurEffect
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
        // A light shade that deepens downwards, so the chrome's text reads on any content.
        Box(
            Modifier
                .matchParentSize()
                .drawWithCache {
                    val shade = Brush.verticalGradient(colorStops = ChromeShadeStops)
                    onDrawBehind { drawRect(shade) }
                },
        )
    }
}

@Composable
private fun ScrimFallback(height: Dp, modifier: Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .drawWithCache {
                val scrim = Brush.verticalGradient(colorStops = FallbackScrimStops)
                onDrawBehind { drawRect(scrim) }
            },
    )
}
