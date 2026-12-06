package app.musique.ui.model.search

import kotlinx.serialization.Serializable

@Serializable
data class SearchResult(
    val uri: String,
    val type: SearchResultType
)

enum class SearchResultType {
    TRACK, ARTIST, EPISODE, PLAYLIST, ALBUM, SHOW, AUDIOBOOK, USER, GENRE;

    /** The search item kind this history type stands for. */
    val kind: String
        get() = when (this) {
            TRACK -> "track"
            ARTIST -> "artist"
            EPISODE -> "episode"
            PLAYLIST -> "playlist"
            ALBUM -> "album"
            SHOW -> "show"
            AUDIOBOOK -> "audiobook"
            USER -> "user"
            GENRE -> "genre"
        }

    companion object {
        fun fromKind(kind: String): SearchResultType? = entries.firstOrNull { it.kind == kind }
    }
}
