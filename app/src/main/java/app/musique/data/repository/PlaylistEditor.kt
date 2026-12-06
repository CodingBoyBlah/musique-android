package app.musique.data.repository

import androidx.room.withTransaction
import app.musique.core.PlaylistEditApi
import app.musique.core.PlaylistPageState
import app.musique.core.SpClient
import app.musique.core.model.Playlist
import app.musique.core.model.PlaylistItem
import app.musique.data.dao.PlaylistDao
import app.musique.data.database.AppDatabase
import app.musique.data.database.PlaylistEntity
import app.musique.data.database.playlist.PlaylistItemEntity
import app.musique.data.database.playlist.PlaylistWithItems
import app.musique.data.metadata.Metadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/** Playlists that joined or left the library, so the library list follows without a refetch. */
object PlaylistLibraryChanges {
    sealed interface Change {
        val uri: String
    }

    data class Added(override val uri: String) : Change
    data class Removed(override val uri: String) : Change

    private val _changes = MutableSharedFlow<Change>(extraBufferCapacity = 16)
    val changes: SharedFlow<Change> = _changes

    fun emit(change: Change) {
        _changes.tryEmit(change)
    }
}

/**
 * Every playlist mutation: written to Room first so each screen shows it at once, then sent to
 * Spotify. A failed send restores the previous Room state and rethrows, so callers can say why.
 */
