package app.musique.ui.model.search

import kotlinx.serialization.Serializable

/**
 * One recent search: something opened or played from search. [title], [subtitle] and [imageUrl]
 * are a snapshot taken when it was opened so the list shows at once; older entries without one are
 * looked up again.
 */
@Serializable
data class SearchHistoryItem(
    val uri: String,
    val type: SearchResultType,
    val title: String? = null,
    val subtitle: String? = null,
    val imageUrl: String? = null,
    /** Episodes: their show, so the entry can open it. */
    val parentUri: String? = null,
)
