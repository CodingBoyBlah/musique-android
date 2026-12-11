package app.musique.data.repository

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import app.musique.core.AuthManager
import app.musique.core.home.HomeFeed
import app.musique.core.search.BrowsePage
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Last successful landing pages, keyed by playback account and Home facet. */
@Singleton
class LandingPageCache @Inject constructor(
    @param:ApplicationContext context: Context,
    private val auth: AuthManager,
    private val settings: SettingsRepository,
    private val json: Json,
) {
    private val directory = File(context.cacheDir, "spotify_landing_v1")
    private val lock = Any()

    suspend fun startupAccount(): String? = withContext(Dispatchers.IO) {
        if (auth.hasCachedCredentials()) settings.userId.first()?.takeIf { it.isNotBlank() } else null
    }

    suspend fun home(account: String, facet: String): HomeFeed? =
        read<HomeFeed>("home", account, facet)?.takeIf { it.session.accountId == account && it.facet == facet }

    suspend fun saveHome(feed: HomeFeed) = write("home", feed.session.accountId, feed.facet, feed)

    suspend fun browse(account: String): BrowsePage? =
        read<BrowsePage>("browse", account, "")?.takeIf { it.session.accountId == account }

    suspend fun saveBrowse(page: BrowsePage) = write("browse", page.session.accountId, "", page)

    private fun cacheFile(kind: String, account: String, facet: String): AtomicFile {
        val key = MessageDigest.getInstance("SHA-256").digest("$account\u0000$facet".encodeToByteArray())
        val name = key.joinToString("") { "%02x".format(it) }
        return AtomicFile(File(directory, "$kind-$name.json"))
    }

    private suspend inline fun <reified T> read(kind: String, account: String, facet: String): T? =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                runCatching { json.decodeFromString<T>(cacheFile(kind, account, facet).readFully().decodeToString()) }
                    .getOrNull()
            }
        }

    private suspend inline fun <reified T> write(kind: String, account: String, facet: String, value: T) {
        withContext(Dispatchers.IO) {
            try {
                val bytes = json.encodeToString(value).encodeToByteArray()
                synchronized(lock) {
                    val file = cacheFile(kind, account, facet)
                    val stream = file.startWrite()
                    try {
                        stream.write(bytes)
                        file.finishWrite(stream)
                    } catch (error: Exception) {
                        file.failWrite(stream)
                        throw error
                    }
                }
            } catch (error: java.io.IOException) {
                Log.w("LandingPageCache", "Couldn't save $kind", error)
            }
        }
    }
}
