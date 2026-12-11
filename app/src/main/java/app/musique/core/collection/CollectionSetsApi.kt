package app.musique.core.collection

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Playback-authenticated JNI bridge for Spotify `collection/v2` sets (`playcontextbans`
 * for per-playlist hidden tracks and `ignoreinrecs` for taste-profile exclusions).
 */
@Singleton
class CollectionSetsNative @Inject constructor() {
    external fun getContextBans(): String
    external fun setContextBan(trackUri: String, contextUri: String, banned: Boolean)
    external fun getIgnoredInRecs(): String
    external fun setIgnoredInRecs(playlistUri: String, ignored: Boolean)
}

@Serializable
data class ContextBanDto(
    val uri: String,
    @SerialName("context_uri") val contextUri: String,
    @SerialName("added_at") val addedAt: Long? = null,
)

@Serializable
data class CollectionSetItemDto(
    val uri: String,
    @SerialName("added_at") val addedAt: Long? = null,
)

@Singleton
class CollectionSetsClient @Inject constructor(
    private val native: CollectionSetsNative,
    private val json: Json,
) {
    suspend fun contextBans(): List<ContextBanDto> = withContext(Dispatchers.IO) {
        val raw = native.getContextBans()
        json.decodeFromString<List<ContextBanDto>>(raw)
    }

    suspend fun setContextBan(trackUri: String, contextUri: String, banned: Boolean) {
        withContext(Dispatchers.IO) {
            native.setContextBan(trackUri, contextUri, banned)
        }
    }

    suspend fun ignoredInRecs(): List<CollectionSetItemDto> = withContext(Dispatchers.IO) {
        val raw = native.getIgnoredInRecs()
        json.decodeFromString<List<CollectionSetItemDto>>(raw)
    }

    suspend fun setIgnoredInRecs(playlistUri: String, ignored: Boolean) {
        withContext(Dispatchers.IO) {
            native.setIgnoredInRecs(playlistUri, ignored)
        }
    }
}

fun canonicalPlaylistContextUri(uri: String): String {
    val trimmed = uri.trim()
    val parts = trimmed.split(':')
    return if (parts.size == 5 && parts[0] == "spotify" && parts[1] == "user" && parts[3] == "playlist") {
        "spotify:playlist:${parts[4]}"
    } else {
        trimmed
    }
}
