package app.musique.data.repository

import app.musique.core.SpClient
import app.musique.core.model.LyricLine
import app.musique.core.model.LyricWord
import app.musique.core.model.LyricsResponse
import app.musique.core.model.RawLyricSyllable
import app.musique.core.model.Track
import app.musique.data.remote.LrcLibClient
import app.musique.data.remote.WordLyricsClient
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import javax.inject.Inject

private const val DEFAULT_SYLLABLE_DURATION_MS = 400L

class PlayerRepository @Inject constructor(
    private val spClient: SpClient,
    private val json: Json,
    private val settingsRepository: SettingsRepository,
    private val lrcLibClient: LrcLibClient,
    private val wordLyricsClient: WordLyricsClient,
    private val desktopLyrics: app.musique.data.remote.DesktopLyricsProviders,
) {
    /**
     * The desktop app's provider set and preference (see the comment inside). All sources race,
     * so the common case costs one round trip.
     */
    suspend fun getLyrics(track: Track?, timeoutMs: Long = 2000L): List<LyricLine> = coroutineScope {
        if (track == null) return@coroutineScope emptyList()
        // Every source races; the answer is picked in the desktop app's order (src-tauri lyrics/mod.rs):
        // Apple Music's own word-timed document (binimum by ISRC, then BetterLyrics), then the
        // word-timing donors (AMLL hand-aligned by Spotify id, Musixmatch richsync, NetEase YRC;
        // NetEase first for CJK titles), then line-synced Apple / Spotify / Musixmatch / NetEase,
        // then LRCLIB as the safety net.
        val apple = async { desktopLyrics.appleMusic(track) }
        val better = async { wordLyricsClient.betterLyrics(track) }
        val amll = async { wordLyricsClient.amll(track) }
        val musixmatch = async { desktopLyrics.musixmatch(track) }
        val netease = async { desktopLyrics.netease(track) }
        val spotify = async { getSpotifyLyrics(track, timeoutMs) }
        val all = listOf(apple, better, amll, musixmatch, netease, spotify)

        fun List<LyricLine>.synced() = isNotEmpty() && any { it.synced }
        fun List<LyricLine>.wordLevel() = synced() && count { !it.words.isNullOrEmpty() } * 2 >= count { it.synced }

        val cjk = (track.name + track.artists.joinToString { it.name }).any { c ->
            c.code in 0x3040..0x30FF || c.code in 0x4E00..0x9FFF || c.code in 0xAC00..0xD7AF || c.code in 0x3400..0x4DBF
        }
        val donors = if (cjk) listOf(amll, netease, musixmatch) else listOf(amll, musixmatch, netease)
        for (source in listOf(apple, better) + donors) {
            val lines = source.await()
            if (lines.wordLevel()) {
                all.forEach { if (it !== source) it.cancel() }
                return@coroutineScope lines
            }
        }
        for (source in listOf(apple, better, spotify, musixmatch, netease)) {
            val lines = source.await()
            if (lines.synced()) return@coroutineScope lines
        }
        val spotifyLines = spotify.await()
        if (!settingsRepository.lyricsFallbackEnabled.first()) return@coroutineScope spotifyLines

        val fallback = lrcLibClient.getLyrics(track)
        if (fallback.isNotEmpty()) fallback else spotifyLines
    }

    private suspend fun getSpotifyLyrics(track: Track?, timeoutMs: Long): List<LyricLine> =
        withContext(Dispatchers.IO) {
            val id = track?.id ?: return@withContext emptyList()

            val raw: String = try {
                withTimeout(timeoutMs) {
                    spClient.getLyrics(id) ?: ""
                }
            } catch (e: Exception) {
                e.printStackTrace()
                return@withContext emptyList()
            }

            return@withContext parseSpotifyLyricsResponse(raw, json)
        }
}

internal fun parseSpotifyLyricsResponse(raw: String, json: Json): List<LyricLine> {
    if (raw.isBlank()) return emptyList()
    return try {
        val response: LyricsResponse = json.decodeFromString(raw)
        val unsynced = response.lyrics.syncType.equals("UNSYNCED", ignoreCase = true)
        if (unsynced) {
            response.lyrics.lines
                .filter { it.words.isNotBlank() }
                .map {
                    LyricLine(
                        timestampMs = -1L,
                        text = it.words,
                        synced = false,
                    )
                }
        } else {
            val parsed = response.lyrics.lines.mapNotNull { line ->
                val startMs = line.startTimeMs.toLongOrNull() ?: return@mapNotNull null
                val endMs = line.endTimeMs?.toLongOrNull()?.takeIf { it > startMs }
                val words = parseSpotifySyllables(line.words, line.syllables, endMs)
                LyricLine(
                    timestampMs = startMs,
                    text = line.words,
                    endMs = endMs,
                    words = words,
                    synced = true,
                )
            }
            if (parsed.any { it.text.isNotBlank() }) parsed else emptyList()
        }
    } catch (e: Exception) {
        e.printStackTrace()
        emptyList()
    }
}

private fun parseSpotifySyllables(
    text: String,
    syllables: List<RawLyricSyllable>?,
    lineEndMs: Long?,
): List<LyricWord>? {
    if (syllables.isNullOrEmpty() || text.isEmpty()) return null
    val out = ArrayList<LyricWord>(syllables.size)
    var cursor = 0
    for (i in syllables.indices) {
        if (cursor >= text.length) break
        val syllable = syllables[i]
        val start = syllable.startTimeMs.toLongOrNull() ?: return null
        val count = syllable.numChars.coerceAtLeast(0)
        val endCursor = (cursor + count).coerceAtMost(text.length)
        val slice = text.substring(cursor, endCursor)
        cursor = endCursor
        val nextStart = syllables.getOrNull(i + 1)?.startTimeMs?.toLongOrNull()
        val end = when {
            nextStart != null && nextStart >= start -> nextStart
            lineEndMs != null && lineEndMs >= start -> lineEndMs
            else -> start + DEFAULT_SYLLABLE_DURATION_MS
        }
        if (slice.isNotEmpty()) {
            out += LyricWord(startMs = start, endMs = end, text = slice)
        }
    }
    if (cursor < text.length && out.isNotEmpty()) {
        val last = out.last()
        out[out.lastIndex] = last.copy(text = last.text + text.substring(cursor))
    }
    return out.takeIf { it.isNotEmpty() }
}
