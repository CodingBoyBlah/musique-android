package app.musique.ui.theme

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.ColorUtils
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** One colour of the room's mesh and how much of the sleeve it covers (0..1). */
@Immutable
data class MeshColor(val color: Color, val share: Float)

/** The desktop app's fallback room, for when nothing is playing yet. */
val MeshFallback = listOf(
    MeshColor(Color(52, 44, 96), 0.40f),
    MeshColor(Color(128, 76, 126), 0.25f),
    MeshColor(Color(62, 92, 152), 0.20f),
    MeshColor(Color(24, 20, 40), 0.15f),
)

private const val MESH_K = 6
private const val MESH_MAX = 5
private const val MESH_MERGE = 34f

private fun d2(a: FloatArray, b: FloatArray): Float {
    val r = a[0] - b[0]; val g = a[1] - b[1]; val bl = a[2] - b[2]
    return r * r + g * g + bl * bl
}

private fun hsl(rgb: FloatArray): FloatArray =
    FloatArray(3).also { ColorUtils.RGBToHSL(rgb[0].toInt(), rgb[1].toInt(), rgb[2].toInt(), it) }

private fun fromHsl(h: Float, s: Float, l: Float): Color =
    Color(ColorUtils.HSLToColor(floatArrayOf(((h % 360f) + 360f) % 360f, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))))

/**
 * The cover's palette for the mesh, ported from the desktop app (src/lib/ambient.ts meshPalette):
 * k-means seeded farthest-point from the pixel nearest the mean (deterministic, reaches small vivid
 * accents), near-identical clusters merged, each colour graded a touch richer and held between
 * near-black and a soft light, tiny accents kept at a floor share. A one or two colour sleeve gets
 * lighter and darker shades of its own main colour so it is still a mesh, not a sheet.
 */
fun meshPalette(pixels: List<FloatArray>): List<MeshColor> {
    val n = pixels.size
    if (n == 0) return MeshFallback
    val mean = FloatArray(3) { c -> pixels.sumOf { it[c].toDouble() }.toFloat() / n }
    var first = 0
    for (i in 1 until n) if (d2(pixels[i], mean) < d2(pixels[first], mean)) first = i
    val centres = mutableListOf(pixels[first].copyOf())
    val near = FloatArray(n) { d2(pixels[it], centres[0]) }
    while (centres.size < min(MESH_K, n)) {
        var far = 0
        for (i in 1 until n) if (near[i] > near[far]) far = i
        if (near[far] == 0f) break
        centres += pixels[far].copyOf()
        for (i in 0 until n) near[i] = min(near[i], d2(pixels[i], pixels[far]))
    }
    val owner = IntArray(n)
    repeat(10) {
        for (i in 0 until n) {
            var best = 0
            for (k in 1 until centres.size) if (d2(pixels[i], centres[k]) < d2(pixels[i], centres[best])) best = k
            owner[i] = best
        }
        val sum = Array(centres.size) { FloatArray(4) }
        for (i in 0 until n) {
            val s = sum[owner[i]]
            s[0] += pixels[i][0]; s[1] += pixels[i][1]; s[2] += pixels[i][2]; s[3]++
        }
        sum.forEachIndexed { k, s -> if (s[3] > 0) centres[k] = floatArrayOf(s[0] / s[3], s[1] / s[3], s[2] / s[3]) }
    }
    val counts = IntArray(centres.size).also { c -> owner.forEach { c[it]++ } }
    val ranked = centres.indices.map { centres[it] to counts[it].toFloat() / n }
        .filter { it.second > 0f }.sortedByDescending { it.second }
    val merged = mutableListOf<Pair<FloatArray, Float>>()
    for ((c, w) in ranked) {
        val twinIndex = merged.indexOfFirst { d2(it.first, c) < MESH_MERGE * MESH_MERGE }
        if (twinIndex >= 0) {
            val (tc, tw) = merged[twinIndex]
            val total = tw + w
            merged[twinIndex] = FloatArray(3) { (tc[it] * tw + c[it] * w) / total } to total
        } else merged += c.copyOf() to w
    }
    val out = merged.sortedByDescending { it.second }.take(MESH_MAX).map { (c, w) ->
        val h = hsl(c)
        MeshColor(fromHsl(h[0], (h[1] * 1.25f).coerceIn(0f, 0.88f), h[2].coerceIn(0.07f, 0.76f)), maxOf(0.05f, w))
    }.toMutableList()
    val seed = hsl(floatArrayOf(out[0].color.red * 255f, out[0].color.green * 255f, out[0].color.blue * 255f))
    val shades = listOf(0.14f to 0.03f, -0.12f to -0.03f, 0.24f to -0.05f)
    var i = 0
    while (out.size < 4 && i < shades.size) {
        val (dl, dh) = shades[i++]
        out += MeshColor(fromHsl(seed[0] + dh * 360f, seed[1], (seed[2] + dl).coerceIn(0.05f, 0.76f)), 0.14f)
    }
    return out
}

