package app.musique.core.home

import app.musique.core.model.OutifyUri
import app.musique.core.spirc.SpircWrapper
import app.musique.data.repository.CollectionSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.TimeZone
import javax.inject.Inject

/** Playback-authenticated home calls beyond the main feed (rust jni_impl/home.rs). */
class HomeNative @Inject constructor() {
    external fun getHomeSection(expectedSession: String, timeZone: String, sectionUri: String, offset: Int): String?
}

/** One page of a home shelf's "Show all" list. */
@Serializable
data class HomeSectionPage(
    val session: CollectionSession,
    val section: HomeSection,
    val nextOffset: Long? = null,
)

class HomeSectionClient @Inject constructor(private val native: HomeNative, private val json: Json) {
    suspend fun page(expected: CollectionSession, sectionUri: String, offset: Int): HomeSectionPage =
        withContext(Dispatchers.IO) {
            val raw = requireNotNull(
                native.getHomeSection(json.encodeToString(expected), TimeZone.getDefault().id, sectionUri, offset)
            )
            json.decodeFromString<HomeSectionPage>(raw).also { check(it.session == expected) { "Home playback login changed" } }
        }
}

/** Only real Spotify sections have a "Show all" page; synthetic ids (home-3) do not. */
fun HomeSection.hasShowAll(): Boolean = id.startsWith("spotify:section:")

/**
 * Start a home card the way Spotify does: episodes inside their show, audiobooks through their show,
 * everything else as its own context. Liked Songs and Your Episodes are opened, never started, from home.
 */
fun SpircWrapper.playHomeItem(item: HomeItem) {
    when (item.kind) {
        "episode" -> load(
            item.parentUri?.let { OutifyUri.fromUriString(it) } ?: OutifyUri.fromUriString(item.uri),
            OutifyUri.fromUriString(item.uri).takeIf { item.parentUri != null },
        )
        "collection", "your-episodes" -> Unit
        // Audiobooks share their id with the show that holds their chapters.
        "audiobook" -> load(OutifyUri.fromUriString(item.uri.replace(":audiobook:", ":show:")))
        else -> load(OutifyUri.fromUriString(item.uri))
    }
}
