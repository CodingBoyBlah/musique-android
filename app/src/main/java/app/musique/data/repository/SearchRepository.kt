package app.musique.data.repository

import app.musique.core.SpClient
import app.musique.core.search.BrowsePage
import app.musique.core.search.BrowseSectionPage
import app.musique.core.search.SearchNative
import app.musique.core.search.SearchPage
import app.musique.core.search.SearchResults
import app.musique.ui.model.search.SearchResult
import app.musique.ui.model.search.SearchResultType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject

/**
 * Spotify search and browse through the playback login, using the web player's own operations
 * (searchDesktop, the typed search operations, browseAll, browsePage, browseSection).
 */
class SearchRepository @Inject constructor(
    private val spClient: SpClient,
    private val native: SearchNative,
) {
    val json = Json { ignoreUnknownKeys = true }

    /** Everything Spotify returns for [query]: Top results, Featuring, chips and each category. */
    suspend fun searchAll(expected: CollectionSession, query: String): SearchResults = withContext(Dispatchers.IO) {
        val raw = requireNotNull(native.searchAll(json.encodeToString(expected), query))
        json.decodeFromString<SearchResults>(raw).also { check(it.session == expected) { "Search playback login changed" } }
    }

    /** One page of a filter chip (tracks, artists, albums, playlists, podcasts, episodes, users, genres...). */
    suspend fun searchCategory(
        expected: CollectionSession,
        query: String,
        category: String,
        offset: Int,
        limit: Int = 30,
    ): SearchPage = withContext(Dispatchers.IO) {
        val raw = requireNotNull(native.searchCategory(json.encodeToString(expected), query, category, offset, limit))
        json.decodeFromString<SearchPage>(raw).also { check(it.session == expected) { "Search playback login changed" } }
    }

    /** The Search tab's landing page: Spotify's category tile sections. */
    suspend fun browseAll(expected: CollectionSession): BrowsePage = withContext(Dispatchers.IO) {
        val raw = requireNotNull(native.browseAll(json.encodeToString(expected)))
        json.decodeFromString<BrowsePage>(raw).also { check(it.session == expected) { "Browse playback login changed" } }
    }

    /** A category page (spotify:page:...); [offset] pages its shelves. */
    suspend fun browsePage(expected: CollectionSession, uri: String, offset: Int): BrowsePage = withContext(Dispatchers.IO) {
        val raw = requireNotNull(native.browsePage(json.encodeToString(expected), uri, offset))
        json.decodeFromString<BrowsePage>(raw).also { check(it.session == expected) { "Browse playback login changed" } }
    }

    /** A category shelf's "Show all" page (spotify:section:...). */
    suspend fun browseSection(expected: CollectionSession, uri: String, offset: Int): BrowseSectionPage =
        withContext(Dispatchers.IO) {
            val raw = requireNotNull(native.browseSection(json.encodeToString(expected), uri, offset))
            json.decodeFromString<BrowseSectionPage>(raw).also { check(it.session == expected) { "Browse playback login changed" } }
        }

    /** Plain uri search by type (kept for callers that only need uris). */
    suspend fun searchByType(query: String, type: String): List<SearchResult> =
        withContext(Dispatchers.IO) {
            spClient.search(query, type).mapNotNull { uri ->
                val resultType = when {
                    uri.startsWith("spotify:track:") -> SearchResultType.TRACK
                    uri.startsWith("spotify:artist:") -> SearchResultType.ARTIST
                    uri.startsWith("spotify:album:") -> SearchResultType.ALBUM
                    uri.startsWith("spotify:playlist:") -> SearchResultType.PLAYLIST
                    uri.startsWith("spotify:show:") -> SearchResultType.SHOW
                    uri.startsWith("spotify:episode:") -> SearchResultType.EPISODE
                    else -> null
                }
                resultType?.let { SearchResult(uri, it) }
            }
        }
}