/** Relative luminance the room reaches where the type sits (desktop meshLight): average and peak. */
fun meshLight(mesh: List<MeshColor>): Float {
    if (mesh.isEmpty()) return 0f
    fun lum(c: Color) = ColorUtils.calculateLuminance(c.toArgb()).toFloat()
    val total = mesh.sumOf { it.share.toDouble() }.toFloat()
    val avg = mesh.sumOf { (lum(it.color) * it.share).toDouble() }.toFloat() / total
    val peak = mesh.maxOf { lum(it.color) }
    return avg * 0.6f + peak * 0.4f
}

/**
 * Black scrim alpha that brings the brightest colour of [mesh] down to [targetLuminance], so white
 * text over the room keeps its contrast whichever pool drifts under it (WCAG 1.4.3). Uses the
 * gamma 2.2 approximation of darkening an sRGB colour by alpha.
 */
fun shadeForWhiteText(mesh: List<MeshColor>, targetLuminance: Float): Float {
    if (mesh.isEmpty()) return 0.3f
    val peak = mesh.maxOf { ColorUtils.calculateLuminance(it.color.toArgb()).toFloat() }
    if (peak <= targetLuminance) return 0.18f
    val keep = Math.pow((targetLuminance / peak).toDouble(), 1.0 / 2.2).toFloat()
    return (1f - keep).coerceIn(0.18f, 0.86f)
}

// ---------------------------------------------------------------------------------------------
// The moving room (desktop src/components/layout/MeshRoom.tsx)

/** Small canvas, stretched to fill: the bilinear upscale turns pools into a seamless wash. */
private const val MW = 48
private const val MH = 96
private const val POOLS = 5
private const val SPEED = 1.3f
private const val EASE_TAU = 0.35f
private const val MESH_DRIFT_INTERVAL_NS = 48_000_000L // ~21fps ambient drift
private const val MESH_SETTLE_INTERVAL_NS = 33_000_000L // ~30fps color transition

/** Anchor, reach and two periods (s) of each pool's Lissajous loop; periods never line up. */
private val Paths = arrayOf(
    floatArrayOf(0.28f, 0.32f, 0.30f, 0.30f, 9.3f, 10.9f, 0.0f),
    floatArrayOf(0.74f, 0.28f, 0.28f, 0.32f, 11.7f, 8.7f, 1.7f),
    floatArrayOf(0.70f, 0.74f, 0.32f, 0.28f, 8.1f, 12.1f, 3.1f),
    floatArrayOf(0.26f, 0.76f, 0.30f, 0.30f, 13.3f, 9.6f, 4.4f),
    floatArrayOf(0.50f, 0.50f, 0.36f, 0.34f, 10.4f, 7.9f, 5.6f),
)

private class Pool(var r: Float, var g: Float, var b: Float, var share: Float)

private fun poolsOf(mesh: List<MeshColor>): List<Pool> {
    val m = mesh.ifEmpty { MeshFallback }
    return List(POOLS) { i ->
        val c = m[i % m.size]
        Pool(c.color.red * 255f, c.color.green * 255f, c.color.blue * 255f, if (i < m.size) c.share else c.share * 0.7f)
    }
}

private class Room {
    val bitmap: Bitmap = Bitmap.createBitmap(MW, MH, Bitmap.Config.ARGB_8888)
    val image = bitmap.asImageBitmap()
    private val canvas = android.graphics.Canvas(bitmap)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val gradColors = IntArray(4)
    private val gradStops = floatArrayOf(0f, 0.35f, 0.68f, 1f)
    private val span = hypot(MW.toFloat(), MH.toFloat())
    var current: List<Pool>? = null
    var clock = (Math.random() * 60).toFloat()

