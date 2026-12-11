package app.musique.data.repository

import app.musique.core.BlendInvitation
import app.musique.core.FollowList
import app.musique.core.PlaylistFormatInfo
import app.musique.core.PlaylistMemberInfo
import app.musique.core.ProfileCard
import app.musique.core.ProfileView
import app.musique.core.SocialApi
import app.musique.core.SpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Blends, special playlist formats and profiles, with short in-memory caches. */
@Singleton
class SocialRepository @Inject constructor(
    private val spClient: SpClient,
    private val json: Json,
) {
    private data class Cached<T>(val value: T, val at: Long)

    private val formats = ConcurrentHashMap<String, Cached<PlaylistFormatInfo>>()
    private val profiles = ConcurrentHashMap<String, Cached<ProfileView>>()

    private val _profileChanged = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** Emits a username whenever its follow state, name or photo changed here. */
    val profileChanged: SharedFlow<String> = _profileChanged

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun <T> Cached<T>?.fresh(ttlMs: Long): T? =
        this?.takeIf { System.currentTimeMillis() - it.at < ttlMs }?.value

    suspend fun username(): String = io { spClient.username() }.orEmpty()

    suspend fun playlistFormat(playlistId: String, force: Boolean = false): PlaylistFormatInfo {
        val id = playlistId.substringAfterLast(':')
        if (!force) formats[id].fresh(FORMAT_TTL)?.let { return it }
        val info = json.decodeFromString<PlaylistFormatInfo>(io { SocialApi.playlistFormat(id) })
        formats[id] = Cached(info, System.currentTimeMillis())
        return info
    }

    fun cachedFormat(playlistId: String): PlaylistFormatInfo? = formats[playlistId.substringAfterLast(':')]?.value

    suspend fun playlistMembers(playlistId: String): List<PlaylistMemberInfo> {
        val id = playlistId.substringAfterLast(':')
        return json.decodeFromString(io { SocialApi.playlistMembers(id) })
    }

    /** [user] blank = the signed-in account. */
    suspend fun profile(user: String, force: Boolean = false): ProfileView {
        val key = user.removePrefix("spotify:user:").ifBlank { username() }
        if (!force) profiles[key].fresh(PROFILE_TTL)?.let { return it }
        val view = json.decodeFromString<ProfileView>(io { SocialApi.profileView(key) })
        profiles[key] = Cached(view, System.currentTimeMillis())
        return view
    }

    suspend fun followList(user: String, following: Boolean): List<ProfileCard> {
        val key = user.removePrefix("spotify:user:")
        return json.decodeFromString<FollowList>(io { SocialApi.followList(key, following) }).profiles
    }

    suspend fun isFollowingUser(user: String): Boolean {
        val uri = "spotify:user:" + user.removePrefix("spotify:user:")
        return io { spClient.isFollowingUser(uri) }
    }

    /** Follow / unfollow a user; throws when Spotify refuses. */
    suspend fun setFollowingUser(user: String, follow: Boolean) {
        val name = user.removePrefix("spotify:user:")
        val uri = "spotify:user:$name"
        val ok = io { if (follow) spClient.saveItems(arrayOf(uri)) else spClient.deleteItems(arrayOf(uri)) }
        check(ok) { "Spotify didn't update who you follow" }
        profiles.remove(name)
        profiles.remove(username())
        _profileChanged.tryEmit(name)
    }

    suspend fun setDisplayName(name: String) {
        io { SocialApi.setDisplayName(name) }
        val me = username()
        profiles.remove(me)
        _profileChanged.tryEmit(me)
    }

    suspend fun setProfileImage(jpeg: ByteArray?) {
        io { if (jpeg == null) SocialApi.removeProfileImage() else SocialApi.setProfileImage(jpeg) }
        val me = username()
        profiles.remove(me)
        _profileChanged.tryEmit(me)
    }

    suspend fun blendInvite(): String = io { SocialApi.blendInvite() }

    suspend fun blendInvitation(invitationId: String): BlendInvitation =
        json.decodeFromString(io { SocialApi.viewBlendInvitation(invitationId) })

    suspend fun joinBlend(invitationId: String): String = io { SocialApi.joinBlend(invitationId) }

    private companion object {
        const val FORMAT_TTL = 10 * 60_000L
        const val PROFILE_TTL = 5 * 60_000L
    }
}
