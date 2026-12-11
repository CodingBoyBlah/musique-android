package app.musique.core.downloads

/**
 * Offline downloads and the offline player in Rust (rust/librespot-ffi/src/downloads.rs,
 * offline_player.rs). Files live in filesDir/downloads/<account>, never in the cache dir.
 */
object DownloadsNative {
    /** Progress and offline player events; one listener for the app. */
    external fun registerListener(listener: DownloadsListener)

    /** Points downloads at the signed-in account; null when signed out. */
    external fun setAccount(username: String?)

    /**
     * Downloads one song or episode at [quality] (0 normal, 1 high, 2 very high), blocking until it
     * is on disk. Returns its index entry as JSON; throws when it cannot be downloaded.
     */
    external fun download(uri: String, quality: Int): String

    /** Stops a download in progress, discarding its partial file. */
    external fun cancel(uri: String)

    external fun remove(uris: Array<String>)
    external fun removeAll()

    /** Every complete download, a JSON array of index entries. */
    external fun list(): String

    /** Saved metadata of downloaded items, the same track / episode JSON the player sends. */
    external fun savedMetadata(uris: Array<String>): String

    /** Bytes the account's downloads take. */
    external fun storageUsed(): Long

    external fun offlineLoad(uri: String, startPlaying: Boolean, positionMs: Long): Boolean
    external fun offlineBegin()
    external fun canPlayOffline(uri: String): Boolean
    external fun prepareConnect(context: String, uri: String, positionMs: Long): Boolean
    external fun offlinePreload(uri: String)
    external fun offlinePlay(): Boolean
    external fun offlinePause(): Boolean
    external fun offlineSeek(positionMs: Long): Boolean
    external fun offlineStop()
}

interface DownloadsListener {
    fun onProgress(uri: String, done: Long, total: Long)

    /** [type] is track, preload, end or unavailable. */
    fun onOfflineEvent(type: String, uri: String, positionMs: Long)
}
