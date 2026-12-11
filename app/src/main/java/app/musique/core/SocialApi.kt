package app.musique.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Blends, special playlist formats and user profiles over the playback session
 * (rust `social_api.rs` / `jni_impl/social.rs`). Every call blocks, so run it off the main thread;
 * failures throw [IllegalStateException] carrying Spotify's reason.
 */
object SocialApi {
    /** JSON of [PlaylistFormatInfo]: the list's format, its attributes and, for Blends, members. */
    @JvmStatic
    external fun playlistFormat(id: String): String

    /** JSON array of [PlaylistMemberInfo] from Pathfinder `fetchPlaylist`. */
    @JvmStatic
    external fun playlistMembers(id: String): String

    /** A new one-friend Blend invite link. */
    @JvmStatic
    external fun blendInvite(): String

    /** JSON of [BlendInvitation] for an invite id. */
    @JvmStatic
    external fun viewBlendInvitation(invitationId: String): String

    /** Joins the Blend behind an invite, creating it when needed. Returns its playlist URI. */
    @JvmStatic
    external fun joinBlend(invitationId: String): String

    /** JSON of [ProfileView]; an empty [user] means the signed-in account. */
    @JvmStatic
    external fun profileView(user: String): String

    /** JSON `{ "profiles": [ProfileCard] }`. */
    @JvmStatic
    external fun followList(user: String, following: Boolean): String

    /** Your display name, 1 to 32 characters. */
    @JvmStatic
    external fun setDisplayName(name: String)

    /** A JPEG at least 300x300 and under 10 MB becomes your profile photo. */
    @JvmStatic
    external fun setProfileImage(jpeg: ByteArray)

    @JvmStatic
    external fun removeProfileImage()
}

@Serializable
data class PlaylistFormatInfo(
    val format: String = "",
    val name: String = "",
    val owner: String = "",
    val attributes: Map<String, String> = emptyMap(),
    val members: List<BlendMember> = emptyList(),
    val tasteMatch: Int? = null,
    /** track URI -> usernames the song was picked for. */
    val contributors: Map<String, List<String>> = emptyMap(),
) {
    val isBlend: Boolean get() = format.contains("blend", ignoreCase = true)
}

@Serializable
data class PlaylistMemberInfo(
    val username: String,
    val name: String? = null,
    val imageUrl: String? = null,
    val isOwner: Boolean = false,
) {
    val displayName: String get() = name?.takeIf { it.isNotBlank() } ?: username
    val uri: String get() = "spotify:user:$username"
}

@Serializable
data class BlendMember(
    val username: String,
    val name: String? = null,
    val imageUrl: String? = null,
) {
    val displayName: String get() = name?.takeIf { it.isNotBlank() } ?: username
    val uri: String get() = "spotify:user:$username"
}

@Serializable
data class BlendInvitation(
    @SerialName("page_type") val pageType: String = "",
    val title: String? = null,
    val subtitle: String? = null,
    @SerialName("button_text") val buttonText: String? = null,
    val footnote: String? = null,
    val members: List<BlendInvitationMember> = emptyList(),
    val recipient: BlendInvitationMember? = null,
    @SerialName("members_title") val membersTitle: String? = null,
    @SerialName("playlist_uri") val playlistUri: String? = null,
) {
    companion object {
        const val PENDING_INVITATION = "PENDING_INVITATION"
        const val READY_TO_JOIN_EMPTY_BLEND = "READY_TO_JOIN_EMPTY_BLEND"
        const val READY_TO_JOIN_ALREADY_CREATED_BLEND = "READY_TO_JOIN_ALREADY_CREATED_BLEND"
        const val MAX_MEMBERS = "MAX_MEMBERS"
        const val ALREADY_JOINED = "ALREADY_JOINED"
        const val DELETED = "DELETED"
    }

    val canJoin: Boolean
        get() = pageType == READY_TO_JOIN_EMPTY_BLEND || pageType == READY_TO_JOIN_ALREADY_CREATED_BLEND
}

@Serializable
data class BlendInvitationMember(
    val username: String = "",
    val name: String = "",
    @SerialName("image_url") val imageUrl: String? = null,
)

@Serializable
data class ProfileView(
    val uri: String = "",
    val name: String? = null,
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("followers_count") val followersCount: Int? = null,
    @SerialName("following_count") val followingCount: Int? = null,
    @SerialName("is_following") val isFollowing: Boolean = false,
    @SerialName("is_current_user") val isCurrentUser: Boolean = false,
    @SerialName("allow_follows") val allowFollows: Boolean = true,
    @SerialName("show_follows") val showFollows: Boolean = true,
    @SerialName("is_verified") val isVerified: Boolean = false,
    @SerialName("has_spotify_name") val hasSpotifyName: Boolean? = null,
    @SerialName("has_spotify_image") val hasSpotifyImage: Boolean? = null,
    val color: Int? = null,
    @SerialName("total_public_playlists_count") val totalPublicPlaylistsCount: Int? = null,
    @SerialName("public_playlists") val publicPlaylists: List<ProfileViewPlaylist> = emptyList(),
    @SerialName("recently_played_artists") val recentlyPlayedArtists: List<ProfileCard> = emptyList(),
)

@Serializable
data class ProfileViewPlaylist(
    val uri: String,
    val name: String = "",
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("followers_count") val followersCount: Int? = null,
    @SerialName("owner_name") val ownerName: String? = null,
    @SerialName("owner_uri") val ownerUri: String? = null,
)

/** A row in a followers / following list or the recently played artists; users or artists. */
@Serializable
data class ProfileCard(
    val uri: String,
    val name: String? = null,
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("followers_count") val followersCount: Int? = null,
    @SerialName("is_following") val isFollowing: Boolean? = null,
) {
    val isArtist: Boolean get() = uri.startsWith("spotify:artist:")
    val displayName: String get() = name?.takeIf { it.isNotBlank() } ?: uri.substringAfterLast(':')
}

@Serializable
data class FollowList(val profiles: List<ProfileCard> = emptyList())

/**
 * Profile-view images come as https URLs, `spotify:image:<id>`, or for generated playlist
 * covers `spotify:mosaic:<id>:<id>:...`.
 */
fun spotifyImageUrl(raw: String?): String? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        value.startsWith("http") -> value
        value.startsWith("spotify:mosaic:") -> {
            val ids = value.removePrefix("spotify:mosaic:").split(':', ',').filter { it.isNotBlank() }
            when {
                ids.size >= 4 -> "https://mosaic.scdn.co/640/" + ids.take(4).joinToString("")
                ids.isNotEmpty() -> "https://i.scdn.co/image/${ids.first()}"
                else -> null
            }
        }
        value.startsWith("spotify:image:") -> "https://i.scdn.co/image/${value.removePrefix("spotify:image:")}"
        else -> null
    }
}
