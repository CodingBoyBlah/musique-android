package app.musique.core.search

import app.musique.core.home.HomeItem
import app.musique.core.model.Album
import app.musique.core.model.Artist
import app.musique.core.model.Cover
import app.musique.core.model.CoverSize
import app.musique.core.model.ReleaseDate
import app.musique.core.model.Track
import app.musique.core.model.asInt
import app.musique.core.model.asSize
import app.musique.data.repository.CollectionSession
import kotlinx.serialization.Serializable
import javax.inject.Inject

/** Playback-authenticated search and browse calls (rust jni_impl/search.rs). */
class SearchNative @Inject constructor() {
    external fun searchAll(expectedSession: String, query: String): String?
    external fun searchCategory(expectedSession: String, query: String, category: String, offset: Int, limit: Int): String?
    external fun browseAll(expectedSession: String): String?
    external fun browsePage(expectedSession: String, uri: String, offset: Int): String?
    external fun browseSection(expectedSession: String, uri: String, offset: Int): String?
}

@Serializable
data class EntityRef(val uri: String = "", val name: String = "")

@Serializable
data class ImageSource(val url: String, val width: Int = 0)

/** One search hit or browse card, with everything a row needs. */
@Serializable
data class SearchItem(
    val uri: String,
    /** track | artist | album | playlist | show | episode | audiobook | user | genre */
    val kind: String,
    val title: String,
    val subtitle: String = "",
    val imageUrl: String? = null,
    val images: List<ImageSource> = emptyList(),
    val explicit: Boolean = false,
    val durationMs: Long? = null,
    val artists: List<EntityRef> = emptyList(),
    val album: EntityRef? = null,
    /** Episodes: their show. Playlists: their owner. */
    val parent: EntityRef? = null,
    val year: Int? = null,
    /** Albums: ALBUM, SINGLE, EP or COMPILATION. */
    val albumType: String? = null,
    val color: String? = null,
    val releaseDate: String? = null,
    val verified: Boolean = false,
)

@Serializable
data class SearchSection(
    val items: List<SearchItem> = emptyList(),
    val total: Long = 0,
    val nextOffset: Long? = null,
)

@Serializable
data class SearchResults(
    val session: CollectionSession,
    val query: String,
    val top: List<SearchItem> = emptyList(),
    val featuringArtist: String = "",
    val featuring: List<SearchItem> = emptyList(),
    val chips: List<String> = emptyList(),
    val tracks: SearchSection = SearchSection(),
    val artists: SearchSection = SearchSection(),
    val albums: SearchSection = SearchSection(),
    val playlists: SearchSection = SearchSection(),
    val podcasts: SearchSection = SearchSection(),
    val episodes: SearchSection = SearchSection(),
    val audiobooks: SearchSection = SearchSection(),
    val users: SearchSection = SearchSection(),
    val genres: SearchSection = SearchSection(),
) {
    val isEmpty: Boolean
        get() = top.isEmpty() && listOf(tracks, artists, albums, playlists, podcasts, episodes, audiobooks, users, genres)
            .all { it.items.isEmpty() }
}

@Serializable
data class SearchPage(
    val session: CollectionSession,
    val query: String,
    val category: String,
    val section: SearchSection,
)

/** A category tile: a page that opens from Search or from another category. */
@Serializable
data class BrowseTile(
    val uri: String,
    val title: String,
    val color: String? = null,
    val imageUrl: String? = null,
)

@Serializable
data class BrowseSection(
    val uri: String,
    val title: String = "",
    val subtitle: String = "",
    val kind: String = "",
    val tiles: List<BrowseTile> = emptyList(),
    val items: List<SearchItem> = emptyList(),
    val total: Long = 0,
    val nextOffset: Long? = null,
) {
    /** Spotify has more than the shelf shows: it gets a "Show all" page. */
    val hasShowAll: Boolean
        get() = uri.startsWith("spotify:section:") && (nextOffset != null || total > items.size + tiles.size)
}

