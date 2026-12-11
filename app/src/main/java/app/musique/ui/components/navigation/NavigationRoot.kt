package app.musique.ui.components.navigation

import android.content.Intent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.viewmodel.ViewModelStoreProvider
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.NavDisplay
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.theme.MusiqueMotion
import app.musique.ui.screens.HomeScreen
import app.musique.ui.screens.HomeSectionScreen
import app.musique.ui.screens.RecentsScreen
import app.musique.ui.screens.SearchScreen
import app.musique.ui.screens.library.LibraryScreen
import app.musique.ui.screens.library.LikedScreen
import app.musique.ui.screens.library.YourEpisodesScreen
import app.musique.ui.screens.library.PlaylistScreen
import app.musique.ui.screens.library.ProfileDetailScreen
import app.musique.ui.screens.library.playlist.rememberSpecialPlaylistSlots
import app.musique.ui.screens.library.playlist.BlendScreen
import app.musique.ui.screens.library.ProfileFollowsScreen
import app.musique.ui.viewmodel.library.BlendViewModel
import app.musique.ui.viewmodel.library.ProfileFollowsViewModel
import app.musique.ui.screens.library.album.AlbumDetailScreen
import app.musique.ui.screens.library.artist.ArtistDetailScreen
import app.musique.ui.screens.library.artist.ArtistAboutScreen
import app.musique.ui.screens.library.artist.ArtistDiscographyScreen
import app.musique.ui.screens.library.artist.ArtistShelfScreen
import app.musique.ui.screens.library.artist.openCatalogUri
import app.musique.ui.screens.library.track.TrackCreditsScreen
import app.musique.ui.viewmodel.detail.TrackCreditsViewModel
import app.musique.ui.viewmodel.library.ArtistViewModel
import app.musique.core.catalog.DiscographyFilter
import app.musique.ui.screens.library.show.ShowDetailScreen
import app.musique.ui.screens.library.track.TrackDetailScreen
import app.musique.ui.screens.settings.AboutScreen
import app.musique.ui.screens.settings.AppearanceSettingScreen
import app.musique.ui.screens.settings.DebugScreen
import app.musique.ui.screens.settings.GestureSettingsScreen
import app.musique.ui.screens.settings.InterfaceSettingScreen
import app.musique.ui.screens.settings.MiscSettingsScreen
import app.musique.ui.screens.settings.PlaybackSettingScreen
import app.musique.ui.screens.settings.SettingsScreen
import app.musique.ui.viewmodel.HomeViewModel
import app.musique.ui.viewmodel.HomeSectionViewModel
import app.musique.ui.viewmodel.RecentsViewModel
import app.musique.ui.viewmodel.SearchViewModel
import app.musique.ui.viewmodel.detail.AlbumDetailViewModel
import app.musique.ui.viewmodel.detail.ArtistDetailViewModel
import app.musique.ui.viewmodel.detail.PlaylistDetailViewModel
import app.musique.ui.viewmodel.detail.TrackDetailViewModel
import app.musique.ui.viewmodel.library.LibraryViewModel
import app.musique.ui.viewmodel.library.LikedViewModel
import app.musique.ui.viewmodel.library.ProfileDetailViewModel
import app.musique.ui.viewmodel.library.ShowDetailViewModel
import app.musique.ui.viewmodel.settings.AppearanceViewModel
import app.musique.ui.viewmodel.settings.DebugViewModel
import app.musique.ui.viewmodel.settings.GestureSettingViewModel
import app.musique.ui.viewmodel.settings.InterfaceViewModel
import app.musique.ui.viewmodel.settings.MiscSettingsViewModel
import app.musique.ui.viewmodel.settings.PlaybackSettingViewModel
import app.musique.ui.viewmodel.settings.SettingsViewModel

private const val NAV_RANK_KEY = "outify.navRank"

/** Position in the navbar, left to right. */
fun navRank(rank: Int): Map<String, Any> = mapOf(NAV_RANK_KEY to rank)

private fun Scene<NavKey>.navRank(): Int? =
    entries.lastOrNull()?.metadata?.get(NAV_RANK_KEY) as? Int

