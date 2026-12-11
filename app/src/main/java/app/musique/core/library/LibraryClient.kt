package app.musique.core.library

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Your Library over the playback session (rust library_v3.rs). Every call blocks and throws on failure. */
class LibraryNative @Inject constructor() {
    external fun page(
        filters: Array<String>,
        order: String?,
        textFilter: String?,
        folderUri: String?,
        offset: Int,
        limit: Int,
    ): String?

    external fun playlistContents(playlistId: String, trackUris: Array<String>): String?

    external fun setPinned(uri: String, pinned: Boolean): String?
    external fun createFolder(name: String): String?
    external fun renameFolder(folderUri: String, name: String): String?
    external fun deleteFolder(folderUri: String): String?
    external fun moveToFolder(itemUri: String, folderUri: String?): String?

    /** Episodes marked as played (the `markedasfinished` collection set), as a JSON array of uris. */
    external fun finishedEpisodes(): String?
    external fun setFinished(uris: Array<String>, finished: Boolean): String?
}

enum class LibraryKind { Playlist, Album, Artist, Show, Audiobook, Folder, LikedSongs, YourEpisodes, PreRelease, Event }

@Immutable
data class LibraryEntry(
    val uri: String,
    val kind: LibraryKind,
    val name: String,
    val imageUrl: String? = null,
    val pinned: Boolean = false,
    val canPin: Boolean = false,
    val addedAt: String? = null,
    val playedAt: String? = null,
    val depth: Int = 0,
    /** Playlist owner, album artists, show publisher or audiobook author. */
    val creator: String? = null,
    val ownerUri: String? = null,
    val ownerUsername: String? = null,
    val canEditItems: Boolean = false,
    val songCount: Int? = null,
    val folderPlaylists: Int = 0,
    val folderFolders: Int = 0,
    val albumType: String? = null,
)

@Immutable
data class LibraryChip(val id: String, val name: String)

@Immutable
data class LibraryPage(
    val items: List<LibraryEntry> = emptyList(),
    val total: Int = 0,
    val offset: Int = 0,
    val availableFilters: List<LibraryChip> = emptyList(),
    val selectedFilters: List<LibraryChip> = emptyList(),
    val availableSorts: List<LibraryChip> = emptyList(),
    val selectedSort: LibraryChip? = null,
    val folderName: String? = null,
    val returnedRows: Int = items.size,
)

@Serializable
data class PlaylistContents(val length: Int, val matchingUris: Set<String>)

sealed interface PinResult {
    data object Done : PinResult
    data class LimitReached(val limit: Int) : PinResult
    data class Failed(val reason: String) : PinResult
}

