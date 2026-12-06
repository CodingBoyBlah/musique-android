package app.musique.ui.screens.library.playlist

import app.musique.core.PlaylistFormatInfo

/**
 * Spotify's personalised and editorial lists, recognised from the playlist4 `format` (Blend,
 * daylist) and otherwise from Spotify's own naming on lists Spotify owns.
 */
sealed interface SpecialPlaylist {
    data object Blend : SpecialPlaylist
    data object Daylist : SpecialPlaylist
    data class DailyMix(val number: Int) : SpecialPlaylist
    data object DiscoverWeekly : SpecialPlaylist
    data object ReleaseRadar : SpecialPlaylist
    data object OnRepeat : SpecialPlaylist
    data object RepeatRewind : SpecialPlaylist
    data class TopSongs(val year: Int) : SpecialPlaylist
    data class ThisIs(val artist: String) : SpecialPlaylist
    data object Radio : SpecialPlaylist

    /** Any other list Spotify generated for this account (`madeFor` or a personal format). */
    data object MadeForYou : SpecialPlaylist

    /** Editorial lists Spotify owns (Today's Top Hits, ...). */
    data object Editorial : SpecialPlaylist

    val isPersonal: Boolean
        get() = this !is ThisIs && this !is Editorial && this !is Radio

    companion object {
        private val dailyMix = Regex("""^Daily Mix (\d{1,2})$""", RegexOption.IGNORE_CASE)
        private val topSongs = Regex("""^Your Top Songs (\d{4})$""", RegexOption.IGNORE_CASE)
        private val thisIs = Regex("""^This Is (.+)$""")

        fun detect(info: PlaylistFormatInfo): SpecialPlaylist? {
            val format = info.format.lowercase()
            val name = info.name.trim()
            val spotifyOwned = info.owner.equals("spotify", ignoreCase = true)
            val madeFor = info.attributes.keys.any { it.startsWith("madeFor.") }

            if (info.isBlend) return Blend
            if (format == "daylist" || (spotifyOwned && name.startsWith("daylist", ignoreCase = true))) return Daylist
            if (!spotifyOwned && format.isEmpty()) return null

            dailyMix.find(name)?.let { return DailyMix(it.groupValues[1].toInt()) }
            topSongs.find(name)?.let { return TopSongs(it.groupValues[1].toInt()) }
            when {
                name.equals("Discover Weekly", true) -> return DiscoverWeekly
                name.equals("Release Radar", true) -> return ReleaseRadar
                name.equals("On Repeat", true) -> return OnRepeat
                name.equals("Repeat Rewind", true) -> return RepeatRewind
            }
            if (!spotifyOwned) return if (madeFor) MadeForYou else null
            thisIs.find(name)?.let { return ThisIs(it.groupValues[1]) }
            if (name.endsWith(" Radio", ignoreCase = true)) return Radio
            return if (madeFor || format.isNotEmpty()) MadeForYou else Editorial
        }
    }
}

/** daylist ships its refresh time as `expires` (epoch seconds or millis) in the list attributes. */
fun PlaylistFormatInfo.expiresAtMillis(): Long? {
    val raw = attributes["expires"] ?: attributes["expiry"] ?: return null
    val number = raw.trim().toLongOrNull() ?: return runCatching {
        java.time.Instant.parse(raw.trim()).toEpochMilli()
    }.getOrNull()
    return if (number < 100_000_000_000L) number * 1000 else number
}

/** Spotify's descriptions carry `<a href=spotify:...>` links and HTML entities. */
fun String.stripSpotifyHtml(): String =
    replace(Regex("<[^>]+>"), "")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .trim()
