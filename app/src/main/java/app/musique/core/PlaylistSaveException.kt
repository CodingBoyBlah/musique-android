package app.musique.core

import androidx.annotation.Keep

/** Spotify created the playlist and its library entry still needs to be saved. */
@Keep
class PlaylistSaveException(val playlistId: String, message: String) : IllegalStateException(message)