@Singleton
class LibraryClient @Inject constructor(
    private val native: LibraryNative,
    private val json: Json,
    @param:ApplicationContext private val context: Context,
) {
    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun cacheFile(key: String) = File(context.cacheDir, "library_v3/${key.hashCode().toUInt()}.json")

    private fun key(filters: List<String>, order: String?, folderUri: String?) =
        "${filters.joinToString("|")}#${order.orEmpty()}#${folderUri.orEmpty()}"

    /** The first page as last loaded, so Your Library paints instantly before the network answers. */
    suspend fun cached(filters: List<String>, order: String?, folderUri: String?): LibraryPage? = io {
        runCatching {
            val file = cacheFile(key(filters, order, folderUri))
            if (!file.exists()) null else parse(file.readText())
        }.getOrNull()
    }

    suspend fun page(
        filters: List<String>,
        order: String?,
        textFilter: String = "",
        folderUri: String? = null,
        offset: Int = 0,
        limit: Int = 50,
        cacheFirstPage: Boolean = true,
    ): LibraryPage = io {
        val raw = requireNotNull(
            native.page(filters.toTypedArray(), order, textFilter, folderUri, offset, limit)
        ) { "Your Library returned nothing" }
        val page = parse(raw)
        if (cacheFirstPage && offset == 0 && textFilter.isBlank()) {
            runCatching {
                val file = cacheFile(key(filters, order, folderUri))
                file.parentFile?.mkdirs()
                file.writeText(raw)
            }
        }
        page
    }

    /**
     * Every library playlist [account] can add songs to (own or collaborative), folders included,
     * in Spotify's library order. Used by "Add to playlist", which must not depend on which
     * playlists happen to be cached locally.
     */
    suspend fun editablePlaylists(account: String): List<LibraryEntry> {
        val playlists = LinkedHashMap<String, LibraryEntry>()
        val folders = mutableSetOf<String>()
        val remaining = ArrayDeque<String?>().apply { add(null) }
        val ownerId = account.removePrefix("spotify:user:")
        while (remaining.isNotEmpty()) {
            val folder = remaining.removeFirst()
            var offset = 0
            do {
                // Use the same unfiltered browse as Your Library so folders stay visible.
                val page = page(
                    filters = emptyList(), order = null, folderUri = folder,
                    offset = offset, cacheFirstPage = false,
                )
                Log.d(
                    "AddToPlaylist",
                    "libraryV3 offset=$offset folder=${folder != null} rows=${page.returnedRows} total=${page.total}",
                )
                for (entry in page.items) {
                    when (entry.kind) {
                        LibraryKind.Playlist -> {
                            val owned = entry.ownerUsername?.removePrefix("spotify:user:") == ownerId ||
                                entry.ownerUri?.removePrefix("spotify:user:") == ownerId
                            // "Your Episodes" (…:collection:your-episodes) is listed as a playlist but
                            // only takes episodes; Spotify never offers it as a target for songs.
                            if ((owned || entry.canEditItems) && entry.uri.startsWith("spotify:playlist:")) {
                                playlists.putIfAbsent(entry.uri.substringAfterLast(':'), entry)
                            }
                        }
                        LibraryKind.Folder -> if (folders.add(entry.uri)) remaining.add(entry.uri)
                        else -> Unit
                    }
                }
                offset += page.returnedRows
            } while (page.returnedRows > 0 && offset < page.total)
        }
        return playlists.values.toList()
    }

    suspend fun playlistContents(playlistId: String, trackUris: Set<String>): PlaylistContents = io {
        val raw = requireNotNull(native.playlistContents(playlistId, trackUris.toTypedArray())) {
            "Spotify returned no playlist contents"
        }
        json.decodeFromString<PlaylistContents>(raw)
    }

    /** All owned library playlists, including ones inside folders. */
    suspend fun ownedPlaylistUris(account: String): Set<String> {
        val playlists = mutableSetOf<String>()
        val folders = mutableSetOf<String>()
        val remaining = mutableListOf<String?>(null)
        val pageSize = 200
        while (remaining.isNotEmpty()) {
            val folder = remaining.removeAt(remaining.lastIndex)
            var offset = 0
            do {
                val page = page(
                    filters = listOf("Playlists"), order = null, folderUri = folder,
                    offset = offset, limit = pageSize, cacheFirstPage = false,
                )
                for (entry in page.items) {
                    when (entry.kind) {
                        LibraryKind.Playlist -> {
                            val owner = entry.ownerUsername ?: entry.ownerUri?.removePrefix("spotify:user:")
                            if (owner == account) playlists += entry.uri
                        }
                        LibraryKind.Folder -> if (folders.add(entry.uri)) remaining.add(entry.uri)
                        else -> Unit
                    }
                }
                offset += page.items.size
            } while (page.items.isNotEmpty() && offset < page.total)
        }
        return playlists
    }

    suspend fun setPinned(uri: String, pinned: Boolean): PinResult = io {
        val raw = runCatching { native.setPinned(uri, pinned) }.getOrElse {
            return@io PinResult.Failed(it.message ?: "Pin failed")
        }
        if (!pinned) return@io PinResult.Done
        val result = runCatching { json.parseToJsonElement(raw.orEmpty()) as? JsonObject }.getOrNull()
        when (result?.str("pinResult")) {
            null, "SUCCESSFUL" -> PinResult.Done
            "FAILED_ITEM_LIMIT_REACHED" -> PinResult.LimitReached(result.int("pinLimit") ?: 4)
            else -> PinResult.Failed(result.str("pinResult").orEmpty())
        }
    }

    suspend fun createFolder(name: String): String = io { native.createFolder(name).orEmpty() }
    suspend fun renameFolder(folderUri: String, name: String) = io { native.renameFolder(folderUri, name); Unit }
    suspend fun deleteFolder(folderUri: String) = io { native.deleteFolder(folderUri); Unit }
    suspend fun moveToFolder(itemUri: String, folderUri: String?) = io { native.moveToFolder(itemUri, folderUri); Unit }

    private val finished = kotlinx.coroutines.flow.MutableStateFlow<Set<String>?>(null)

    /** Episodes you marked as played; loaded once, then kept in step with [setFinished]. */
    val finishedEpisodes: kotlinx.coroutines.flow.StateFlow<Set<String>?> = finished

    suspend fun loadFinished(force: Boolean = false): Set<String> {
        finished.value?.takeIf { !force }?.let { return it }
        val loaded = io {
            val raw = native.finishedEpisodes().orEmpty()
            (json.parseToJsonElement(raw) as JsonArray).mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
        }
        finished.value = loaded
        return loaded
    }

    /** Mark as played, or back to unplayed, like Spotify's "Mark as played". */
    suspend fun setFinished(episodeUri: String, isFinished: Boolean) {
        io { native.setFinished(arrayOf(episodeUri), isFinished) }
        finished.value = finished.value?.let { if (isFinished) it + episodeUri else it - episodeUri }
    }

    fun clearCache() {
        runCatching { File(context.cacheDir, "library_v3").deleteRecursively() }
    }

    internal fun parse(raw: String): LibraryPage = parseLibraryPage(json.parseToJsonElement(raw) as JsonObject)
}

