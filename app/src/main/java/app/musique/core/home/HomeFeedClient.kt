package app.musique.core.home

import app.musique.core.SpClient
import app.musique.core.model.Track
import app.musique.data.repository.CollectionSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.TimeZone
import javax.inject.Inject

/** One card on Spotify's home: album, playlist, artist, track, show, episode, audiobook, collection or your-episodes. */
@Serializable
data class HomeItem(
    val uri: String,
    val kind: String,
    val title: String,
    val subtitle: String = "",
    val imageUrl: String? = null,
    /** Episodes: the show they belong to. */
    val parentUri: String? = null,
    val track: Track? = null,
)

@Serializable
data class HomeSection(
    val id: String,
    val title: String,
    val subtitle: String = "",
    /** Spotify's section type, for example HomeGenericSectionData. */
    val kind: String = "",
    /** The artist or entity a "More like ..." shelf is built from. */
    val header: HomeItem? = null,
    val items: List<HomeItem>,
)

/** A home filter chip (Music, Podcasts...) and its sub chips (Following). */
@Serializable
data class HomeChip(val id: String, val label: String, val subChips: List<HomeChip> = emptyList())

@Serializable
data class HomeFeed(
    val session: CollectionSession,
    /** The facet Spotify actually served; empty is "All". */
    val facet: String = "",
    val greeting: String = "",
    val chips: List<HomeChip> = emptyList(),
    val shortcuts: List<HomeItem> = emptyList(),
    val sections: List<HomeSection> = emptyList(),
    val warnings: List<String> = emptyList(),
)

interface HomeFeedClient {
    suspend fun home(expected: CollectionSession, facet: String): HomeFeed
}

class NativeHomeFeedClient @Inject constructor(private val client: SpClient, private val json: Json) : HomeFeedClient {
    override suspend fun home(expected: CollectionSession, facet: String): HomeFeed = withContext(Dispatchers.IO) {
        val raw = requireNotNull(client.getHomeFeed(json.encodeToString(expected), TimeZone.getDefault().id, facet))
        json.decodeFromString<HomeFeed>(raw).also { check(it.session == expected) { "Home playback login changed" } }
    }
}
