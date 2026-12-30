package app.musique.ui.screens.player

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.tooling.preview.Preview
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.theme.ArtworkPalette
import app.musique.ui.theme.MeshBackdrop
import app.musique.ui.theme.MeshColor
import app.musique.ui.theme.shadeForWhiteText
import kotlin.math.min
import kotlin.random.Random

// Dither at screen resolution, after scaling and shading the mesh. A fixed pattern
// breaks up 8-bit colour bands without flickering when the backdrop moves.
private val backdropDither by lazy {
    val side = 128
    val random = Random(42)
    val pixels = IntArray(side * side) {
        val alpha = random.nextInt(4)
        val rgb = if (random.nextBoolean()) 0xffffff else 0
        (alpha shl 24) or rgb
    }
    val tile = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
    ShaderBrush(ImageShader(tile.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
}

/**
 * The room the record plays in, as on the desktop app: a moving mesh of the cover's colours
 * ([MeshBackdrop]), not a blurred copy of the cover, so no shape of the artwork sits behind the
 * lyrics. A shade deepens towards the controls, as strong as the room's brightest pool needs so
 * white type stays readable whichever colour drifts under it.
 *
 * [artworkUrl] is kept for callers; the mesh comes from [palette].
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun NowPlayingBackdrop(
    palette: ArtworkPalette,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    artworkUrl: String? = null,
    animateDrift: Boolean = true,
    monochrome: Boolean = LocalUiSettings.current.monochromePlayer,
    scrimAlpha: Float = 0.22f,
) {
    val mesh = remember(palette.mesh, monochrome) {
        if (!monochrome) palette.mesh else palette.mesh.map { m ->
            val l = m.color.luminance().coerceIn(0.06f, 0.70f)
            MeshColor(Color(l, l, l), m.share)
        }
    }
    // Shade from the brightest pool, not the average: any pool can drift under the controls, and
    // white text needs the shaded room at or under ~0.08 relative luminance there (about 5.5:1 for
    // 60% white, 10:1 for full white). Pale covers get a deeper shade, dark ones barely any.
    val shade = remember(mesh) { shadeForWhiteText(mesh, targetLuminance = 0.08f) }

    Box(modifier.fillMaxSize()) {
        MeshBackdrop(mesh = mesh, moving = isPlaying && animateDrift)
        Box(
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    val gradient = Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = shade * 0.45f),
                        0.45f to Color.Black.copy(alpha = shade * 0.8f),
                        0.62f to Color.Black.copy(alpha = shade),
                        1f to Color.Black.copy(alpha = min(0.9f, shade + 0.1f)),
                    )
                    onDrawBehind {
                        drawRect(gradient)
                        drawRect(backdropDither)
                    }
                },
        )
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 892)
@Composable
private fun NowPlayingBackdropPreview() {
    NowPlayingBackdrop(palette = ArtworkPalette.Default, isPlaying = false)
}
