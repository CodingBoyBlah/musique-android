package app.musique.ui.components.navigation

import androidx.compose.animation.core.EaseOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.musique.ui.theme.MusiqueColors
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur

/**
 * Cider's bottom edge: the page scrolls under the mini player and tab bar into a real gaussian
 * blur that grows in strength towards the bottom of the screen and darkens, so the opaque chrome
 * floats on a soft, out of focus copy of the content instead of on sharp text.
 *
 * [height] covers the chrome plus some headroom above it, where the blur ramps in from nothing.
 */
@Composable
fun BottomChromeBlur(
    state: HazeState,
    height: Dp,
    modifier: Modifier = Modifier,
) {
    val style = remember {
        HazeBlurStyle {
            blurRadius(26.dp)
            backgroundColor(MusiqueColors.canvas)
            noiseFactor(0f)
            colorEffects(listOf(HazeColorEffect.tint(Color.Black.copy(alpha = 0.28f))))
            fallbackColorEffect(HazeColorEffect.tint(Color.Black.copy(alpha = 0.82f)))
            progressive(
                HazeProgressive.verticalGradient(
                    easing = EaseOut,
                    startIntensity = 0f,
                    endIntensity = 1f,
                ),
            )
            // Fade the whole effect in from the top edge so there is no visible seam.
            mask(
                Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.35f to Color.Black,
                    1f to Color.Black,
                ),
            )
        }
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .hazeBlur(HazeInput.Sources(state), style = style),
    )
}