@Singleton
class PlaylistEditor @Inject constructor(
    private val db: AppDatabase,
    private val playlistDao: PlaylistDao,
    private val metadata: Metadata,
    private val spClient: SpClient,
) {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    suspend fun username(): String = io { spClient.username() }.orEmpty()

    suspend fun pageState(id: String): PlaylistPageState =
        json.decodeFromString(io { PlaylistEditApi.state(id) })

    suspend fun followers(id: String): Long? = io { PlaylistEditApi.followers(id) }.takeIf { it >= 0 }

    suspend fun inviteLink(id: String): String = io { PlaylistEditApi.inviteLink(id) }

    /** Track URIs Spotify recommends for the playlist, skipping [skipIds] (base62 ids). */
    suspend fun recommendations(id: String, skipIds: Collection<String>, count: Int = 20): List<String> {
        val raw = io { PlaylistEditApi.recommendations(id, skipIds.toTypedArray(), count) }
        val tracks = json.parseToJsonElement(raw).jsonObject["recommendedTracks"]
            ?.let { runCatching { it.jsonArray }.getOrNull() } ?: return emptyList()
        return tracks.mapNotNull { element ->
            val track = element as? JsonObject ?: return@mapNotNull null
            val uri = track["uri"]?.jsonPrimitive?.contentOrNull
            val id = track["id"]?.jsonPrimitive?.contentOrNull
                ?: track["originalId"]?.jsonPrimitive?.contentOrNull
            when {
                uri != null && uri.startsWith("spotify:track:") -> uri
                id != null && id.isNotBlank() -> "spotify:track:$id"
                else -> null
            }
        }.distinct()
    }

    /** Removes and reorders rows: [keep] holds indices of [playlist]'s contents in their new order. */
    suspend fun applyEdit(playlist: Playlist, keep: List<Int>) = mutex.withLock {
        val before = playlistDao.getPlaylistWithItems(playlist.id)
        writeItems(playlist.id, keep.map { playlist.contents[it] }.map(::entityOf))
        try {
            io {
                PlaylistEditApi.applyEdit(
                    playlist.id,
                    playlist.contents.map { it.uri }.toTypedArray(),
                    keep.toIntArray(),
                )
            }
        } catch (e: Exception) {
            before?.let { restore(it) }
            throw e
        }
        markStale(playlist.id)
    }

    /** Appends [uris] to the end of the playlist. */
    suspend fun addTracks(playlistId: String, uris: List<String>) = mutex.withLock {
        if (uris.isEmpty()) return@withLock
        val before = playlistDao.getPlaylistWithItems(playlistId)
        val account = username()
        val start = playlistDao.getMaxPosition(playlistId) + 1
        val now = System.currentTimeMillis()
        if (before != null) {
            playlistDao.insertItems(
                uris.mapIndexed { index, uri ->
                    PlaylistItemEntity(
                        playlistId = playlistId,
                        position = start + index,
                        trackUri = uri,
                        addedBy = account,
                        timestamp = now,
                        seenAt = 0L,
                        isPublic = false,
                    )
                }
            )
        }
        val ok = runCatching { io { spClient.addToPlaylist(playlistId, uris.toTypedArray()) } }
            .getOrDefault(false)
        if (!ok) {
            before?.let { restore(it) }
            throw IllegalStateException("Couldn't add to the playlist")
        }
        markStale(playlistId)
    }

    /** Removes every occurrence of [uris]. */
    suspend fun removeTracks(playlistId: String, uris: List<String>) = mutex.withLock {
        if (uris.isEmpty()) return@withLock
        val before = playlistDao.getPlaylistWithItems(playlistId)
        if (before != null) {
            val wanted = uris.toSet()
            writeItems(playlistId, before.items.sortedBy { it.position }.filterNot { it.trackUri in wanted })
        }
        val ok = runCatching { io { spClient.deleteFromPlaylist(playlistId, uris.toTypedArray()) } }
            .getOrDefault(false)
        if (!ok) {
            before?.let { restore(it) }
            throw IllegalStateException("Couldn't remove from the playlist")
        }
        markStale(playlistId)
    }

    /** Name, description, visibility and collaboration in one go, as the edit form saves them. */
    suspend fun updateDetails(
        playlistId: String,
        name: String,
        description: String,
        isPublic: Boolean,
        collaborative: Boolean,
    ) = mutex.withLock {
        val before = playlistDao.getPlaylistWithItems(playlistId)
        before?.playlist?.let {
            playlistDao.upsertPlaylist(
                it.copy(name = name, description = description, isCollaborative = collaborative, revision = "")
            )
            // REPLACE on the parent cascades to the items: put them back.
            if (before.items.isNotEmpty()) playlistDao.insertItems(before.items)
        }
        val status = try {
            io { spClient.modifyPlaylist(playlistId, name, description, isPublic, collaborative) }
        } catch (e: Exception) {
            before?.let { restore(it) }
            throw e
        }
        if (status !in 200..299) {
            before?.let { restore(it) }
            throw IllegalStateException(
                if (status == 403) "Only the owner can edit this playlist"
                else "Couldn't save the playlist (status $status)"
            )
        }
    }

    suspend fun setPicture(playlistId: String, jpeg: ByteArray): String = mutex.withLock {
        val pictureId = io { PlaylistEditApi.setPicture(playlistId, jpeg) }
        updateEntity(playlistId) { it.copy(pictureId = pictureId, revision = "") }
        pictureId
    }

    suspend fun removePicture(playlistId: String) = mutex.withLock {
        io { PlaylistEditApi.removePicture(playlistId) }
        updateEntity(playlistId) { it.copy(pictureId = "", revision = "") }
    }

    /** Creates a playlist (optionally filled with [trackUris]) and puts it at the top of the library. */
    suspend fun create(
        name: String,
        description: String,
        isPublic: Boolean,
        collaborative: Boolean,
        trackUris: List<String> = emptyList(),
    ): String {
        val id = io { spClient.createPlaylist(name, description, isPublic, collaborative) }
            ?: throw IllegalStateException("Spotify didn't create the playlist")
        val uri = "spotify:playlist:$id"
        val account = username()
        val now = System.currentTimeMillis()
        playlistDao.upsertPlaylist(
            PlaylistEntity(
                id = id,
                uri = uri,
                ownerUsername = account,
                revision = "",
                name = name,
                description = description,
                pictureId = "",
                isCollaborative = collaborative,
                isDeletedByOwner = false,
                timestamp = now,
            )
        )
        metadata.addLikedPlaylist(uri)
        PlaylistLibraryChanges.emit(PlaylistLibraryChanges.Added(uri))
        if (trackUris.isNotEmpty()) addTracks(id, trackUris)
        return id
    }

    /** Save someone's playlist to the library, or remove any playlist (deleting your own). */
    suspend fun setInLibrary(playlistId: String, saved: Boolean) {
        val uri = "spotify:playlist:$playlistId"
        if (saved) metadata.addLikedPlaylist(uri) else metadata.removeLikedPlaylist(uri)
        PlaylistLibraryChanges.emit(
            if (saved) PlaylistLibraryChanges.Added(uri) else PlaylistLibraryChanges.Removed(uri)
        )
        try {
            io { PlaylistEditApi.setInLibrary(playlistId, saved) }
        } catch (e: Exception) {
            if (saved) metadata.removeLikedPlaylist(uri) else metadata.addLikedPlaylist(uri)
            PlaylistLibraryChanges.emit(
                if (saved) PlaylistLibraryChanges.Removed(uri) else PlaylistLibraryChanges.Added(uri)
            )
            throw e
        }
    }

    private fun entityOf(item: PlaylistItem) = PlaylistItemEntity(
        playlistId = "",
        position = 0,
        trackUri = item.uri,
        addedBy = item.attributes.addedBy,
        timestamp = item.attributes.timestamp,
        seenAt = item.attributes.seenAt,
        isPublic = item.attributes.isPublic,
    )

    private suspend fun writeItems(playlistId: String, items: List<PlaylistItemEntity>) {
        if (playlistDao.getPlaylistWithItems(playlistId) == null) return
        db.withTransaction {
            playlistDao.deleteItems(playlistId)
            if (items.isNotEmpty()) {
                playlistDao.insertItems(
                    items.mapIndexed { index, item -> item.copy(playlistId = playlistId, position = index) }
                )
            }
        }
    }

    private suspend fun restore(snapshot: PlaylistWithItems) {
        db.withTransaction {
            playlistDao.upsertPlaylist(snapshot.playlist)
            playlistDao.deleteItems(snapshot.playlist.id)
            if (snapshot.items.isNotEmpty()) playlistDao.insertItems(snapshot.items)
        }
    }

    private suspend fun updateEntity(playlistId: String, change: (PlaylistEntity) -> PlaylistEntity) {
        val current = playlistDao.getPlaylistWithItems(playlistId) ?: return
        db.withTransaction {
            playlistDao.upsertPlaylist(change(current.playlist))
            playlistDao.deleteItems(playlistId)
            if (current.items.isNotEmpty()) playlistDao.insertItems(current.items)
        }
    }

    /** The stored revision no longer matches Spotify's, so the next load takes the remote copy. */
    private suspend fun markStale(playlistId: String) =
        updateEntity(playlistId) { it.copy(revision = "") }
}
