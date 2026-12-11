package app.musique.core.downloads

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** What the Download toggle was switched on for. */
@Serializable
enum class DownloadKind { PLAYLIST, ALBUM, LIKED_SONGS, YOUR_EPISODES, EPISODE, TRACK, SHOW }

/**
 * A playlist, album, Liked Songs, Your Episodes or a single episode the user downloaded.
 * [items] is the current list of songs / episodes it holds; the sync keeps it in step with Spotify.
 */
@Serializable
@Immutable
data class DownloadCollection(
    val uri: String,
    val kind: DownloadKind,
    val name: String,
    val subtitle: String? = null,
    val imageUrl: String? = null,
    val items: List<String> = emptyList(),
    val addedAt: Long = System.currentTimeMillis(),
    val syncedAt: Long = 0,
    val excludedItems: Set<String> = emptySet(),
) {
    val wantedItems: List<String> get() = if (excludedItems.isEmpty()) items else items.filterNot { it in excludedItems }
}

/** One entry of the native index (downloads.rs `Entry`). */
@Serializable
data class DownloadEntry(
    val uri: String,
    @kotlinx.serialization.SerialName("played_uri") val playedUri: String? = null,
    @kotlinx.serialization.SerialName("file_id") val fileId: String,
    val format: String,
    val size: Long,
    @kotlinx.serialization.SerialName("downloaded_at") val downloadedAt: Long,
)

/** The state of one song or episode. */
@Immutable
sealed interface ItemDownloadState {
    data object Queued : ItemDownloadState
    data class Downloading(val done: Long, val total: Long) : ItemDownloadState {
        val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    }
    data object Downloaded : ItemDownloadState
    data class Failed(val reason: String) : ItemDownloadState
}

/** Why queued downloads are not moving. */
enum class DownloadBlock { NONE, NO_NETWORK, WAITING_FOR_WIFI, NOT_SIGNED_IN }

/** The Download toggle's look for a playlist, album or episode. */
@Immutable
sealed interface CollectionDownloadState {
    data object NotDownloaded : CollectionDownloadState

    /** Switched on; [downloaded] of [total] items are on disk. */
    data class Downloading(val downloaded: Int, val total: Int, val fraction: Float, val block: DownloadBlock) :
        CollectionDownloadState

    data object Downloaded : CollectionDownloadState
    data class Failed(val downloaded: Int, val total: Int) : CollectionDownloadState
}

/** Settings → Storage → Download quality. */
enum class DownloadQuality(val nativeIndex: Int) {
    NORMAL(0),
    HIGH(1),
    VERY_HIGH(2),
}
