package app.musique.core.catalog

import androidx.compose.runtime.Immutable
import app.musique.core.model.ReleaseDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/** Playback-authenticated catalogue reads (rust catalog.rs): Pathfinder pages and track credits. */
class CatalogNative @Inject constructor() {
    external fun query(operation: String, variablesJson: String): String?
    external fun credits(trackUri: String): String?
}

@Immutable
data class CatalogArtistRef(val uri: String, val name: String, val imageUrl: String? = null)

@Immutable
data class CatalogTrack(
    val uri: String,
    val name: String,
    val playcount: Long? = null,
    val durationMs: Long = 0,
    val explicit: Boolean = false,
    val artists: List<CatalogArtistRef> = emptyList(),
    val albumUri: String? = null,
    val albumName: String? = null,
    val coverUrl: String? = null,
    val discNumber: Int = 1,
    val trackNumber: Int = 0,
    val playable: Boolean = true,
)

@Immutable
data class CatalogRelease(
    val uri: String,
    val name: String,
    /** ALBUM, SINGLE, EP or COMPILATION as Spotify sends it. */
    val type: String? = null,
    val date: ReleaseDate? = null,
    val coverUrl: String? = null,
    val trackCount: Int? = null,
    val artists: List<CatalogArtistRef> = emptyList(),
)

@Immutable
data class CatalogCard(val uri: String, val name: String, val subtitle: String? = null, val imageUrl: String? = null)

@Immutable
data class ArtistPick(
    val item: CatalogCard,
    val comment: String? = null,
    val type: String? = null,
    val backgroundUrl: String? = null,
)

@Immutable
data class TopCity(val city: String, val country: String?, val listeners: Long?)

@Immutable
data class Concert(val uri: String?, val title: String, val isoDate: String?, val venue: String?, val city: String?)

@Immutable
data class ExternalLink(val name: String, val url: String)

@Immutable
data class ReleaseShelf(val totalCount: Int = 0, val items: List<CatalogRelease> = emptyList())

@Immutable
data class ArtistOverview(
    val uri: String,
    val name: String,
    val verified: Boolean = false,
    val saved: Boolean? = null,
    val monthlyListeners: Long? = null,
    val followers: Long? = null,
    val worldRank: Long? = null,
    val headerImageUrl: String? = null,
    val avatarUrl: String? = null,
    val biography: String? = null,
    val gallery: List<String> = emptyList(),
    val externalLinks: List<ExternalLink> = emptyList(),
    val topCities: List<TopCity> = emptyList(),
    val topTracks: List<CatalogTrack> = emptyList(),
    val pick: ArtistPick? = null,
    val latestRelease: CatalogRelease? = null,
    val popularReleases: ReleaseShelf = ReleaseShelf(),
    val albums: ReleaseShelf = ReleaseShelf(),
    val singles: ReleaseShelf = ReleaseShelf(),
    val compilations: ReleaseShelf = ReleaseShelf(),
    val featuring: List<CatalogCard> = emptyList(),
    val discoveredOn: List<CatalogCard> = emptyList(),
    val playlists: List<CatalogCard> = emptyList(),
    val appearsOn: List<CatalogRelease> = emptyList(),
    val related: List<CatalogArtistRef> = emptyList(),
    val concerts: List<Concert> = emptyList(),
)

@Immutable
data class Copyright(val text: String, val type: String?)

@Immutable
data class AlbumPage(
    val uri: String,
    val name: String,
    val type: String? = null,
    val artists: List<CatalogArtistRef> = emptyList(),
    val coverUrl: String? = null,
    val date: ReleaseDate? = null,
    val label: String? = null,
    val copyrights: List<Copyright> = emptyList(),
    val tracks: List<CatalogTrack> = emptyList(),
    val totalTracks: Int = 0,
    val discCount: Int = 1,
    val moreByArtist: List<CatalogRelease> = emptyList(),
    val saved: Boolean? = null,
)

@Immutable
data class TrackPage(
    val uri: String,
    val name: String,
    val playcount: Long? = null,
    val durationMs: Long = 0,
    val explicit: Boolean = false,
    val artists: List<CatalogArtistRef> = emptyList(),
    val album: CatalogRelease? = null,
    val trackNumber: Int = 0,
    val discNumber: Int = 1,
)