    /** Glides each pool toward [target]; true while still settling. */
    fun ease(target: List<Pool>, dt: Float): Boolean {
        val cur = current ?: target.map { Pool(it.r, it.g, it.b, it.share) }.also { current = it; return false }
        val k = 1f - exp(-dt / EASE_TAU)
        var settling = false
        cur.forEachIndexed { i, p ->
            val q = target[i]
            p.r += (q.r - p.r) * k; p.g += (q.g - p.g) * k; p.b += (q.b - p.b) * k
            p.share += (q.share - p.share) * k
            if (kotlin.math.abs(q.r - p.r) + kotlin.math.abs(q.g - p.g) + kotlin.math.abs(q.b - p.b) > 1.5f ||
                kotlin.math.abs(q.share - p.share) > 0.004f
            ) settling = true
        }
        return settling
    }

    private fun argb(p: Pool, a: Float) =
        android.graphics.Color.argb((a * 255).roundToInt().coerceIn(0, 255), p.r.roundToInt().coerceIn(0, 255),
            p.g.roundToInt().coerceIn(0, 255), p.b.roundToInt().coerceIn(0, 255))

    fun draw() {
        val pools = current ?: return
        val t = clock
        canvas.drawColor(argb(pools[0], 1f))
        pools.forEachIndexed { i, p ->
            val path = Paths[i]
            val cx = (path[0] + path[2] * sin(t * 2f * PI.toFloat() / path[4] + path[6])) * MW
            val cy = (path[1] + path[3] * cos(t * 2f * PI.toFloat() / path[5] + path[6] * 1.3f)) * MH
            // pools breathe a little as they travel
            val breathe = 1f + 0.14f * sin(t * 2f * PI.toFloat() / (path[4] * 0.7f) + path[6])
            // size and strength follow the colour's share of the sleeve
            val radius = ((0.2f + 0.5f * sqrt(p.share)) * span * breathe).coerceAtLeast(1f)
            val peak = 0.6f + 0.35f * min(1f, p.share / 0.2f)
            gradColors[0] = argb(p, peak)
            gradColors[1] = argb(p, peak * 0.82f)
            gradColors[2] = argb(p, peak * 0.32f)
            gradColors[3] = argb(p, 0f)
            paint.shader = RadialGradient(
                cx, cy, radius,
                gradColors,
                gradStops,
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, MW.toFloat(), MH.toFloat(), paint)
        }
        paint.shader = null
    }
}

/**
 * The desktop app's room: one soft pool of light per colour of the cover, each on its own looping
 * path over a floor of the main colour, drawn into a tiny bitmap and stretched to fill. No shape of
 * the artwork survives, unlike a blurred cover. [moving] freezes the clock (paused music) so the
 * field picks up where it stopped; a new palette is eased into over about a second.
 */
@Composable
fun MeshBackdrop(
    mesh: List<MeshColor>,
    moving: Boolean,
    modifier: Modifier = Modifier,
) {
    val room = remember { Room() }
    val target = remember(mesh) { poolsOf(mesh) }
    // "Remove animations" holds the room still (WCAG 2.3.3), like reduced motion on desktop.
    val context = androidx.compose.ui.platform.LocalContext.current
    val animationsOn = remember(context) {
        runCatching {
            android.provider.Settings.Global.getFloat(
                context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f,
            ) != 0f
        }.getOrDefault(true)
    }
    @Suppress("NAME_SHADOWING") val moving = moving && animationsOn
    val currentTarget by rememberUpdatedState(target)
    var frame by remember { mutableIntStateOf(0) }

    LaunchedEffect(moving, target) {
        var lastDrawNs = 0L
        var settling = true
        while (isActive) {
            val now = withFrameNanos { it }
            val minInterval = if (settling) MESH_SETTLE_INTERVAL_NS else MESH_DRIFT_INTERVAL_NS
            if (lastDrawNs != 0L && (now - lastDrawNs) < minInterval) {
                continue
            }
            val dt = if (lastDrawNs == 0L) 0f else min(0.15f, (now - lastDrawNs) / 1e9f)
            lastDrawNs = now
            if (moving) room.clock += dt * SPEED
            settling = room.ease(currentTarget, dt)
            room.draw()
            frame++
            if (!moving && !settling && dt > 0f) break
        }
    }

    Canvas(modifier.fillMaxSize()) {
        @Suppress("UNUSED_EXPRESSION") frame
        // Drawn slightly oversize so the stretched edge never shows a darker rim.
        val pad = size.width * 0.04f
        drawImage(
            image = room.image,
            dstOffset = androidx.compose.ui.unit.IntOffset((-pad).roundToInt(), (-pad).roundToInt()),
            dstSize = IntSize((size.width + pad * 2).roundToInt(), (size.height + pad * 2).roundToInt()),
            filterQuality = FilterQuality.Low,
        )
    }
}
