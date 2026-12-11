package app.musique.core

import android.net.Uri
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** Resolves `spotify.link` short links (Branch) to the open.spotify.com page they point at. */
object SpotifyLinkResolver {
    private val ogUrl = Regex("""<meta[^>]+property=["']og:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ogUrlReversed = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:url["']""", RegexOption.IGNORE_CASE)
    private val blendIgnoredSegments = setOf("blend", "invitation", "invite", "join", "taste-match")

    /** Blocking; returns null when the link doesn't lead to open.spotify.com. */
    fun resolve(link: String): String? = runCatching {
        val connection = (URL(link).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36")
        }
        try {
            val finalUrl = connection.url.toString()
            val html = connection.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(256 * 1024)
                val read = reader.read(buffer)
                if (read > 0) String(buffer, 0, read) else ""
            }
            val target = finalUrl.takeIf { URI(it).host.equals("open.spotify.com", ignoreCase = true) }
                ?: ogUrl.find(html)?.groupValues?.get(1)
                ?: ogUrlReversed.find(html)?.groupValues?.get(1)
                ?: finalUrl
            target.replace("&amp;", "&").takeIf { URI(it).host.equals("open.spotify.com", ignoreCase = true) }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    /** Path segments of an `open.spotify.com` URI with any leading `intl-xx` locale segment removed. */
    fun openSpotifySegments(uri: Uri): List<String> = openSpotifySegments(uri.toString())

    internal fun openSpotifySegments(raw: String): List<String> {
        val path = runCatching { URI(raw.trim()).path }.getOrNull().orEmpty()
        val segments = path.split('/').filter { it.isNotBlank() }
        return if (segments.firstOrNull()?.startsWith("intl-", ignoreCase = true) == true) {
            segments.drop(1)
        } else {
            segments
        }
    }

    /** True when [uri] points at a Blend page or Blend invitation (`spotify:blend...`, `spotify://blend...`, or `open.spotify.com/.../blend...`). */
    fun isBlendLink(uri: Uri): Boolean = isBlendLink(uri.toString())

    fun isBlendLink(raw: String): Boolean {
        val parsed = runCatching { URI(raw.trim()) }.getOrNull() ?: return false
        return when {
            parsed.scheme.equals("spotify", ignoreCase = true) && parsed.host == null -> {
                parsed.rawSchemeSpecificPart?.substringBefore('?')?.split(':')?.firstOrNull()
                    ?.equals("blend", ignoreCase = true) == true
            }
            parsed.scheme.equals("spotify", ignoreCase = true) -> {
                parsed.host.equals("blend", ignoreCase = true)
            }
            parsed.host.equals("open.spotify.com", ignoreCase = true) -> {
                openSpotifySegments(raw).firstOrNull()?.equals("blend", ignoreCase = true) == true
            }
            else -> false
        }
    }

    /** The invite id in a Blend link (`open.spotify.com/(intl-xx/)blend/.../<id>` or `spotify:blend:...`), if present. */
    fun blendInvitationId(uri: Uri): String? = blendInvitationId(uri.toString())

    /** Parses a raw URL/URI string for a Blend invitation id without requiring Android Intent wiring. */
    fun blendInvitationId(raw: String): String? {
        val parsed = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        if (!isBlendLink(raw)) return null
        if (parsed.scheme.equals("spotify", ignoreCase = true) && parsed.host == null) {
            val ssp = parsed.rawSchemeSpecificPart.orEmpty()
            val pathPart = ssp.substringBefore('?')
            val id = pathPart.split(':')
                .drop(1)
                .lastOrNull { it.isNotBlank() && it.lowercase() !in blendIgnoredSegments }
            if (!id.isNullOrBlank()) return id
            return queryParam(ssp.substringAfter('?', ""), "invitation_id")
                ?: queryParam(ssp.substringAfter('?', ""), "invitationId")
        }
        val segments = if (parsed.scheme.equals("spotify", ignoreCase = true)) {
            parsed.path.orEmpty().split('/').filter { it.isNotBlank() }
        } else {
            openSpotifySegments(raw).drop(1)
        }
        return segments.lastOrNull { it.lowercase() !in blendIgnoredSegments }
            ?: queryParam(parsed.rawQuery.orEmpty(), "invitation_id")
            ?: queryParam(parsed.rawQuery.orEmpty(), "invitationId")
    }

    private fun queryParam(rawQuery: String, key: String): String? {
        if (rawQuery.isBlank()) return null
        return rawQuery.split('&')
            .firstOrNull { it.substringBefore('=') == key }
            ?.substringAfter('=', "")
            ?.takeIf { it.isNotBlank() }
    }
}