@Immutable
data class CreditPerson(val name: String, val artistUri: String?, val imageUrl: String?, val roles: List<String>)

@Immutable
data class CreditSection(val title: String, val people: List<CreditPerson>)

@Immutable
data class TrackCredits(val trackName: String?, val sections: List<CreditSection>, val sources: List<String>)

enum class DiscographyFilter(val operation: String, val field: String) {
    All("queryArtistDiscographyAll", "all"),
    Albums("queryArtistDiscographyAlbums", "albums"),
    Singles("queryArtistDiscographySingles", "singles"),
    Compilations("queryArtistDiscographyCompilations", "compilations"),
}

/**
 * Artist, discography, album, track and credits pages from Spotify's own clients' APIs. Every
 * field is optional on the wire, so parsing never fails on a moved field: that row just hides.
 */
@Singleton
class CatalogClient @Inject constructor(private val native: CatalogNative, private val json: Json) {

    private suspend fun query(operation: String, variables: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val raw = requireNotNull(native.query(operation, variables.toString())) { "$operation returned nothing" }
        json.parseToJsonElement(raw) as JsonObject
    }

    suspend fun artistOverview(uri: String): ArtistOverview {
        val data = query("queryArtistOverview", buildJsonObject {
            put("uri", uri)
            put("locale", "")
            put("preReleaseV2", false)
            put("includeMusicVideoPreviews", false)
        })
        val artist = data.obj("artistUnion") ?: error("Spotify has no such artist")
        return parseArtistOverview(uri, artist)
    }

    /** One page of the artist's discography, newest first. */
    suspend fun discography(uri: String, filter: DiscographyFilter, offset: Int, limit: Int = 50): ReleaseShelf {
        val data = query(filter.operation, buildJsonObject {
            put("uri", uri)
            put("offset", offset)
            put("limit", limit)
            put("order", "DATE_DESC")
        })
        return data.obj("artistUnion")?.obj("discography")?.obj(filter.field)?.let(::releaseShelf) ?: ReleaseShelf()
    }

    /** How many releases each discography filter has, so empty filters can be hidden. */
    suspend fun discographyTotals(uri: String): Map<DiscographyFilter, Int> {
        val discography = query("queryArtistDiscographyOverview", buildJsonObject { put("uri", uri) })
            .path("artistUnion", "discography") ?: return emptyMap()
        return DiscographyFilter.entries.associateWith { discography.obj(it.field)?.int("totalCount") ?: 0 }
    }

    suspend fun appearsOn(uri: String): List<CatalogRelease> =
        query("queryArtistAppearsOn", buildJsonObject { put("uri", uri) })
            .path("artistUnion", "relatedContent", "appearsOn")?.let(::releaseShelf)?.items.orEmpty()

    suspend fun related(uri: String): List<CatalogArtistRef> =
        query("queryArtistRelated", buildJsonObject { put("uri", uri) })
            .path("artistUnion", "relatedContent", "relatedArtists")?.arr("items")
            ?.mapNotNull { artistRef(it as? JsonObject) }.orEmpty()

    suspend fun featuring(uri: String): List<CatalogCard> =
        query("queryArtistFeaturing", buildJsonObject { put("uri", uri) })
            .path("artistUnion", "relatedContent", "featuringV2")?.let(::cards).orEmpty()

    suspend fun discoveredOn(uri: String): List<CatalogCard> =
        query("queryArtistDiscoveredOn", buildJsonObject { put("uri", uri) })
            .path("artistUnion", "relatedContent", "discoveredOnV2")?.let(::cards).orEmpty()

    suspend fun playlists(uri: String): List<CatalogCard> =
        query("queryArtistPlaylists", buildJsonObject { put("uri", uri) })
            .path("artistUnion", "profile", "playlistsV2")?.let(::cards).orEmpty()

    suspend fun album(uri: String): AlbumPage {
        val first = query("getAlbum", albumVariables(uri, 0))
        val album = first.obj("albumUnion") ?: error("Spotify has no such album")
        val page = parseAlbum(uri, album)
        // Long albums arrive 50 tracks at a time.
        val tracks = page.tracks.toMutableList()
        while (tracks.size < page.totalTracks) {
            val next = query("getAlbum", albumVariables(uri, tracks.size)).obj("albumUnion")
                ?.let { tracksOf(it) }.orEmpty()
            if (next.isEmpty()) break
            tracks += next
        }
        return page.copy(tracks = tracks)
    }

