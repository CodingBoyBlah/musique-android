package app.musique.data.remote

import android.util.Log
import app.musique.core.model.LyricLine
import app.musique.core.model.LyricWord
import app.musique.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.roundToLong

private const val TAG = "DesktopLyrics"

/** Same browser-ish agent the desktop app sends; several of these 403 a default agent. */
private const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

/** desktop `DUR_TOL_MS`: tight enough to pin the right master, loose enough for whole-second rounding. */
private const val DUR_TOL_MS = 1500L

/**
 * The word-level lyric providers of the desktop app (src-tauri/src/lyrics/providers), ported
 * one-to-one so the phone finds the same lyrics the desktop does:
 *
 * - [appleMusic]: Apple Music TTML through lyrics-api.binimum.org, by ISRC first (exact master),
 *   then title/artist/album/duration search, always preferring word timing (applemusic.rs).
 * - [musixmatch]: one `macro.subtitles.get` call for richsync (word), subtitles (line) and plain,
 *   verified by ISRC or title + duration (musixmatch.rs).
 * - [netease]: NetEase search + `song/lyric/v1` with YRC word timing, falling back to klyric/lrc
 *   (netease.rs).
 *
 * Every provider is best effort: any failure, mismatch or empty body is an empty list, never an
 * error, so one dead source never blocks the rest.
 */
@Singleton
class DesktopLyricsProviders @Inject constructor() {
    private val client = OkHttpClient.Builder()
        .callTimeout(7, TimeUnit.SECONDS)
        .build()

    // ------------------------------------------------------------------ Apple Music (binimum)

    suspend fun appleMusic(track: Track): List<LyricLine> = withContext(Dispatchers.IO) {
        val isrc = track.isrc?.trim()?.takeIf { it.isNotEmpty() }
        if (isrc != null) {
            val hits = appleQuery(mapOf("isrc" to isrc)).toMutableList()
            while (true) {
                val hit = hits.filter { it.lyricsUrl.isNotEmpty() }
                    .maxByOrNull { (if (it.word) 2 else 0) + (if (it.id.isNotEmpty()) 1 else 0) } ?: break
                hits.remove(hit)
                appleDocument(hit)?.let { return@withContext it }
            }
        }
        // A stale ISRC document must not prevent a metadata lookup from succeeding.
        val title = cleanName(track.name).ifEmpty { track.name }
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        if (title.isBlank()) return@withContext emptyList()
        val album = track.album?.name?.trim().orEmpty()
        val albums = if (album.isEmpty()) listOf("") else listOf(album, "")
        val durationSec = (track.duration + 500) / 1000
        for (duration in listOf(durationSec, 0L)) {
            for (al in albums) {
                val params = buildMap {
                    put("track", title)
                    if (artist.isNotBlank()) put("artist", artist)
                    if (al.isNotBlank()) put("album", al)
                    if (duration > 0) put("duration", duration.toString())
                }
                val hits = appleQuery(params).toMutableList()
                while (true) {
                    val hit = pickAppleSearch(hits, track) ?: break
                    hits.remove(hit)
                    appleDocument(hit)?.let { return@withContext it }
                }
            }
            if (durationSec <= 0) break
        }
        emptyList()
    }

    private data class AppleHit(
        val id: String,
        val trackName: String,
        val artistName: String,
        val durationSec: Double,
        val word: Boolean,
        val lyricsUrl: String,
    )

