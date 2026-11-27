package app.musique.ui.screens.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.tooling.preview.Preview
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.theme.ArtworkPalette
import app.musique.ui.theme.MeshBackdrop
import app.musique.ui.theme.MeshColor
import app.musique.ui.theme.meshLight
import kotlin.math.min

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
    val light = remember(mesh) { meshLight(mesh) }
    // desktop: the shade over the lyric side scales with how bright the room can get
    val shade = (scrimAlpha * 0.5f + light * 0.85f).coerceIn(0.14f, 0.58f)

    Box(modifier.fillMaxSize()) {
        MeshBackdrop(mesh = mesh, moving = isPlaying && animateDrift)
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = shade * 0.45f),
                            0.5f to Color.Black.copy(alpha = shade * 0.75f),
                            1f to Color.Black.copy(alpha = min(0.78f, shade + 0.22f)),
                        ),
                    )
                },
        )
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 892)
@Composable
private fun NowPlayingBackdropPreview() {
    NowPlayingBackdrop(palette = ArtworkPalette.Default, isPlaying = false)
}
