package app.musique.core

import kotlinx.serialization.Serializable

/**
 * Playlist editing over the playback session (rust `jni_impl/playlist.rs`). Every call blocks, so
 * run it off the main thread; failures throw [IllegalStateException] carrying Spotify's reason.
 */
object PlaylistEditApi {
    /**
     * Removes and reorders rows in one change. [expected] is every item URI as shown, [keep] the
     * original indices to keep, in their new order. Fails if the playlist changed elsewhere.
     */
    @JvmStatic
    external fun applyEdit(id: String, expected: Array<String>, keep: IntArray)

    /** Uploads a JPEG (under 4 MB) as the cover. Returns the new picture id (hex). */
    @JvmStatic
    external fun setPicture(id: String, jpeg: ByteArray): String

    /** Back to Spotify's generated mosaic cover. */
    @JvmStatic
    external fun removePicture(id: String)

    /** A week-long "join as collaborator" link for the playlist. */
    @JvmStatic
    external fun inviteLink(id: String): String

    /** Raw JSON `{ "recommendedTracks": [...] }` for "Recommended songs". */
    @JvmStatic
    external fun recommendations(id: String, skip: Array<String>, count: Int): String

    /** JSON of [PlaylistPageState]. */
    @JvmStatic
    external fun state(id: String): String

    /** Save count, or -1 when Spotify doesn't report one. Never throws. */
    @JvmStatic
    external fun followers(id: String): Long

    /** Follow / unfollow; unfollowing your own playlist is how Spotify deletes it. */
    @JvmStatic
    external fun setInLibrary(id: String, saved: Boolean)
}

@Serializable
data class PlaylistPageState(
    val inLibrary: Boolean = false,
    val isPublic: Boolean = false,
    val isOwner: Boolean = false,
    val canEditItems: Boolean = false,
    val canEditMetadata: Boolean = false,
    val canAdministratePermissions: Boolean = false,
)
