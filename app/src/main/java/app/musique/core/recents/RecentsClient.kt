package app.musique.core.recents

import app.musique.data.repository.CollectionSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** Native JNI bridge to Rust `jni_impl/recents.rs`. */
@Singleton
class RecentsNative @Inject constructor() {
    external fun getRecents(expectedSession: String?, offset: Int, limit: Int): String?
}

@Serializable
data class RecentItem(
    val uri: String,
    val kind: String,
    val title: String,
    val subtitle: String = "",
    val imageUrl: String? = null,
    val parentUri: String? = null,
    val parentTitle: String? = null,
    val dateIso: String? = null,
    val activity: String? = null,
    val contentType: String? = null,
    val children: List<RecentItem> = emptyList(),
    val explicit: Boolean = false,
    val durationMs: Long? = null,
)

@Serializable
data class RecentsPage(
    val session: CollectionSession,
    val totalCount: Int = 0,
    val offset: Int = 0,
    val nextOffset: Int? = null,
    val items: List<RecentItem> = emptyList(),
    val source: String = "recents",
)

@Singleton
class RecentsClient @Inject constructor(
    private val native: RecentsNative,
    private val json: Json,
) {
    suspend fun fetch(
        expected: CollectionSession? = null,
        offset: Int = 0,
        limit: Int = 100,
    ): RecentsPage = withContext(Dispatchers.IO) {
        val encodedExpected = expected?.let { json.encodeToString(it) }
        val raw = requireNotNull(native.getRecents(encodedExpected, offset, limit)) {
            "Empty response from Recents"
        }
        val page = json.decodeFromString<RecentsPage>(raw)
        if (expected != null) {
            check(page.session == expected) { "Recents playback login changed" }
        }
        page
    }
}