@Composable
fun SharedTransitionScope.NavigationRoot(
    backStack: NavBackStack<NavKey>,
    entryViewModelStoreProvider: ViewModelStoreProvider,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 0.dp
) {
    val context = LocalContext.current

    NavDisplay(
        backStack = backStack,
        onBack = { backStack.popKeepingRoot() },
        modifier = modifier.padding(bottom = bottomPadding),
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberEntryScopedViewModelDecorator(entryViewModelStoreProvider),
        ),
        transitionSpec = { directionalSlide(defaultForward = true) },
        popTransitionSpec = { directionalSlide(defaultForward = false) },
        predictivePopTransitionSpec = {
            slideInHorizontally(animationSpec = MusiqueMotion.layout()) { -it } +
                fadeIn(animationSpec = tween(180)) togetherWith
                slideOutHorizontally(animationSpec = MusiqueMotion.layout()) { it } +
                fadeOut(animationSpec = tween(140))
        },
        entryProvider = entryProvider {
            entry<Route.HomeScreen>(metadata = navRank(0)) {
                val viewModel: HomeViewModel = hiltViewModel()

                HomeScreen(
                    backStack = backStack,
                    viewModel = viewModel,
                    onShowJam = {
                        GlobalPopupController.show(PopupSpec.Jam())
                    }
                )
            }

            entry<Route.RecentsScreen>(metadata = navRank(4)) {
                val viewModel: RecentsViewModel = hiltViewModel()

                RecentsScreen(
                    viewModel = viewModel,
                    onBack = { backStack.popKeepingRoot() },
                    onOpenUri = { uri -> backStack.openCatalogUri(uri) },
                    onOpenLiked = { backStack.add(Route.LikedScreen()) },
                    onOpenYourEpisodes = { backStack.add(Route.YourEpisodesScreen) },
                    onOpenEpisode = { uri -> backStack.add(Route.EpisodeScreen(uri)) },
                )
            }

            entry<Route.LikedScreen>(metadata = navRank(3)) {
                val viewModel: LikedViewModel = hiltViewModel()
                val listState = rememberLazyListState()

                LikedScreen(
                    viewModel = viewModel,
                    listState = listState,
                    scrollToIndex = it.scrollToIndex,
                    onBack = {
                        backStack.popKeepingRoot()
                    },
                    onArtworkClick = {
                        backStack.add(Route.AlbumScreen(it.uri))
                    },
                    onArtistClick = {
                        backStack.add(Route.ArtistScreen(it.uri))
                    },
                    onFindSongs = { backStack.add(Route.SearchScreen) },
                )
            }

            entry<Route.LibraryScreen>(metadata = navRank(1)) {
                val viewModel: LibraryViewModel = hiltViewModel()

                LibraryScreen(viewModel, backStack)
            }

            entry<Route.LibraryFolderScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: LibraryViewModel = hiltViewModel()
                LibraryScreen(viewModel, backStack, folderUri = it.folderUri, folderName = it.name)
            }

            entry<Route.EpisodeScreen>(metadata = EntryScopedViewModels + navRank(5)) {
                app.musique.ui.screens.library.show.EpisodeScreen(
                    episodeUri = it.episodeUri,
                    viewModel = hiltViewModel<app.musique.ui.viewmodel.library.EpisodeDetailViewModel>(),
                    onBack = { backStack.popKeepingRoot() },
                    onOpenShow = { uri -> backStack.add(Route.ShowScreen(uri)) },
                )
            }

            entry<Route.YourEpisodesScreen>(metadata = navRank(3)) {
                val viewModel: LibraryViewModel = hiltViewModel()
                YourEpisodesScreen(viewModel, backStack)
            }

            entry<Route.SearchScreen>(metadata = navRank(2)) {
                val viewModel = hiltViewModel<SearchViewModel>()
                SearchScreen(backStack, viewModel)
            }

            entry<Route.TrackScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: TrackDetailViewModel = hiltViewModel()

                LaunchedEffect(it.trackUri) {
                    viewModel.loadTrack(it.trackUri)
                }

                TrackDetailScreen(
                    viewModel = viewModel,
                    onBack = {
                        backStack.popKeepingRoot()
                    },
                    artistClick = { uri ->
                        backStack.add(Route.ArtistScreen(uri))
                    },
                    artworkClick = { album ->
                        album ?: return@TrackDetailScreen
                        backStack.add(Route.AlbumScreen(album.uri))
                    },
                    onOpenCredits = { backStack.add(Route.TrackCreditsScreen(it.trackUri)) },
                    onOpenUri = { uri -> backStack.openCatalogUri(uri) },
                )
            }

            entry<Route.TrackCreditsScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: TrackCreditsViewModel = hiltViewModel()
                LaunchedEffect(it) { viewModel.load(it.trackUri) }
                TrackCreditsScreen(
                    viewModel = viewModel,
                    onBack = { backStack.popKeepingRoot() },
                    onArtistClick = { uri -> backStack.add(Route.ArtistScreen(uri)) },
                )
            }

            entry<Route.AlbumScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: AlbumDetailViewModel = hiltViewModel()

                LaunchedEffect(it.albumUri) {
                    viewModel.loadAlbum(it.albumUri)
                }

                AlbumDetailScreen(
                    viewModel = viewModel,
                    onBack = {
                        backStack.popKeepingRoot()
                    },
                    artistClick = { uri ->
                        backStack.add(Route.ArtistScreen(uri))
                    },
                    artworkClick = { uri ->
                        backStack.add(Route.TrackScreen(uri))
                    },
                    onOpenUri = { uri -> backStack.openCatalogUri(uri) },
                    onOpenDiscography = { artistUri -> backStack.add(Route.DiscographyScreen(artistUri)) },
                )
            }

            entry<Route.ArtistScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: ArtistDetailViewModel = hiltViewModel()
                LaunchedEffect(viewModel) {
                    viewModel.loadArtist(it.artistUri)
                }

                ArtistDetailScreen(
                    viewModel,
                    onArtworkClick = { track ->
                        val albumUri = track.album?.uri
                        if (albumUri != null) {
                            backStack.add(Route.AlbumScreen(albumUri))
                        } else {
                            backStack.add(Route.TrackScreen(track.uri))
                        }
                    },
                    onAlbumClick = { album ->
                        backStack.add(Route.AlbumScreen(album.uri))
                    },
                    onArtistClick = { backStack.add(Route.ArtistScreen(it.uri)) },
                    onBack = {
                        backStack.popKeepingRoot()
                    },
                    onOpenUri = { uri -> backStack.openCatalogUri(uri) },
                    onOpenDiscography = { filter ->
                        backStack.add(Route.DiscographyScreen(it.artistUri, filter.name))
                    },
                    onOpenAbout = { backStack.add(Route.ArtistAboutScreen(it.artistUri)) },
                    onOpenShelf = { shelf -> backStack.add(Route.ArtistShelfScreen(it.artistUri, shelf)) },
                )
            }

            entry<Route.DiscographyScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: ArtistViewModel = hiltViewModel()
                LaunchedEffect(it) {
                    val filter = DiscographyFilter.entries.firstOrNull { f -> f.name == it.filter } ?: DiscographyFilter.All
                    viewModel.loadDiscography(it.artistUri, filter)
                }
                ArtistDiscographyScreen(
                    viewModel = viewModel,
                    onBack = { backStack.popKeepingRoot() },
                    onOpenRelease = { uri -> backStack.openCatalogUri(uri) },
                )
            }

            entry<Route.ArtistAboutScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: ArtistViewModel = hiltViewModel()
                LaunchedEffect(it) { viewModel.loadOverview(it.artistUri) }
                ArtistAboutScreen(
                    viewModel = viewModel,
                    artistUri = it.artistUri,
                    onBack = { backStack.popKeepingRoot() },
                )
            }

            entry<Route.ArtistShelfScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: ArtistViewModel = hiltViewModel()
                LaunchedEffect(it) { viewModel.loadShelf(it.artistUri, it.shelf) }
                ArtistShelfScreen(
                    viewModel = viewModel,
                    artistUri = it.artistUri,
                    shelf = it.shelf,
                    onBack = { backStack.popKeepingRoot() },
                    onOpen = { uri -> backStack.openCatalogUri(uri) },
                )
            }

            entry<Route.PlaylistScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: PlaylistDetailViewModel = hiltViewModel()
                LaunchedEffect(it) {
                    viewModel.loadPlaylist(it.playlistUri, cleanFetch = false, newlyCreated = it.newlyCreated)
                }
                val special = rememberSpecialPlaylistSlots(
                    playlistUri = it.playlistUri,
                    onProfileClick = { uri -> backStack.add(Route.ProfileScreen(uri)) },
                    onLeft = { backStack.popKeepingRoot() },
                )
                PlaylistScreen(
                    viewModel = viewModel,
                    header = special.header,
                    rowAccessory = special.rowAccessory,
                    onBack = {
                        backStack.popKeepingRoot()
                    },
                    onOpenPlaylist = { uri ->
                        backStack.add(Route.PlaylistScreen(uri))
                    },
                    onArtworkClick = { track ->
                        val albumUri = track.album?.uri
                        if (albumUri != null) {
                            backStack.add(Route.AlbumScreen(albumUri))
                        } else {
                            backStack.add(Route.TrackScreen(track.uri))
                        }
                    },
                    onArtistClick = { backStack.add(Route.ArtistScreen(it.uri)) },
                    onAuthorClick = {
                        backStack.add(Route.ProfileScreen(it.uri))
                    }
                )
            }

            entry<Route.ProfileScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: ProfileDetailViewModel = hiltViewModel()
                LaunchedEffect(it.profileUri) {
                    viewModel.loadProfile(it.profileUri)
                }
                ProfileDetailScreen(
                    viewModel = viewModel,
                    onBack = {
                        backStack.popKeepingRoot()
                    },
                    onPlaylistClick = { uri ->
                        backStack.add(Route.PlaylistScreen(uri))
                    },
                    onArtistClick = { uri -> backStack.add(Route.ArtistScreen(uri)) },
                    onFollowersClick = {
                        backStack.add(Route.ProfileFollowsScreen(it.profileUri, following = false))
                    },
                    onFollowingClick = {
                        backStack.add(Route.ProfileFollowsScreen(it.profileUri, following = true))
                    }
                )
            }

            entry<Route.ProfileFollowsScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                val viewModel: ProfileFollowsViewModel = hiltViewModel()
                LaunchedEffect(it) { viewModel.load(it.profileUri, it.following) }
                ProfileFollowsScreen(
                    viewModel = viewModel,
                    following = it.following,
                    onBack = { backStack.popKeepingRoot() },
                    onOpen = { card ->
                        backStack.add(
                            if (card.isArtist) Route.ArtistScreen(card.uri) else Route.ProfileScreen(card.uri)
                        )
                    },
                )
            }

            entry<Route.BlendScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                BlendScreen(
                    viewModel = hiltViewModel<BlendViewModel>(),
                    invitationId = it.invitationId,
                    onBack = { backStack.popKeepingRoot() },
                    onOpenPlaylist = { uri -> backStack.add(Route.PlaylistScreen(uri)) },
                )
            }

            entry<Route.HomeSectionScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                HomeSectionScreen(it.sectionUri, it.title, backStack, hiltViewModel<HomeSectionViewModel>())
            }

            entry<Route.BrowseCategoryScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                app.musique.ui.screens.search.BrowseCategoryScreen(
                    it.pageUri, it.title, it.color, backStack,
                    hiltViewModel<app.musique.ui.viewmodel.BrowseCategoryViewModel>(),
                )
            }

            entry<Route.BrowseSectionScreen>(metadata = EntryScopedViewModels + navRank(4)) {
                app.musique.ui.screens.search.BrowseSectionScreen(
                    it.sectionUri, it.title, backStack,
                    hiltViewModel<app.musique.ui.viewmodel.BrowseSectionViewModel>(),
                )
            }

            entry<Route.ShowScreen>(metadata = navRank(4)) {
                val viewModel: ShowDetailViewModel = hiltViewModel()
                LaunchedEffect(it.showUri) {
                    viewModel.loadShow(it.showUri)
                }

                ShowDetailScreen(
                    viewModel = viewModel,
                    onBack = {
                        backStack.popKeepingRoot()
                    },
                    artworkClick = { uri -> backStack.add(Route.EpisodeScreen(uri)) },
                )
            }

            entry<Route.SettingsScreen> {
                val viewModel: SettingsViewModel = hiltViewModel()

                SettingsScreen(
                    viewModel = viewModel,
                    onNavigateBack = { backStack.popKeepingRoot() },
                    openRecents = {
                        backStack.add(Route.RecentsScreen)
                    },
                    openInterfaceSettings = {
                        backStack.add(Route.InterfaceSettings)
                    },
                    openPlaybackSettings = {
                        backStack.add(Route.PlaybackSettings)
                    },
                    openMiscSettings = {
                        backStack.add(Route.MiscSettings)
                    },
                    openAboutSettings = {
                        backStack.add(Route.AboutScreen)
                    },
                )
            }

            entry<Route.InterfaceSettings> {
                val viewModel: InterfaceViewModel = hiltViewModel()

                InterfaceSettingScreen(
                    viewModel = viewModel,
                    onNavigateBack = { backStack.popKeepingRoot() },
                    openGestureSettings = {
                        backStack.add(Route.GestureSettings)
                    },
                    openAppearanceSettings = {
                        backStack.add(Route.AppearanceSettings)
                    },
                )
            }

            entry<Route.AppearanceSettings> {
                val viewModel: AppearanceViewModel = hiltViewModel()

                AppearanceSettingScreen(
                    viewModel = viewModel,
                    onNavigateBack = { backStack.popKeepingRoot() },
                )
            }

            entry<Route.GestureSettings> {
                val viewModel: GestureSettingViewModel = hiltViewModel()

                GestureSettingsScreen(
                    viewModel = viewModel,
                    onNavigateBack = { backStack.popKeepingRoot() },
                )
            }

            entry<Route.PlaybackSettings> {
                val viewModel: PlaybackSettingViewModel = hiltViewModel()

                PlaybackSettingScreen(
                    viewModel = viewModel,
                    onNavigateBack = { backStack.popKeepingRoot() },
                )
            }

            entry<Route.StatsScreen>(metadata = navRank(3)) {
                val viewModel: app.musique.ui.screens.library.StatsViewModel = hiltViewModel()
                app.musique.ui.screens.library.StatsScreen(
                    viewModel = viewModel,
                    onBack = { backStack.popKeepingRoot() },
                    onOpenAlbum = { backStack.add(Route.AlbumScreen(it)) },
                    onOpenArtist = { backStack.add(Route.ArtistScreen(it)) },
                )
            }

            entry<Route.AboutScreen> {
                AboutScreen(
                    onNavigateBack = { backStack.popKeepingRoot() },
                    onOpenUrl = {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, it.toUri())
                        )
                    }
                )
            }

            entry<Route.MiscSettings> {
                val viewModel: MiscSettingsViewModel = hiltViewModel()
                MiscSettingsScreen(
                    viewModel = viewModel,
                    onNavigateBack = { backStack.popKeepingRoot() },
                    openDebugScreen = { backStack.add(Route.DebugScreen) }
                )
            }

            entry<Route.DebugScreen> {
                val viewModel: DebugViewModel = hiltViewModel()
                DebugScreen(
                    viewModel = viewModel,
                    onNavigateBack = { backStack.popKeepingRoot() },
                )
            }
        }
    )
}

private fun horizontalSlide(forward: Boolean): ContentTransform =
    if (forward) {
        slideInHorizontally(animationSpec = MusiqueMotion.layout()) { it } +
            fadeIn(animationSpec = tween(180)) togetherWith
            slideOutHorizontally(animationSpec = MusiqueMotion.layout()) { -it } +
            fadeOut(animationSpec = tween(140))
    } else {
        slideInHorizontally(animationSpec = MusiqueMotion.layout()) { -it } +
            fadeIn(animationSpec = tween(180)) togetherWith
            slideOutHorizontally(animationSpec = MusiqueMotion.layout()) { it } +
            fadeOut(animationSpec = tween(140))
    }

private fun AnimatedContentTransitionScope<Scene<NavKey>>.directionalSlide(
    defaultForward: Boolean
): ContentTransform {
    val from = initialState.navRank()
    val to = targetState.navRank()

    val forward = if (from != null && to != null && from != to) to > from else defaultForward
    return horizontalSlide(forward)
}