internal fun parseLibraryPage(root: JsonObject): LibraryPage {
    when (root.str("__typename")) {
        "LibraryInvalidFilterIdError", "LibraryInvalidSortOrderIdError" ->
            error("Spotify rejected the library filter")
        "NotFound" -> error(root.str("message") ?: "Folder not found")
    }
    val rows = root.arr("items").orEmpty()
    val items = rows.mapNotNull { (it as? JsonObject)?.let(::parseEntry) }
    return LibraryPage(
        items = items,
        total = root.int("totalCount") ?: rows.size,
        offset = root.obj("pagingInfo")?.int("offset") ?: 0,
        availableFilters = root.chips("availableFilters").filter { it.id != "Writable" },
        selectedFilters = root.chips("selectedFilters"),
        availableSorts = root.chips("availableSortOrders"),
        selectedSort = root.obj("selectedSortOrder")?.chip(),
        folderName = root.arr("breadcrumbs")?.lastOrNull()?.let { (it as? JsonObject)?.str("name") },
        returnedRows = rows.size,
    )
}

private fun JsonObject.chips(key: String) = arr(key).orEmpty().mapNotNull { (it as? JsonObject)?.chip() }

private fun JsonObject.chip(): LibraryChip? {
    val id = str("id") ?: return null
    return LibraryChip(id, str("name") ?: id)
}