    suspend fun track(uri: String): TrackPage {
        val data = query("getTrack", buildJsonObject { put("uri", uri) })
        val track = data.obj("trackUnion") ?: error("Spotify has no such track")
        val album = track.obj("albumOfTrack")
        val artists = (track.path("firstArtist")?.arr("items").orEmpty() +
            track.path("otherArtists")?.arr("items").orEmpty() +
            track.path("artists")?.arr("items").orEmpty())
            .mapNotNull { artistRef(it as? JsonObject) }
            .distinctBy { it.uri }
        return TrackPage(
            uri = track.str("uri") ?: uri,
            name = track.str("name").orEmpty(),
            playcount = track.long("playcount"),
            durationMs = track.path("duration")?.long("totalMilliseconds") ?: 0,
            explicit = track.path("contentRating")?.str("label") == "EXPLICIT",
            artists = artists,
            album = album?.let(::release),
            trackNumber = track.int("trackNumber") ?: 0,
            discNumber = track.int("discNumber") ?: 1,
        )
    }

    /** "You might also like": albums Spotify recommends from one of the album's songs. */
    suspend fun similarAlbums(trackUri: String): List<CatalogRelease> =
        query("similarAlbumsBasedOnThisTrack", buildJsonObject {
            put("uri", trackUri)
            put("limit", 20)
            put("albumsOnly", true)
        }).obj("seoRecommendedTrackAlbum")?.arr("items")?.mapNotNull {
            (it as? JsonObject)?.let { item -> release(item.obj("data") ?: item) }
        }.orEmpty()

    suspend fun credits(trackUri: String): TrackCredits = withContext(Dispatchers.IO) {
        val raw = requireNotNull(native.credits(trackUri)) { "credits returned nothing" }
        parseCredits(json.parseToJsonElement(raw) as JsonObject)
    }

    private fun albumVariables(uri: String, offset: Int) = buildJsonObject {
        put("uri", uri)
        put("locale", "")
        put("offset", offset)
        put("limit", 50)
    }

