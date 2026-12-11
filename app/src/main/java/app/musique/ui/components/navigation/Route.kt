package app.musique.ui.components.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface Route : NavKey {
    @Serializable
    data object HomeScreen : Route, NavKey

    @Serializable
    data object SearchScreen : Route, NavKey

    @Serializable
    data class LikedScreen(val scrollToIndex: Int = -1) : Route, NavKey

    @Serializable
    data object LibraryScreen : Route, NavKey

    @Serializable
    data class PlaylistScreen(val playlistUri: String, val newlyCreated: Boolean = false) : Route, NavKey

    /**
     * When we know only the Track uri and want to open the Album Screen
     */
    @Serializable
    data class AlbumScreen(val albumUri: String) : Route, NavKey

    @Serializable
    data class TrackScreen(val trackUri: String) : Route, NavKey

    @Serializable
    data class ArtistScreen(val artistUri: String) : Route, NavKey

    /** An artist's discography, newest first; [filter] is a DiscographyFilter name. */
    @Serializable
    data class DiscographyScreen(val artistUri: String, val filter: String = "All") : Route, NavKey

    /** An artist's About page: gallery, stats, biography, top cities and links. */
    @Serializable
    data class ArtistAboutScreen(val artistUri: String) : Route, NavKey

    /** "Show all" of an artist shelf (see ArtistShelf: related, appears_on, featuring, ...). */
    @Serializable
    data class ArtistShelfScreen(val artistUri: String, val shelf: String) : Route, NavKey

    /** A song's credits: performers, writers, producers and sources. */
    @Serializable
    data class TrackCreditsScreen(val trackUri: String) : Route, NavKey

    @Serializable
    data class ProfileScreen(val profileUri: String) : Route, NavKey

    /** A profile's followers ([following] = false) or who it follows. */
    @Serializable
    data class ProfileFollowsScreen(val profileUri: String, val following: Boolean) : Route, NavKey

    /** Create a Blend (no [invitationId]) or join one from an invite link; lists your Blends. */
    @Serializable
    data class BlendScreen(val invitationId: String? = null) : Route, NavKey

    /**
     * Screen for Podcast shows
     */
    @Serializable
    data class ShowScreen(val showUri: String) : Route, NavKey

    /** A home shelf's "Show all" page. */
    @Serializable
    data class HomeSectionScreen(val sectionUri: String, val title: String) : Route, NavKey

    /** A Search category page (spotify:page:...), e.g. Pop, Made For You, Charts, Podcasts. */
    @Serializable
    data class BrowseCategoryScreen(val pageUri: String, val title: String, val color: String? = null) : Route, NavKey

    /** A category shelf's "Show all" page (spotify:section:...). */
    @Serializable
    data class BrowseSectionScreen(val sectionUri: String, val title: String) : Route, NavKey

    // Settings
    @Serializable
    data object SettingsScreen : Route, NavKey

    @Serializable
    data object InterfaceSettings : Route, NavKey

    @Serializable
    data object PlaybackSettings : Route, NavKey

    @Serializable
    data object AppearanceSettings : Route, NavKey

    @Serializable
    data object GestureSettings : Route, NavKey

    @Serializable
    data object AboutScreen : Route, NavKey

    @Serializable
    data object MiscSettings : Route, NavKey

    @Serializable
    data object DebugScreen : Route, NavKey

    @Serializable
    data object StatsScreen : Route, NavKey

    @Serializable
    data object RecentsScreen : Route, NavKey

    /** A Spotify playlist folder from Your Library (spotify:user:<name>:folder:<id>). */
    @Serializable
    data class LibraryFolderScreen(val folderUri: String, val name: String) : Route, NavKey

    /** Your Episodes: saved podcast episodes. */
    @Serializable
    data object YourEpisodesScreen : Route, NavKey

    /** A podcast episode's page: description, play, mark as played, save, share. */
    @Serializable
    data class EpisodeScreen(val episodeUri: String) : Route, NavKey
}