package app.musique.ui.components.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp

/**
 * Cider's bottom edge: the page sinks into darkness under the opaque mini player and tab bar.
 *
 * A Haze backdrop blur here crashed the render thread on MIUI (stack overflow in
 * RenderNode::prepareTree via MiBackgroundBlurBlend), so this is a soft scrim until a blur that
 * survives that renderer is in place.
 */
@Composable
fun BottomChromeBlur(
    height: Dp,
    modifier: Modifier = Modifier,
) {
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