    companion object {
        internal fun parseArtistOverview(uri: String, a: JsonObject): ArtistOverview {
            val profile = a.obj("profile")
            val stats = a.obj("stats")
            val discography = a.obj("discography")
            val related = a.obj("relatedContent")
            return ArtistOverview(
                uri = a.str("uri") ?: uri,
                name = profile?.str("name").orEmpty(),
                verified = a.path("onPlatformReputationTrait", "verification")?.bool("isVerified")
                    ?: profile?.bool("verified") ?: false,
                saved = a.bool("saved"),
                monthlyListeners = stats?.long("monthlyListeners"),
                followers = stats?.long("followers"),
                worldRank = stats?.long("worldRank")?.takeIf { it > 0 },
                headerImageUrl = a.path("headerImage", "data")?.let { bestImage(it, 4000) }
                    ?: a.path("visuals", "headerImage")?.let { bestImage(it, 4000) },
                avatarUrl = a.path("visuals", "avatarImage")?.let { bestImage(it, 640) },
                biography = profile?.path("biography")?.str("text")?.let(::stripHtml)?.takeIf { it.isNotBlank() },
                gallery = a.path("visuals", "gallery")?.arr("items")
                    ?.mapNotNull { (it as? JsonObject)?.let { image -> bestImage(image, 1200) } }.orEmpty(),
                externalLinks = profile?.path("externalLinks")?.arr("items")?.mapNotNull {
                    val link = it as? JsonObject ?: return@mapNotNull null
                    val url = link.str("url")?.takeIf { url -> url.startsWith("https://") } ?: return@mapNotNull null
                    ExternalLink(link.str("name") ?: url.substringAfter("://").substringBefore('/'), url)
                }.orEmpty(),
                topCities = stats?.path("topCities")?.arr("items")?.mapNotNull {
                    val city = it as? JsonObject ?: return@mapNotNull null
                    TopCity(
                        city = city.str("city") ?: return@mapNotNull null,
                        country = city.str("country"),
                        listeners = city.long("numberOfListeners"),
                    )
                }.orEmpty(),
                topTracks = discography?.path("topTracks")?.arr("items")?.mapNotNull {
                    (it as? JsonObject)?.obj("track")?.let(::track)
                }.orEmpty(),
                pick = profile?.obj("pinnedItem")?.let(::pick),
                latestRelease = discography?.obj("latest")?.let(::release),
                popularReleases = discography?.obj("popularReleasesAlbums")?.let(::releaseShelf) ?: ReleaseShelf(),
                albums = discography?.obj("albums")?.let(::releaseShelf) ?: ReleaseShelf(),
                singles = discography?.obj("singles")?.let(::releaseShelf) ?: ReleaseShelf(),
                compilations = discography?.obj("compilations")?.let(::releaseShelf) ?: ReleaseShelf(),
                featuring = related?.obj("featuringV2")?.let(::cards).orEmpty(),
                discoveredOn = related?.obj("discoveredOnV2")?.let(::cards).orEmpty(),
                playlists = profile?.obj("playlistsV2")?.let(::cards).orEmpty(),
                appearsOn = related?.obj("appearsOn")?.let(::releaseShelf)?.items.orEmpty(),
                related = related?.path("relatedArtists")?.arr("items")
                    ?.mapNotNull { artistRef(it as? JsonObject) }.orEmpty(),
                concerts = a.path("goods", "events", "concerts")?.arr("items")?.mapNotNull {
                    val concert = (it as? JsonObject)?.let { c -> c.obj("data") ?: c } ?: return@mapNotNull null
                    val venue = concert.obj("venue")
                    Concert(
                        uri = concert.str("uri"),
                        title = concert.str("title") ?: venue?.str("name") ?: return@mapNotNull null,
                        isoDate = concert.path("date")?.str("isoString") ?: concert.str("startDateIsoString"),
                        venue = venue?.str("name"),
                        city = venue?.path("location")?.str("name"),
                    )
                }.orEmpty(),
            )
        }

        internal fun parseAlbum(uri: String, a: JsonObject): AlbumPage {
            val tracksField = a.obj("tracksV2") ?: a.obj("tracks")
            val more = a.obj("moreAlbumsByArtist")?.arr("items")?.flatMap { entry ->
                val discography = (entry as? JsonObject)?.obj("discography")
                (discography?.path("popularReleasesAlbums")?.arr("items")
                    ?: discography?.path("albums")?.arr("items")).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.let(::releaseOrGroup) }
            }.orEmpty().filter { it.uri != uri }.distinctBy { it.uri }
            return AlbumPage(
                uri = a.str("uri") ?: uri,
                name = a.str("name").orEmpty(),
                type = a.str("type"),
                artists = a.path("artists")?.arr("items")?.mapNotNull { artistRef(it as? JsonObject) }.orEmpty(),
                coverUrl = a.obj("coverArt")?.let { bestImage(it, 640) },
                date = a.obj("date")?.let(::releaseDate),
                label = a.str("label")?.takeIf { it.isNotBlank() },
                copyrights = a.path("copyright")?.arr("items")?.mapNotNull {
                    val c = it as? JsonObject ?: return@mapNotNull null
                    Copyright(c.str("text") ?: return@mapNotNull null, c.str("type"))
                }.orEmpty(),
                tracks = tracksOf(a),
                totalTracks = tracksField?.int("totalCount") ?: 0,
                discCount = a.obj("discs")?.int("totalCount") ?: 1,
                moreByArtist = more,
                saved = a.bool("saved"),
            )
        }

        internal fun tracksOf(album: JsonObject): List<CatalogTrack> =
            (album.obj("tracksV2") ?: album.obj("tracks"))?.arr("items")?.mapNotNull {
                val entry = it as? JsonObject ?: return@mapNotNull null
                track(entry.obj("track") ?: entry)
            }.orEmpty()

