package app.musique

import android.Manifest
import android.annotation.SuppressLint
import android.app.assist.AssistContent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Podcasts
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import app.musique.core.update.AppUpdater
import app.musique.core.update.UpdatePrompt
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreProvider
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import app.musique.MainActivity.MainActivity.LocalSharedTransitionScope
import app.musique.core.AuthManager
import app.musique.core.SpotifyLinkResolver
import app.musique.core.jam.JamNative
import app.musique.core.model.Episode
import app.musique.core.spirc.VolumeController
import app.musique.data.repository.InterfaceSettings
import app.musique.data.repository.PendingBackupImport
import app.musique.data.setting.LocalEpisodeSwipeActionHandler
import app.musique.data.setting.LocalSwipeActionHandler
import app.musique.data.setting.LocalSwipeGestureSettings
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.GlobalPopupController
import app.musique.ui.Haptics
import app.musique.ALBUM_COVER_URL
import app.musique.core.model.CoverSize
import app.musique.core.model.getCover
import app.musique.ui.MusiqueTheme
import app.musique.ui.theme.LocalNowPlayingPalette
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.rememberArtworkPalette
import app.musique.ui.PopupSpec
import app.musique.ui.ThemeMode
import app.musique.ui.components.GlobalPopupHost
import app.musique.ui.components.navigation.MusiqueTabBar
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.statusBars
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.fillMaxWidth
import app.musique.ui.components.navigation.BottomChromeBlur
import app.musique.ui.components.navigation.pageBackdropSource
import app.musique.ui.components.navigation.rememberPageBackdrop
import app.musique.ui.components.navigation.NavDestination
import app.musique.ui.components.navigation.NavigationRoot
import app.musique.ui.components.navigation.currentOr
import app.musique.ui.components.navigation.Route
import app.musique.ui.components.player.MiniPlayer
import app.musique.ui.components.player.PlayerSheet
import app.musique.ui.components.player.behindPlayerSheet
import app.musique.ui.components.player.QueueBottomSheet
import app.musique.ui.components.player.rememberPlayerSheetState
import app.musique.ui.components.player.rememberQueueBottomSheetState
import app.musique.ui.notifications.InAppNotificationHost
import app.musique.ui.screens.OnboardingScreen
import app.musique.ui.screens.player.PlayerContent
import app.musique.ui.viewmodel.MainViewModel
import app.musique.ui.viewmodel.OnboardingViewModel
import app.musique.ui.viewmodel.bottomsheet.AddToPlaylistViewModel
import app.musique.ui.viewmodel.bottomsheet.AddToWidgetViewModel
import app.musique.ui.viewmodel.bottomsheet.CreatePlaylistViewModel
import app.musique.ui.viewmodel.bottomsheet.PlaybackDevicesViewModel
import app.musique.ui.viewmodel.player.MiniPlayerViewModel
import app.musique.ui.viewmodel.player.MultiQueueViewModel
import app.musique.ui.viewmodel.player.PlayerViewModel
import app.musique.ui.viewmodel.player.QueueViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject
    lateinit var authManager: AuthManager

    @Inject
    lateinit var volumeController: VolumeController

    @Inject
    lateinit var appUpdater: AppUpdater

    @Inject
    lateinit var listeningTracker: app.musique.core.history.ListeningTracker

    private val deepLinkFlow = MutableSharedFlow<Uri>(extraBufferCapacity = 1)

    @Volatile
    private var assistContentRoute: Route? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val handled = super.onKeyDown(keyCode, event)
            volumeController.onAndroidVolumeChanged()
            handled
        } else {
            super.onKeyDown(keyCode, event)
        }
    }

    data object MainActivity {
        val LocalSharedTransitionScope =
            compositionLocalOf<SharedTransitionScope> { error("No scope provided") }
        val LocalAnimatedVisibilityScope =
            compositionLocalOf<AnimatedVisibilityScope> { error("No scope provided") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            GlobalPopupController.show(PopupSpec.NotificationPermission)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        ) {
            GlobalPopupController.show(PopupSpec.BatteryOptimization)
        }

        volumeController.start()
        appUpdater.checkOnLaunch()
        listeningTracker.start()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Dark only: light status and navigation bar icons whatever the system theme is.
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        intent?.data?.let {
            deepLinkFlow.tryEmit(it)
        }

        setContent {
            val mainViewModel: MainViewModel = hiltViewModel()

            App(mainViewModel)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        intent.data?.let {
            deepLinkFlow.tryEmit(it)
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
    @Composable
    fun App(
        viewModel: MainViewModel,
    ) {
        val startRoute = Route.HomeScreen

        val backStack = rememberNavBackStack(startRoute)
        // Owns the per-entry ViewModelStores of detail screens; lives above both NavigationRoot
        // call sites so the stores survive orientation layout switches.
        val entryViewModelStoreProvider = rememberViewModelStoreProvider()

        LaunchedEffect(Unit) {
            deepLinkFlow.collect { uri ->
                val path = uri.lastPathSegment?.lowercase() ?: ""
                if (path.endsWith(".outify")) {
                    PendingBackupImport.offer(uri)
                    backStack.add(Route.MiscSettings)
                } else {
                    parseDeepLinkUriToNavKey(uri)?.let { navKey ->
                        backStack.add(navKey)
                    }
                }
            }
        }

        val homeLabel = stringResource(R.string.nav_home)
        val libraryLabel = stringResource(R.string.nav_library)
        val searchLabel = stringResource(R.string.nav_search)
        val routes = listOf(
            NavDestination("home", homeLabel, Route.HomeScreen) { selected ->
                Icon(
                    if (selected) Icons.Filled.Home else Icons.Outlined.Home,
                    contentDescription = null
                )
            },
            NavDestination("library", libraryLabel, Route.LibraryScreen) { selected ->
                Icon(
                    if (selected) Icons.Filled.LibraryMusic else Icons.Outlined.LibraryMusic,
                    contentDescription = null
                )
            },
            NavDestination("search", searchLabel, Route.SearchScreen) { selected ->
                Icon(
                    if (selected) Icons.Filled.Search else Icons.Outlined.Search,
                    contentDescription = null
                )
            },
        )

        val currentRoute = backStack.currentOr(startRoute)

        SideEffect {
            assistContentRoute = currentRoute as? Route
        }

        val selectedId = when (currentRoute) {
            Route.HomeScreen, is Route.HomeSectionScreen -> "home"
            Route.LibraryScreen, is Route.LikedScreen, is Route.LibraryFolderScreen, Route.YourEpisodesScreen -> "library"
            Route.SearchScreen, is Route.BrowseCategoryScreen, is Route.BrowseSectionScreen -> "search"
            is Route.ArtistScreen -> "detail_artist"
            is Route.AlbumScreen, is Route.TrackScreen -> "detail_album"
            is Route.PlaylistScreen -> "detail_playlist"
            is Route.ProfileScreen -> "detail_profile"
            is Route.ShowScreen -> "detail_show"
            else -> null
        }

        val sheetState = rememberQueueBottomSheetState()

        val queueViewModel: QueueViewModel = hiltViewModel()
        val multiQueueViewModel: MultiQueueViewModel = hiltViewModel()
        val miniPlayerViewModel: MiniPlayerViewModel = hiltViewModel()
        val playerViewModel: PlayerViewModel = hiltViewModel()
        val addToPlaylistViewModel: AddToPlaylistViewModel = hiltViewModel()
        val createPlaylistViewModel: CreatePlaylistViewModel = hiltViewModel()
        val playbackDevicesViewModel: PlaybackDevicesViewModel = hiltViewModel()
        val addToWidgetViewModel: AddToWidgetViewModel = hiltViewModel()

        val playerSheetState = rememberPlayerSheetState()
        val playerListState = rememberLazyListState()
        val scope = rememberCoroutineScope()

        val interfaceSettings by viewModel
            .interfaceSettings
            .collectAsState(initial = InterfaceSettings())

        val trackSwipeSettings by viewModel.swipeSettings.collectAsState(initial = interfaceSettings.gestureSettings)
        val currentAudio by viewModel.currentAudio.collectAsState(initial = null)

        val density = LocalDensity.current
        val fixedDensity = Density(density.density, fontScale = interfaceSettings.fontScale)

        val themeMode =
            if (interfaceSettings.dynamicTheme) ThemeMode.DYNAMIC_ALBUM else if (interfaceSettings.dynamicSystem) ThemeMode.DYNAMIC_SYSTEM else ThemeMode.STATIC

        var lastDetailRoute by remember { mutableStateOf<Route?>(null) }
        LaunchedEffect(currentRoute) {
            when (currentRoute) {
                is Route.ArtistScreen,
                is Route.AlbumScreen,
                is Route.PlaylistScreen,
                is Route.TrackScreen,
                is Route.ProfileScreen,
                is Route.ShowScreen -> lastDetailRoute = currentRoute

                else -> {}
            }
        }

        val detailLabel = when (lastDetailRoute) {
            is Route.ArtistScreen -> stringResource(R.string.nav_detail_artist)
            is Route.AlbumScreen, is Route.TrackScreen -> stringResource(R.string.nav_detail_album)
            is Route.PlaylistScreen -> stringResource(R.string.nav_detail_playlist)
            is Route.ProfileScreen -> stringResource(R.string.nav_detail_profile)
            is Route.ShowScreen -> stringResource(R.string.nav_detail_show)
            else -> null
        }

        val detailDestination = remember(lastDetailRoute, detailLabel) {
            lastDetailRoute?.let { route ->
                val label = detailLabel ?: return@let null
                val (id, icons) = when (route) {
                    is Route.ArtistScreen -> "detail_artist" to (Icons.Outlined.Person to Icons.Filled.Person)
                    is Route.AlbumScreen,
                    is Route.TrackScreen -> "detail_album" to (Icons.Outlined.Album to Icons.Filled.Album)

                    is Route.PlaylistScreen -> "detail_playlist" to (
                        Icons.AutoMirrored.Outlined.QueueMusic to Icons.AutoMirrored.Filled.QueueMusic
                        )

                    is Route.ProfileScreen -> "detail_profile" to (
                        Icons.Outlined.AccountCircle to Icons.Filled.AccountCircle
                        )

                    is Route.ShowScreen -> "detail_show" to (Icons.Outlined.Podcasts to Icons.Filled.Podcasts)
                    else -> return@let null
                }
                NavDestination(id, label, route) { selected ->
                    Icon(if (selected) icons.second else icons.first, contentDescription = null)
                }
            }
        }

        val allRoutes = remember(
            detailDestination,
            interfaceSettings.showNavbarHistory,
            interfaceSettings.navbarHistoryOnEnd
        ) {
            if (detailDestination != null && interfaceSettings.showNavbarHistory) {
                if (interfaceSettings.navbarHistoryOnEnd) routes + detailDestination
                else listOf(detailDestination) + routes
            } else routes
        }

        val onboardingViewModel: OnboardingViewModel = hiltViewModel()
        val onboardingComplete by onboardingViewModel.isComplete.collectAsStateWithLifecycle()

        val nowPlayingPalette = rememberArtworkPalette(
            currentAudio?.getCover(CoverSize.SMALL)?.let { ALBUM_COVER_URL + it.uri }
        )

        MusiqueTheme(
            audio = currentAudio,
            themeMode = themeMode,
            staticAccentColor = interfaceSettings.accentColor,
            pureBlack = interfaceSettings.pureBlack,
            highContrastCompat = interfaceSettings.highContrastCompat,
            darkTheme = true,
            content = {
                if (!onboardingComplete) {
                    OnboardingScreen(viewModel = onboardingViewModel)
                } else {
                    UpdatePrompt(appUpdater)
                    CompositionLocalProvider(
                        LocalDensity provides fixedDensity
                    ) {
                        SharedTransitionLayout {
                            CompositionLocalProvider(
                                LocalSharedTransitionScope provides this,
                                LocalSwipeGestureSettings provides trackSwipeSettings,
                                LocalEpisodeSwipeActionHandler provides viewModel.episodeSwipeActionHandler,
                                LocalSwipeActionHandler provides viewModel.swipeActionHandler,
                                LocalUiSettings provides interfaceSettings,
                                LocalNowPlayingPalette provides nowPlayingPalette,
                            ) {
                                Scaffold { innerPadding ->
                                    val context = LocalContext.current
                                    val view = LocalView.current
                                    val isLandscapeLayout =
                                        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(bottom = if(interfaceSettings.showSystemNavigationPadding) innerPadding.calculateBottomPadding() else 0.dp)
                                            .consumeWindowInsets(WindowInsets(bottom = innerPadding.calculateBottomPadding()))
                                    ) {
                                        // The gesture inset the floating chrome still has to clear: zero when the
                                        // box above already pads for it.
                                        val navBarInset =
                                            if (interfaceSettings.showSystemNavigationPadding) 0.dp
                                            else innerPadding.calculateBottomPadding()
                                        val notificationPaddingBottom by animateDpAsState(
                                            targetValue = navBarInset + MusiqueDimens.notificationGap +
                                                if (currentAudio != null && !isLandscapeLayout) MusiqueDimens.miniPlayerTotalHeight
                                                else MusiqueDimens.tabBarTotalHeight,
                                            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                                            label = "notificationPaddingBottom"
                                        )

                                        val pageBackdrop = rememberPageBackdrop()
                                        if (!isLandscapeLayout) {
                                            NavigationRoot(
                                                backStack,
                                                entryViewModelStoreProvider = entryViewModelStoreProvider,
                                                modifier = Modifier
                                                    .matchParentSize()
                                                    .pageBackdropSource(pageBackdrop)
                                                    .behindPlayerSheet(
                                                        playerSheetState,
                                                        enabled = currentAudio != null
                                                    ),
                                            )
                                            // The page goes soft and dark under the opaque mini player and tab bar.
                                            val chromeBlurHeight by animateDpAsState(
                                                targetValue = navBarInset + 56.dp +
                                                    if (currentAudio != null) MusiqueDimens.miniPlayerTotalHeight
                                                    else MusiqueDimens.tabBarTotalHeight,
                                                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                                                label = "chromeBlurHeight"
                                            )
                                            val chromeVisible by remember(playerSheetState) {
                                                derivedStateOf { playerSheetState.progress < 0.99f }
                                            }
                                            BottomChromeBlur(
                                                backdrop = pageBackdrop,
                                                height = chromeBlurHeight,
                                                active = chromeVisible,
                                                modifier = Modifier.align(Alignment.BottomCenter),
                                            )
                                        }

                                        PredictiveBackHandler(enabled = playerSheetState.isExpanded) { progress ->
                                            val collapsedOffset =
                                                playerSheetState.collapsedOffset
                                            var previousOffset = 0f

                                            try {
                                                progress.collect { backEvent ->
                                                    val targetOffset = backEvent.progress * collapsedOffset
                                                    val delta = targetOffset - previousOffset
                                                    playerSheetState.draggableState.dispatchRawDelta(delta)
                                                    previousOffset = targetOffset
                                                }

                                                scope.launch { playerSheetState.collapse() }
                                            } catch (e: CancellationException) {
                                                scope.launch { playerSheetState.expand() }
                                            }
                                        }

                                        InAppNotificationHost(
                                            modifier = Modifier.matchParentSize(),
                                            maxWidthFraction = 0.92f,
                                            hostPaddingBottom = notificationPaddingBottom
                                        )

                                        GlobalPopupHost(
                                            backStack = backStack,
                                            addToQueue = { viewModel.addToQueue(it.toUriString()) },
                                            playNext = { viewModel.playNext(it.toUriString()) },
                                            startRadio = { viewModel.startRadio(it) },
                                            openRadio = {
                                                viewModel.openRadio(it) { uri ->
                                                    backStack.add(Route.PlaylistScreen(uri))
                                                }
                                            },
                                            addToPlaylist = { viewModel.addToPlaylist(it) },
                                            toggleLike = { viewModel.favorite(it.toUriString()) },

                                            addToPlaylistViewModel = addToPlaylistViewModel,
                                            createPlaylistViewModel = createPlaylistViewModel,
                                            playbackDevicesViewModel = playbackDevicesViewModel,
                                            addToWidgetViewModel = addToWidgetViewModel,
                                        )

                                        val onShowClick: (Episode?) -> Unit = onShowClick@{
                                            if (it == null) return@onShowClick
                                            val showUri = it.showUri
                                            if (showUri.isNotBlank()) {
                                                backStack.add(Route.ShowScreen(showUri))
                                            } else {
                                                scope.launch {
                                                    val details = withContext(Dispatchers.IO) {
                                                        runCatching {
                                                            viewModel.getEpisodeDetails(it.id)
                                                        }.getOrNull()
                                                    }
                                                    if (details != null && details.showUri.isNotBlank()) {
                                                        backStack.add(Route.ShowScreen(details.showUri))
                                                    }
                                                }
                                            }

                                            scope.launch {
                                                playerSheetState.collapse()
                                            }
                                        }

                                        if (isLandscapeLayout) {
                                            Row(modifier = Modifier.fillMaxSize()) {
                                                Box(
                                                    modifier = Modifier
                                                        .weight(3f)
                                                        .fillMaxHeight()
                                                ) {
                                                    PlayerContent(
                                                        viewModel = playerViewModel,
                                                        expansionFractionProvider = { 1f },
                                                        listState = playerListState,
                                                        paddingValues = innerPadding,
                                                        onShowQueue = { sheetState.show() },
                                                        onArtistClick = {
                                                            backStack.add(Route.ArtistScreen(it.uri))
                                                            scope.launch {
                                                                playerSheetState.collapse()
                                                            }
                                                        },
                                                        onShowClick = onShowClick,
                                                        modifier = Modifier.fillMaxSize()
                                                    )
                                                }

                                                Box(
                                                    modifier = Modifier
                                                        .weight(7f)
                                                        .fillMaxHeight()
                                                ) {
                                                    NavigationRoot(
                                                        backStack = backStack,
                                                        entryViewModelStoreProvider = entryViewModelStoreProvider,
                                                        modifier = Modifier.fillMaxSize(),
                                                        bottomPadding = MusiqueDimens.tabBarTotalHeight
                                                    )

                                                    InAppNotificationHost(
                                                        modifier = Modifier.fillMaxSize(),
                                                        maxWidthFraction = 0.92f,
                                                        hostPaddingBottom = notificationPaddingBottom
                                                    )

                                                    MusiqueTabBar(
                                                        items = allRoutes,
                                                        selectedId = selectedId,
                                                        onItemSelected = { item ->
                                                            if (backStack.last() != item.route) backStack.add(
                                                                item.route
                                                            )
                                                        },
                                                        showSelectedLabel = interfaceSettings.navbarShowLabel,
                                                        modifier = Modifier.align(Alignment.BottomCenter)
                                                    )
                                                }
                                            }
                                        } else {
                                            // Portrait mode. The tab bar sits under the sheet and slides away
                                            // with the open progress; it leaves composition once fully covered.
                                            val sheetFullyOpen by remember(playerSheetState) {
                                                derivedStateOf { playerSheetState.progress >= 0.99f }
                                            }
                                            val showBottomNav = currentAudio == null || !sheetFullyOpen

                                            if (showBottomNav) {
                                                MusiqueTabBar(
                                                    items = allRoutes,
                                                    selectedId = selectedId,
                                                    onItemSelected = { item ->
                                                        if (backStack.last() != item.route) backStack.add(
                                                            item.route
                                                        )
                                                    },
                                                    showSelectedLabel = interfaceSettings.navbarShowLabel,
                                                    modifier = Modifier
                                                        .align(Alignment.BottomCenter)
                                                        .graphicsLayer {
                                                            val progress =
                                                                if (currentAudio == null) 0f else playerSheetState.progress
                                                            translationY = size.height * progress
                                                            alpha = 1f - (progress * 2f).coerceIn(0f, 1f)
                                                        },
                                                )
                                            }

                                            AnimatedVisibility(
                                                visible = currentAudio != null,
                                                enter = slideInVertically(
                                                    initialOffsetY = { fullHeight -> fullHeight }
                                                ),
                                                exit = slideOutVertically(
                                                    targetOffsetY = { fullHeight -> fullHeight }
                                                ),
                                                modifier = Modifier
                                                    .align(Alignment.BottomCenter)
                                            ) {
                                                PlayerSheet(
                                                    sheetState = playerSheetState,
                                                    listState = playerListState,
                                                    miniPlayerHeight = MusiqueDimens.miniPlayerHeight,
                                                    collapsedBottomInset = MusiqueDimens.miniPlayerBottomInset + navBarInset,
                                                    miniContent = {
                                                        MiniPlayer(
                                                            viewModel = miniPlayerViewModel,
                                                            onDismiss = {
                                                                miniPlayerViewModel.setAudio(null)
                                                            },
                                                            sheetState = playerSheetState,
                                                            onClick = {
                                                                scope.launch {
                                                                    Haptics.toggle(context, view)
                                                                    playerSheetState.expand()
                                                                }
                                                            }
                                                        )
                                                    },
                                                    fullContent = { progress ->
                                                        PlayerContent(
                                                            viewModel = playerViewModel,
                                                            expansionFractionProvider = progress,
                                                            listState = playerListState,
                                                            paddingValues = innerPadding,
                                                            onShowQueue = {
                                                                sheetState.show()
                                                            },
                                                            queueContent = { queueModifier ->
                                                                QueueBottomSheet(
                                                                    sheetState = sheetState.sheetState,
                                                                    viewModel = queueViewModel,
                                                                    multiQueueViewModel = multiQueueViewModel,
                                                                    onArtistClick = {
                                                                        backStack.add(Route.ArtistScreen(it.uri))
                                                                        scope.launch { playerSheetState.collapse() }
                                                                    },
                                                                    onArtworkClick = {
                                                                        val albumUri = it.album?.uri
                                                                        backStack.add(
                                                                            if (albumUri != null) Route.AlbumScreen(albumUri)
                                                                            else Route.TrackScreen(it.uri)
                                                                        )
                                                                        scope.launch { playerSheetState.collapse() }
                                                                    },
                                                                    onDismissRequest = {},
                                                                    inline = true,
                                                                    modifier = queueModifier,
                                                                )
                                                            },
                                                            onArtistClick = {
                                                                backStack.add(Route.ArtistScreen(it.uri))
                                                                scope.launch {
                                                                    playerSheetState.collapse()
                                                                }
                                                            },
                                                            onShowClick = onShowClick,
                                                            modifier = Modifier
                                                                .fillMaxSize()
                                                        )
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }

                                if (sheetState.visible.value) {
                                    QueueBottomSheet(
                                        sheetState = sheetState.sheetState,
                                        viewModel = queueViewModel,
                                        multiQueueViewModel = multiQueueViewModel,
                                        onArtistClick = {
                                            backStack.add(Route.ArtistScreen(it.uri))
                                        },
                                        onArtworkClick = {
                                            val albumUri = it.album?.uri
                                            if (albumUri != null) {
                                                backStack.add(Route.AlbumScreen(albumUri))
                                            } else {
                                                backStack.add(Route.TrackScreen(it.uri))
                                            }
                                        },
                                        onDismissRequest = {
                                            sheetState.hide()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            })
    }

    override fun onProvideAssistContent(outContent: AssistContent) {
        super.onProvideAssistContent(outContent)
        val uri = when (val route = assistContentRoute) {
            is Route.ArtistScreen -> route.artistUri.toAssistContentUri("artist")
            is Route.AlbumScreen -> route.albumUri.toAssistContentUri("album")
            is Route.PlaylistScreen -> route.playlistUri.toAssistContentUri("playlist")
            is Route.ShowScreen -> route.showUri.toAssistContentUri("show")
            is Route.TrackScreen -> route.trackUri.toAssistContentUri("track")
            is Route.LikedScreen -> "https://open.spotify.com/collection/tracks"
            else -> null
        }
        uri?.let { outContent.webUri = it.toUri() }
    }

    private fun String.toAssistContentUri(type: String): String {
        if (this.startsWith("https://open.spotify.com/")) return this
        val id = this.substringAfterLast(":")
        return "https://open.spotify.com/$type/$id"
    }

    suspend fun parseDeepLinkUriToNavKey(uri: Uri): NavKey? {
        // Jam invites: open.spotify.com/(intl-xx/)socialsession/{token} and spotify:socialsession:{token}.
        if (uri.toString().contains("socialsession", ignoreCase = true)) {
            app.musique.core.jam.JamLinks.tokenIn(uri.toString())?.let { token ->
                GlobalPopupController.show(PopupSpec.JamJoin(token))
                return null
            }
        }
        // https://spotify.link/{shortcode} - resolve the invite to a Jam token.
        if (uri.host == "spotify.link" && (uri.scheme == "https" || uri.scheme == "http")) {
            val token = withContext(Dispatchers.IO) { JamNative.extractToken(uri.toString()) }
            if (!token.isNullOrBlank()) {
                GlobalPopupController.show(PopupSpec.JamJoin(token))
                return null
            }
            // Not a Jam: Blend invites and shared pages come as short links too.
            val resolved = withContext(Dispatchers.IO) { SpotifyLinkResolver.resolve(uri.toString()) }
            return resolved?.let { parseDeepLinkUriToNavKey(it.toUri()) }
        }

        // spotify:x:y (opaque)
        if (uri.scheme == "spotify" && uri.host == null) {
            val ssp = uri.schemeSpecificPart ?: return null
            val parts = ssp.split(":")
            if (parts.firstOrNull() == "blend") {
                return Route.BlendScreen(parts.drop(1).lastOrNull { it.isNotBlank() && it != "invitation" })
            }
            if (parts.size == 2) {
                val type = parts[0]

                return when (type) {
                    "album" -> Route.AlbumScreen(uri.toString())
                    "artist" -> Route.ArtistScreen(uri.toString())
                    "track" -> Route.TrackScreen(uri.toString())
                    "playlist" -> Route.PlaylistScreen(uri.toString())
                    "user" -> Route.ProfileScreen(uri.toString())
                    else -> null
                }
            }
        }

        // spotify://x/y
        if (uri.scheme == "spotify" && uri.host != null) {
            val id = uri.lastPathSegment ?: return null
            val internalUri = "spotify:${uri.host}:$id"
            return when (uri.host) {
                "album" -> Route.AlbumScreen(internalUri)
                "artist" -> Route.ArtistScreen(internalUri)
                "track" -> Route.TrackScreen(internalUri)
                "playlist" -> Route.PlaylistScreen(internalUri)
                "user" -> Route.ProfileScreen(internalUri)
                else -> null
            }
        }

        // https://open.spotify.com/x/y
        if (uri.scheme == "https" && uri.host == "open.spotify.com") {
            if (uri.pathSegments.firstOrNull() == "blend") {
                return Route.BlendScreen(SpotifyLinkResolver.blendInvitationId(uri))
            }
            val segments = uri.pathSegments
            if (segments.size >= 2) {
                val type = segments[0]
                val id = segments[1]
                val internalUri = "spotify:$type:$id"

                return when (type) {
                    "album" -> Route.AlbumScreen(internalUri)
                    "artist" -> Route.ArtistScreen(internalUri)
                    "track" -> Route.TrackScreen(internalUri)
                    "playlist" -> Route.PlaylistScreen(internalUri)
                    "user" -> Route.ProfileScreen(internalUri)
                    "socialsession" -> {
                        println("social session: $type $id = ${uri.pathSegments}")
                        GlobalPopupController.show(PopupSpec.JamJoin(id))
                        null
                    }
                    else -> null
                }
            }
        }

        return null
    }
}