    private fun appleQuery(params: Map<String, String>): List<AppleHit> {
        val url = "https://lyrics-api.binimum.org/".toHttpUrl().newBuilder()
            .apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }
            .build().toString()
        val body = get(url) ?: return emptyList()
        val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: return emptyList()
        return (0 until results.length()).mapNotNull { i ->
            val o = results.optJSONObject(i) ?: return@mapNotNull null
            AppleHit(
                id = o.optString("id"),
                trackName = o.optString("trackName").ifEmpty { o.optString("track_name") },
                artistName = o.optString("artistName").ifEmpty { o.optString("artist_name") },
                durationSec = o.optDouble("duration", 0.0),
                word = o.optString("timingType").ifEmpty { o.optString("timing_type") }.equals("word", true),
                lyricsUrl = o.optString("lyricsUrl").ifEmpty { o.optString("lyrics_url") },
            )
        }
    }

    private fun pickAppleSearch(hits: List<AppleHit>, track: Track): AppleHit? {
        val clean = cleanName(track.name)
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        return hits.filter { h ->
            h.lyricsUrl.isNotEmpty() &&
                durationOk((h.durationSec * 1000).roundToLong(), track.duration) &&
                (textMatches(h.trackName, track.name) || textMatches(h.trackName, clean)) &&
                textMatches(h.artistName, artist)
        }.maxWithOrNull(compareBy<AppleHit> { it.word }.thenBy { -abs((it.durationSec * 1000).roundToLong() - track.duration) })
    }

    /** Apple's own TTML. Its `lyricOffset` is spatial-audio metadata, not a sync fix: ignored. */
    private fun appleDocument(hit: AppleHit): List<LyricLine>? {
        val body = get(hit.lyricsUrl) ?: return null
        return TtmlParser.parse(body).takeIf { lines -> lines.any { it.synced } }
    }

    // ------------------------------------------------------------------ Musixmatch

    private val mxmLock = Mutex()
    private var mxmToken: Pair<String, Long>? = null

    private suspend fun mxmToken(): String? = mxmLock.withLock {
        mxmToken?.let { (tok, at) -> if (System.currentTimeMillis() - at < 600_000L) return@withLock tok }
        val url = "https://apic-desktop.musixmatch.com/ws/1.1/token.get".toHttpUrl().newBuilder()
            .addQueryParameter("app_id", "web-desktop-app-v1.0")
            .addQueryParameter("format", "json")
            .build().toString()
        val body = get(url) ?: return@withLock null
        val tok = runCatching {
            JSONObject(body).getJSONObject("message").getJSONObject("body").optString("user_token")
        }.getOrNull().orEmpty()
        val usable = tok.isNotEmpty() && !tok.startsWith("Upgrade") && tok.any { it != '0' }
        mxmToken = if (usable) tok to System.currentTimeMillis() else null
        if (usable) tok else null
    }

    suspend fun musixmatch(track: Track): List<LyricLine> = withContext(Dispatchers.IO) {
        val token = mxmToken() ?: return@withContext emptyList()
        val isrc = track.isrc?.trim()?.takeIf { it.isNotEmpty() }
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        val url = "https://apic-desktop.musixmatch.com/ws/1.1/macro.subtitles.get".toHttpUrl().newBuilder()
            .addQueryParameter("format", "json")
            .addQueryParameter("namespace", "lyrics_richsynced")
            .addQueryParameter("subtitle_format", "mxm")
            .addQueryParameter("app_id", "web-desktop-app-v1.0")
            .addQueryParameter("usertoken", token)
            .addQueryParameter("q_track", cleanName(track.name))
            .addQueryParameter("q_artist", artist)
            .addQueryParameter("q_duration", ((track.duration + 500) / 1000).toString())
            .apply { if (isrc != null) addQueryParameter("track_isrc", isrc) }
            .build().toString()
        val body = get(url) ?: return@withContext emptyList()
        val calls = runCatching {
            JSONObject(body).getJSONObject("message").getJSONObject("body").getJSONObject("macro_calls")
        }.getOrNull() ?: return@withContext emptyList()
        fun callBody(name: String) = calls.optJSONObject(name)?.optJSONObject("message")?.opt("body") as? JSONObject

        val matcher = callBody("matcher.track.get")?.optJSONObject("track")
        val subtitle = callBody("track.subtitles.get")?.optJSONArray("subtitle_list")
            ?.optJSONObject(0)?.optJSONObject("subtitle")
        val altLenSec = subtitle?.optString("subtitle_length")?.toDoubleOrNull()?.toLong() ?: 0L
        if (matcher != null && !mxmVerify(matcher, track, isrc, altLenSec)) return@withContext emptyList()

        val rich = callBody("track.richsync.get")?.optJSONObject("richsync")?.optString("richsync_body")
            ?.takeIf { it.isNotBlank() }?.let(::parseRichsync).orEmpty()
        if (rich.isNotEmpty()) return@withContext rich
        if (matcher == null) return@withContext emptyList()
        subtitle?.optString("subtitle_body")?.takeIf { it.isNotBlank() }
            ?.let { LrcParser.parseSynced(it) }.orEmpty()
    }

    private fun mxmVerify(m: JSONObject, track: Track, sentIsrc: String?, altLenSec: Long): Boolean {
        if (sentIsrc != null) {
            val got = buildList {
                m.optString("track_isrc").trim().takeIf { it.isNotEmpty() }?.let(::add)
                m.optJSONArray("track_isrc_list")?.let { list ->
                    for (i in 0 until list.length()) {
                        val item = list.opt(i)
                        val s = (item as? String) ?: (item as? JSONObject)?.optString("track_isrc").orEmpty()
                        if (s.isNotBlank()) add(s.trim())
                    }
                }
            }
            if (got.isNotEmpty()) return got.any { it.equals(sentIsrc, ignoreCase = true) }
        }
        if (!textMatches(m.optString("track_name"), cleanName(track.name))) return false
        val len = m.optString("track_length").toDoubleOrNull()?.toLong()?.takeIf { it > 0 } ?: altLenSec
        if (len > 0) return durationOk(len * 1000, track.duration)
        return textMatches(m.optString("artist_name"), track.artists.firstOrNull()?.name.orEmpty())
    }

    // ------------------------------------------------------------------ NetEase

    suspend fun netease(track: Track): List<LyricLine> = withContext(Dispatchers.IO) {
        val clean = cleanName(track.name).ifEmpty { track.name }
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        val search = "https://music.163.com/api/search/get".toHttpUrl().newBuilder()
            .addQueryParameter("s", "$clean $artist")
            .addQueryParameter("type", "1")
            .addQueryParameter("limit", "10")
            .build().toString()
        val songs = runCatching {
            JSONObject(get(search, netease = true) ?: return@withContext emptyList())
                .getJSONObject("result").getJSONArray("songs")
        }.getOrNull() ?: return@withContext emptyList()
        var bestId: Long? = null
        var bestRank: Pair<Boolean, Long>? = null
        for (i in 0 until songs.length()) {
            val s = songs.optJSONObject(i) ?: continue
            val duration = s.optLong("duration")
            if (!durationOk(duration, track.duration) || !textMatches(s.optString("name"), clean)) continue
            val artists = s.optJSONArray("artists")
            val missed = (0 until (artists?.length() ?: 0)).none {
                textMatches(artists!!.optJSONObject(it)?.optString("name").orEmpty(), artist)
            }
            val rank = missed to abs(duration - track.duration)
            if (bestRank == null || compareValuesBy(rank, bestRank, { it.first }, { it.second }) < 0) {
                bestRank = rank
                bestId = s.optLong("id")
            }
        }
        val id = bestId ?: return@withContext emptyList()
        val lyricUrl = "https://interface3.music.163.com/api/song/lyric/v1".toHttpUrl().newBuilder()
            .addQueryParameter("id", id.toString())
            .apply { listOf("cp" to "false", "lv" to "1", "kv" to "1", "tv" to "1", "yv" to "1", "ytv" to "1", "yrc" to "1", "rv" to "1").forEach { (k, v) -> addQueryParameter(k, v) } }
            .build().toString()
        val resp = runCatching { JSONObject(get(lyricUrl, netease = true) ?: return@withContext emptyList()) }
            .getOrNull() ?: return@withContext emptyList()
        fun body(key: String) = resp.optJSONObject(key)?.optString("lyric").orEmpty()
        parseYrc(body("yrc")).ifEmpty {
            val k = body("klyric")
            parseYrc(k).ifEmpty { if (k.isNotBlank()) LrcParser.parseSynced(k) else emptyList() }
        }.ifEmpty { LrcParser.parseSynced(body("lrc")) }
    }

    // ------------------------------------------------------------------ parsers (desktop parse.rs)

    /** Musixmatch richsync: `[{ts, te, x, l:[{c, o}]}]`, word end = next word's onset or line end. */
    private fun parseRichsync(raw: String): List<LyricLine> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<LyricLine>()
        for (i in 0 until arr.length()) {
            val line = arr.optJSONObject(i) ?: continue
            val ts = line.optDouble("ts", 0.0)
            val te = line.optDouble("te", ts)
            val chunks = line.optJSONArray("l") ?: continue
            val words = mutableListOf<LyricWord>()
            for (j in 0 until chunks.length()) {
                val ch = chunks.optJSONObject(j) ?: continue
                val c = ch.optString("c")
                if (c.isEmpty()) continue
                val o = ch.optDouble("o", 0.0)
                val nextO = chunks.optJSONObject(j + 1)?.optDouble("o", Double.NaN)?.takeIf { !it.isNaN() }
                val start = ((ts + o) * 1000).roundToLong()
                val end = ((nextO?.let { ts + it } ?: te) * 1000).roundToLong()
                words += LyricWord(start, maxOf(end, start), c)
            }
            if (words.isEmpty()) continue
            val text = line.optString("x").trim().ifEmpty { words.joinToString("") { it.text }.trim() }
            out += LyricLine(timestampMs = (ts * 1000).roundToLong(), text = text, endMs = (te * 1000).roundToLong(), words = words)
        }
        return out.sortedBy { it.timestampMs }
    }

    /** NetEase YRC: `[start,dur](start,dur,0)word(start,dur,0)word…` per line. */
    private fun parseYrc(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<LyricLine>()
        for (rawLine in raw.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("{")) continue
            var rest = line
            var lineStart: Long? = null
            var lineDur: Long? = null
            if (rest.startsWith("[")) {
                val end = rest.indexOf(']')
                if (end > 0) {
                    val parts = rest.substring(1, end).split(',')
                    lineStart = parts.getOrNull(0)?.trim()?.toLongOrNull()
                    lineDur = parts.getOrNull(1)?.trim()?.toLongOrNull()
                    rest = rest.substring(end + 1)
                }
            }
            val words = mutableListOf<LyricWord>()
            while (true) {
                val open = rest.indexOf('(')
                if (open < 0) break
                val close = rest.indexOf(')', open)
                if (close < 0) break
                val meta = rest.substring(open + 1, close).split(',')
                val start = meta.getOrNull(0)?.trim()?.toLongOrNull()
                val dur = meta.getOrNull(1)?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0
                val after = rest.substring(close + 1)
                val textEnd = after.indexOf('(').let { if (it < 0) after.length else it }
                val word = after.substring(0, textEnd).replace(' ', ' ').replace(' ', ' ').replace("﻿", "")
                if (start != null && word.isNotEmpty()) words += LyricWord(start, start + dur, word)
                rest = after.substring(textEnd)
            }
            if (words.isEmpty()) continue
            val text = words.joinToString("") { it.text }.trim()
            if (text.isEmpty()) continue
            val start = lineStart ?: words.first().startMs
            out += LyricLine(
                timestampMs = start,
                text = text,
                endMs = lineDur?.let { start + it } ?: words.last().endMs,
                words = words,
            )
        }
        return out.sortedBy { it.timestampMs }
    }

    // ------------------------------------------------------------------ shared

    private fun get(url: String, netease: Boolean = false): String? = try {
        val request = Request.Builder().url(url).header("User-Agent", UA).apply {
            if (netease) {
                header("Referer", "https://music.163.com")
                header("Cookie", "os=pc; appver=8.9.70")
            }
        }.build()
        client.newCall(request).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.d(TAG, "lyrics request failed: ${e.message}")
        null
    }

    private fun durationOk(candMs: Long, wantMs: Long) = candMs > 0 && abs(candMs - wantMs) <= DUR_TOL_MS

    private fun cleanName(name: String) = WordLyricsClient.cleanTitle(name)

    private fun textMatches(a: String, b: String) = WordLyricsClient.textMatches(a, b)
}