private fun parseEntry(row: JsonObject): LibraryEntry? {
    val wrapper = row.obj("item") ?: return null
    val uri = wrapper.str("_uri") ?: return null
    val data = wrapper.obj("data")
    val typename = data?.str("__typename")
    val pinned = row.bool("pinned") == true
    val pinnable = row.bool("pinnable") != false
    val base = LibraryEntry(
        uri = uri,
        kind = LibraryKind.Playlist,
        name = "",
        pinned = pinned,
        canPin = pinnable,
        addedAt = row.obj("addedAt")?.str("isoString"),
        playedAt = row.obj("playedAt")?.str("isoString"),
        depth = row.int("depth") ?: 0,
    )
    return when (wrapper.str("__typename")) {
        "AlbumResponseWrapper" -> {
            if (typename != "Album") return null
            base.copy(
                kind = LibraryKind.Album,
                uri = data.str("uri") ?: uri,
                name = data.str("name").orEmpty(),
                imageUrl = data.obj("coverArt").image(),
                creator = data.obj("artists")?.arr("items").names(),
                albumType = data.str("type"),
            )
        }

        "PreReleaseResponseWrapper" -> {
            if (typename != "PreRelease") return null
            val content = data.obj("preReleaseContent")
            base.copy(
                kind = LibraryKind.PreRelease,
                uri = data.str("uri") ?: uri,
                name = content?.str("name").orEmpty(),
                imageUrl = content?.obj("coverArt").image(),
                creator = content?.obj("artists")?.arr("items").names(),
            )
        }

        "ArtistResponseWrapper" -> {
            if (typename != "Artist") return null
            base.copy(
                kind = LibraryKind.Artist,
                name = data.obj("profile")?.str("name").orEmpty(),
                imageUrl = data.obj("visuals")?.obj("avatarImage").image(),
            )
        }

        "PodcastResponseWrapper", "PodcastOrAudiobookResponseWrapper" -> {
            if (typename != "Podcast") return null
            base.copy(
                kind = LibraryKind.Show,
                name = data.str("name").orEmpty(),
                imageUrl = data.obj("coverArt").image(),
                creator = data.obj("publisher")?.str("name"),
            )
        }

        "AudiobookResponseWrapper" -> {
            if (typename != "Audiobook") return null
            base.copy(
                kind = LibraryKind.Audiobook,
                name = data.str("name").orEmpty(),
                imageUrl = data.obj("coverArt").image(),
                creator = (data.obj("authorsV2")?.arr("items") ?: data.arr("authorsV2")).names(),
            )
        }

        "LibraryPseudoPlaylistResponseWrapper" -> {
            if (typename != "PseudoPlaylist") return null
            base.copy(
                kind = if (uri.contains("your-episodes")) LibraryKind.YourEpisodes else LibraryKind.LikedSongs,
                uri = data.str("uri") ?: uri,
                name = data.str("name").orEmpty(),
                imageUrl = data.obj("image")?.arr("sources").bestImage(),
                songCount = data.int("count"),
            )
        }

        "LibraryFolderResponseWrapper" -> {
            if (typename != "Folder") return null
            base.copy(
                kind = LibraryKind.Folder,
                uri = data.str("uri") ?: uri,
                name = data.str("name").orEmpty(),
                folderPlaylists = data.int("playlistCount") ?: 0,
                folderFolders = data.int("folderCount") ?: 0,
            )
        }

        "PlaylistResponseWrapper" -> {
            if (typename != "Playlist") return null
            val image = data.obj("images")?.arr("items")?.firstOrNull() as? JsonObject
            if (uri.contains("your-episodes")) {
                return base.copy(
                    kind = LibraryKind.YourEpisodes,
                    name = data.str("name").orEmpty(),
                    imageUrl = image.image(),
                )
            }
            val ownerWrapper = data.obj("ownerV2")
            val owner = ownerWrapper?.obj("data")
            base.copy(
                kind = LibraryKind.Playlist,
                uri = data.str("uri") ?: uri,
                name = data.str("name").orEmpty(),
                imageUrl = image.image(),
                creator = owner?.str("name"),
                ownerUri = owner?.str("uri") ?: ownerWrapper?.str("_uri"),
                ownerUsername = owner?.str("username"),
                canEditItems = data.obj("currentUserCapabilities")?.bool("canEditItems") == true,
            )
        }

        "ConcertV2ResponseWrapper" -> {
            if (typename != "ConcertV2") return null
            base.copy(kind = LibraryKind.Event, name = data.str("title").orEmpty())
        }

        else -> null
    }
}

/** Largest source from an `{sources:[{url,width}]}` image. */
private fun JsonObject?.image(): String? = this?.arr("sources").bestImage()

private fun JsonArray?.bestImage(): String? = this.orEmpty()
    .mapNotNull { it as? JsonObject }
    .sortedByDescending { it.int("width") ?: 0 }
    .let { sources -> sources.firstOrNull { (it.int("width") ?: 0) in 200..700 } ?: sources.firstOrNull() }
    ?.str("url")

private fun JsonArray?.names(): String? = this.orEmpty()
    .mapNotNull { (it as? JsonObject)?.let { a -> a.obj("profile")?.str("name") ?: a.str("name") } }
    .takeIf { it.isNotEmpty() }
    ?.joinToString(", ")

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
private fun JsonObject.int(key: String): Int? = str(key)?.toDoubleOrNull()?.toInt()
private fun JsonObject.bool(key: String): Boolean? = str(key)?.toBooleanStrictOrNull()
