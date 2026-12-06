package app.musique.core

import android.net.Uri
import java.net.HttpURLConnection
import java.net.URL

/** Resolves `spotify.link` short links (Branch) to the open.spotify.com page they point at. */
object SpotifyLinkResolver {
    private val ogUrl = Regex("""<meta[^>]+property=["']og:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ogUrlReversed = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:url["']""", RegexOption.IGNORE_CASE)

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
            val target = connection.url.toString().takeIf { Uri.parse(it).host == "open.spotify.com" }
                ?: ogUrl.find(html)?.groupValues?.get(1)
                ?: ogUrlReversed.find(html)?.groupValues?.get(1)
                ?: finalUrl
            target.replace("&amp;", "&").takeIf { Uri.parse(it).host == "open.spotify.com" }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    /** The invite id in a Blend link (`open.spotify.com/blend/.../<id>`), if it is one. */
    fun blendInvitationId(uri: Uri): String? {
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        if (segments.firstOrNull() != "blend") return null
        return segments.drop(1).lastOrNull { it !in setOf("invitation", "invite", "join", "taste-match") }
            ?: uri.getQueryParameter("invitation_id")
            ?: uri.getQueryParameter("invitationId")
    }
}
