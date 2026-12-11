package app.musique.ui.screens

import androidx.navigation3.runtime.NavKey
import app.musique.core.home.HomeItem
import app.musique.ui.components.navigation.Route

/** Where a home card leads; null for cards that only play (none today). */
internal fun homeItemRoute(item: HomeItem): NavKey? = when (item.kind) {
    "album" -> Route.AlbumScreen(item.uri)
    "playlist" -> Route.PlaylistScreen(item.uri)
    "artist" -> Route.ArtistScreen(item.uri)
    "show" -> Route.ShowScreen(item.uri)
    // Audiobooks share their id with the show that holds their chapters.
    "audiobook" -> Route.ShowScreen(item.uri.replace(":audiobook:", ":show:"))
    "episode" -> item.parentUri?.let { Route.ShowScreen(it) }
    "collection" -> Route.LikedScreen()
    "your-episodes" -> Route.YourEpisodesScreen
    "track" -> Route.TrackScreen(item.uri)
    else -> null
}

/** Tracks and episodes have no page of their own on home: a tap plays them, as on Spotify. */
internal fun HomeItem.playsOnTap(): Boolean = kind == "track" || kind == "episode"
