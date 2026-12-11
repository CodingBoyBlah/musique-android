package app.musique.core.downloads

import android.content.Context
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The downloaded collections of each account, one JSON file per account under
 * filesDir/downloads (next to the native per-account download dirs), so it survives cache clears.
 */
@Singleton
class DownloadStore @Inject constructor(@ApplicationContext private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = ListSerializer(DownloadCollection.serializer())

    private fun file(account: String): File {
        val safe = account.filter { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }.ifEmpty { "_" }
        return File(File(context.filesDir, "downloads"), "collections-$safe.json")
    }

    @Synchronized
    fun load(account: String): List<DownloadCollection> = runCatching {
        json.decodeFromString(serializer, AtomicFile(file(account)).readFully().decodeToString())
    }.getOrDefault(emptyList())

    @Synchronized
    fun save(account: String, collections: List<DownloadCollection>) {
        val bytes = json.encodeToString(serializer, collections).encodeToByteArray()
        val atomic = AtomicFile(file(account))
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (error: IOException) {
            atomic.failWrite(output)
            throw error
        }
    }

    /**
     * The account that last used downloads (written by downloads.rs `set_account`), so the app knows
     * whose downloads to show while offline, before any session exists.
     */
    val lastAccount: String?
        get() = runCatching { File(File(context.filesDir, "downloads"), "account").readText().trim() }
            .getOrNull()?.takeIf { it.isNotEmpty() }
}
