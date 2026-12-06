package app.musique.core.jam

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Turns whatever someone shares for a Jam (link, short link, QR code) into its join token. */
object JamLinks {
    private val socialSession = Regex("""socialsession(?:/|:|%2F|%3A)+([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
    private val shortLink = Regex("""^(?:https?://)?(?:[a-z0-9-]+\.)?(?:spotify\.link|spotify\.app\.link)/\S+""", RegexOption.IGNORE_CASE)
    private val bareToken = Regex("""^[A-Za-z0-9_-]{8,}$""")

    /**
     * The token in an open.spotify.com/(intl-xx/)socialsession/<token> link, a
     * spotify:socialsession:<token> URI, or a bare token. Short links need [resolve].
     */
    fun tokenIn(text: String): String? {
        val trimmed = text.trim()
        socialSession.find(trimmed)?.let { return it.groupValues[1] }
        return trimmed.takeIf { bareToken.matches(it) && !it.startsWith("http") }
    }

    fun isShortLink(text: String): Boolean = shortLink.containsMatchIn(text.trim())

    /** Like [tokenIn], following spotify.link short links over the network. Null if not a Jam. */
    suspend fun resolve(text: String): String? {
        tokenIn(text)?.let { return it }
        val trimmed = text.trim()
        if (!isShortLink(trimmed)) return null
        val url = if (trimmed.startsWith("http")) trimmed else "https://$trimmed"
        return withContext(Dispatchers.IO) {
            try {
                JamNative.extractToken(url)?.takeIf { it.isNotBlank() }
            } catch (_: Throwable) {
                null
            }
        }
    }

    /** The text of the QR code in [bitmap], or null when there is none. Runs off the main thread. */
    suspend fun decodeQr(bitmap: Bitmap): String? = withContext(Dispatchers.Default) {
        val scaled = bitmap.downscaled(1600)
        val pixels = IntArray(scaled.width * scaled.height)
        scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
        val source = RGBLuminanceSource(scaled.width, scaled.height, pixels)
        val hints = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        )
        val reader = MultiFormatReader().apply { setHints(hints) }
        listOf(source, source.invert()).firstNotNullOfOrNull { candidate ->
            try {
                reader.decodeWithState(BinaryBitmap(HybridBinarizer(candidate))).text
            } catch (_: NotFoundException) {
                null
            } catch (_: Exception) {
                null
            } finally {
                reader.reset()
            }
        }
    }

    private fun Bitmap.downscaled(max: Int): Bitmap {
        val longest = maxOf(width, height)
        if (longest <= max) return this
        val scale = max.toFloat() / longest
        return Bitmap.createScaledBitmap(this, (width * scale).toInt(), (height * scale).toInt(), true)
    }
}