@Serializable
data class BrowsePage(
    val session: CollectionSession,
    val uri: String,
    val title: String = "",
    val subtitle: String = "",
    val color: String? = null,
    val imageUrl: String? = null,
    val sections: List<BrowseSection> = emptyList(),
    val nextOffset: Long? = null,
)

@Serializable
data class BrowseSectionPage(
    val session: CollectionSession,
    val section: BrowseSection,
)

/** Search filter chips, in the names the native calls take. */
enum class SearchFilter(val category: String, val chip: String) {
    SONGS("tracks", "TRACKS"),
    ARTISTS("artists", "ARTISTS"),
    PLAYLISTS("playlists", "PLAYLISTS"),
    ALBUMS("albums", "ALBUMS"),
    PODCASTS("podcasts", "PODCASTS"),
    AUDIOBOOKS("audiobooks", "AUDIOBOOKS"),
    PROFILES("users", "USERS"),
    GENRES("genres", "GENRES");

    companion object {
        fun fromChip(chip: String): SearchFilter? = entries.firstOrNull { it.chip == chip }
    }
}

fun SearchResults.section(filter: SearchFilter): SearchSection = when (filter) {
    SearchFilter.SONGS -> tracks
    SearchFilter.ARTISTS -> artists
    SearchFilter.PLAYLISTS -> playlists
    SearchFilter.ALBUMS -> albums
    SearchFilter.PODCASTS -> podcasts
    SearchFilter.AUDIOBOOKS -> audiobooks
    SearchFilter.PROFILES -> users
    SearchFilter.GENRES -> genres
}

/** Home's card model, so search and browse reuse home's navigation and play rules. */
fun SearchItem.toHomeItem(): HomeItem = HomeItem(
    uri = uri,
    kind = kind,
    title = title,
    subtitle = subtitle,
    imageUrl = imageUrl,
    parentUri = parent?.uri?.takeIf { kind == "episode" && it.isNotBlank() },
)

private const val SCDN = "https://i.scdn.co/image/"

/** The image id for [Cover.uri] (the app prefixes i.scdn.co), or the full url for other hosts. */
private fun coverId(url: String): String = if (url.startsWith(SCDN)) url.removePrefix(SCDN) else url

private fun covers(images: List<ImageSource>, fallback: String?): List<Cover> {
    val sources = images.ifEmpty { listOfNotNull(fallback?.let { ImageSource(it, 300) }) }
    if (sources.isEmpty()) return emptyList()
    fun closest(target: Int) = sources.minBy { if (it.width == 0) 10_000 else kotlin.math.abs(it.width - target) }
    return CoverSize.entries.map { size ->
        val source = closest(size.asSize())
        Cover(coverId(source.url), size.asSize(), size.asSize(), size.asInt())
    }
}

private fun String.spotifyId(): String = substringAfterLast(':')

/** A full [Track] built from the search hit, so rows, swipes and the track menu work at once. */
fun SearchItem.toTrack(): Track? {
    if (kind != "track") return null
    val artists = artists.map { Artist(id = it.uri.spotifyId(), uri = it.uri, name = it.name, popularity = 0) }
    val album = album?.takeIf { it.uri.isNotBlank() }?.let {
        Album(
            id = it.uri.spotifyId(),
            uri = it.uri,
            name = it.name,
            artists = artists,
            covers = covers(images, imageUrl),
            date = ReleaseDate(),
        )
    }
    return Track(
        id = uri.spotifyId(),
        uri = uri,
        name = title,
        album = album,
        artists = artists,
        duration = durationMs ?: 0,
        explicit = explicit,
        files = emptyList(),
    )
}

/** An [Artist] for the artist menu (follow, share, radio). */
fun SearchItem.toArtist(): Artist? = if (kind != "artist") null else Artist(
    id = uri.spotifyId(),
    uri = uri,
    name = title,
    popularity = 0,
    covers = covers(images, imageUrl),
)