        internal fun parseCredits(v: JsonObject): TrackCredits {
            val sections = v.arr("roleCredits")?.mapNotNull { role ->
                val r = role as? JsonObject ?: return@mapNotNull null
                val people = r.arr("artists")?.mapNotNull { person ->
                    val p = person as? JsonObject ?: return@mapNotNull null
                    CreditPerson(
                        name = p.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                        artistUri = p.str("uri")?.takeIf { it.startsWith("spotify:artist:") },
                        imageUrl = p.str("imageUri")?.let(::imageUriToUrl),
                        roles = p.arr("subroles")?.mapNotNull { s -> (s as? JsonPrimitive)?.contentOrNullSafe() }
                            .orEmpty(),
                    )
                }.orEmpty()
                if (people.isEmpty()) null
                else CreditSection(r.str("roleTitle")?.takeIf { it.isNotBlank() } ?: "Credits", people)
            }.orEmpty()
            return TrackCredits(
                trackName = v.str("trackTitle"),
                sections = sections,
                sources = v.arr("sourceNames")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNullSafe() }.orEmpty(),
            )
        }

        private fun track(t: JsonObject): CatalogTrack? {
            val uri = t.str("uri") ?: return null
            if (!uri.startsWith("spotify:track:")) return null
            val album = t.obj("albumOfTrack")
            return CatalogTrack(
                uri = uri,
                name = t.str("name").orEmpty(),
                playcount = t.long("playcount"),
                durationMs = t.path("duration")?.long("totalMilliseconds") ?: 0,
                explicit = t.path("contentRating")?.str("label") == "EXPLICIT",
                artists = t.path("artists")?.arr("items")?.mapNotNull { artistRef(it as? JsonObject) }.orEmpty(),
                albumUri = album?.str("uri"),
                albumName = album?.str("name"),
                coverUrl = album?.obj("coverArt")?.let { bestImage(it, 300) },
                discNumber = t.int("discNumber") ?: 1,
                trackNumber = t.int("trackNumber") ?: 0,
                playable = t.path("playability")?.bool("playable") ?: true,
            )
        }

        private fun releaseShelf(shelf: JsonObject): ReleaseShelf {
            val items = shelf.arr("items")?.mapNotNull { (it as? JsonObject)?.let(::releaseOrGroup) }.orEmpty()
            return ReleaseShelf(totalCount = shelf.int("totalCount") ?: items.size, items = items)
        }

        /** Discography lists wrap each release in `releases.items` (regional versions); the first stands in. */
        private fun releaseOrGroup(o: JsonObject): CatalogRelease? {
            val inner = o.path("releases")?.arr("items")?.firstOrNull() as? JsonObject
            return release(inner ?: o.obj("data") ?: o)
        }

        private fun release(r: JsonObject): CatalogRelease? {
            val uri = r.str("uri") ?: return null
            if (!uri.startsWith("spotify:album:")) return null
            return CatalogRelease(
                uri = uri,
                name = r.str("name").orEmpty(),
                type = r.str("type"),
                date = r.obj("date")?.let(::releaseDate),
                coverUrl = r.obj("coverArt")?.let { bestImage(it, 300) },
                trackCount = r.path("tracks")?.int("totalCount") ?: r.path("tracksV2")?.int("totalCount"),
                artists = r.path("artists")?.arr("items")?.mapNotNull { artistRef(it as? JsonObject) }.orEmpty(),
            )
        }

        private fun artistRef(o: JsonObject?): CatalogArtistRef? {
            val a = o?.obj("data") ?: o ?: return null
            val uri = a.str("uri") ?: return null
            if (!uri.startsWith("spotify:artist:")) return null
            return CatalogArtistRef(
                uri = uri,
                name = a.path("profile")?.str("name") ?: a.str("name").orEmpty(),
                imageUrl = a.path("visuals", "avatarImage")?.let { bestImage(it, 300) },
            )
        }

        private fun cards(shelf: JsonObject): List<CatalogCard> =
            shelf.arr("items")?.mapNotNull { item -> card((item as? JsonObject)?.let { it.obj("data") ?: it }) }.orEmpty()

        private fun card(d: JsonObject?): CatalogCard? {
            d ?: return null
            val uri = d.str("uri") ?: return null
            val image = d.path("images")?.arr("items")?.firstOrNull()?.let { (it as? JsonObject)?.let { i -> bestImage(i, 300) } }
                ?: d.obj("coverArt")?.let { bestImage(it, 300) }
                ?: d.path("visuals", "avatarImage")?.let { bestImage(it, 300) }
            val owner = d.path("ownerV2", "data")?.str("name") ?: d.path("owner")?.str("name")
            val description = d.str("description")?.let(::stripHtml)?.takeIf { it.isNotBlank() }
            return CatalogCard(
                uri = uri,
                name = d.str("name") ?: d.path("profile")?.str("name") ?: return null,
                subtitle = owner?.let { "By $it" } ?: description,
                imageUrl = image,
            )
        }

        private fun pick(p: JsonObject): ArtistPick? {
            val itemData = p.path("itemV2", "data") ?: p.obj("item")
            val uri = itemData?.str("uri") ?: p.str("uri") ?: return null
            val name = itemData?.str("name") ?: itemData?.path("profile")?.str("name") ?: p.str("title") ?: return null
            val image = p.path("thumbnailImage", "data")?.let { bestImage(it, 300) }
                ?: itemData?.let { card(it)?.imageUrl }
            return ArtistPick(
                item = CatalogCard(uri = uri, name = name, subtitle = p.str("subtitle"), imageUrl = image),
                comment = p.str("comment")?.takeIf { it.isNotBlank() },
                type = p.str("type"),
                backgroundUrl = p.path("backgroundImageV2", "data")?.let { bestImage(it, 1200) },
            )
        }

        private fun releaseDate(d: JsonObject): ReleaseDate? {
            val iso = d.str("isoString")
            val precision = d.str("precision")
            if (iso != null && iso.length >= 4) {
                val year = iso.take(4).toIntOrNull() ?: return null
                val month = iso.drop(5).take(2).toIntOrNull().takeIf { precision != "YEAR" }
                val day = iso.drop(8).take(2).toIntOrNull().takeIf { precision == "DAY" || precision == null }
                return ReleaseDate(year, month, if (month != null) day else null)
            }
            return d.int("year")?.let { ReleaseDate(it) }
        }

        /** The widest source not above [target] (or the narrowest above it). */
        internal fun bestImage(holder: JsonObject, target: Int): String? {
            val sources = holder.arr("sources") ?: holder.obj("data")?.arr("sources") ?: return null
            val sized = sources.mapNotNull {
                val s = it as? JsonObject ?: return@mapNotNull null
                val url = s.str("url") ?: return@mapNotNull null
                url to (s.int("width") ?: s.int("maxWidth") ?: 0)
            }
            if (sized.isEmpty()) return null
            return (sized.filter { it.second in 1..target }.maxByOrNull { it.second }
                ?: sized.filter { it.second > target }.minByOrNull { it.second }
                ?: sized.first()).first
        }

        private fun imageUriToUrl(uri: String): String? = when {
            uri.startsWith("https://") -> uri
            uri.startsWith("spotify:image:") -> "https://i.scdn.co/image/" + uri.removePrefix("spotify:image:")
            else -> null
        }

        /** Biographies are light HTML (artist links, breaks, entities); pages render plain text. */
        internal fun stripHtml(raw: String): String {
            val withBreaks = raw.replace(Regex("(?i)<br\\s*/?>|</?p>"), "\n")
            val text = withBreaks.replace(Regex("<[^>]*>"), "")
                .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
            return text.lines().map { it.trim() }
                .fold(mutableListOf<String>()) { acc, line ->
                    if (!(line.isEmpty() && (acc.isEmpty() || acc.last().isEmpty()))) acc += line
                    acc
                }
                .joinToString("\n").trim()
        }
    }
}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
private fun JsonObject.path(vararg keys: String): JsonObject? =
    keys.fold(this as JsonObject?) { acc, key -> acc?.obj(key) }

private fun JsonPrimitive.contentOrNullSafe(): String? = if (this is kotlinx.serialization.json.JsonNull) null else content

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNullSafe()
private fun JsonObject.long(key: String): Long? = str(key)?.toLongOrNull() ?: str(key)?.toDoubleOrNull()?.toLong()
private fun JsonObject.int(key: String): Int? = long(key)?.toInt()
private fun JsonObject.bool(key: String): Boolean? = str(key)?.toBooleanStrictOrNull()
