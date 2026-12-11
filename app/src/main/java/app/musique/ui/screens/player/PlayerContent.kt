package app.musique.ui.screens.player

import app.musique.ui.components.jam.JamNowPlayingBanner
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.gestures.scrollable
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.core.model.Artist
import app.musique.core.model.CoverSize
import app.musique.core.model.Episode
import app.musique.core.model.getCover
import app.musique.playback.model.RepeatMode
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.SmartImage
import app.musique.ui.components.navigation.Route
import app.musique.ui.lyrics.SyncedLyricsView
import app.musique.ui.model.player.PlayerAction
import app.musique.ui.theme.LocalNowPlayingPalette
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.MusiqueMotion
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.viewmodel.player.PlaybackContextLabel
import app.musique.ui.viewmodel.player.PlayerViewModel
import app.musique.ui.viewmodel.bottomsheet.LyricsViewModel
import kotlinx.coroutines.delay

/** How long the lyrics mode controls stay up after the last interaction while playing. */
private const val ControlsIdleMs = 3_000L
/** Height of the lyrics mode header row (thumbnail, title, buttons). */
private val LyricsHeaderHeight = 72.dp

@Composable
fun PlayerContent(
    viewModel: PlayerViewModel,
    expansionFractionProvider: () -> Float,
    onShowQueue: () -> Unit,
    onArtistClick: (Artist) -> Unit,
    onShowClick: (Episode?) -> Unit,
    listState: LazyListState,
    paddingValues: PaddingValues,
    modifier: Modifier = Modifier,
    onOpenRoute: (Route) -> Unit,
    onCollapse: (() -> Unit)? = null,
    queuePlayback: NowPlayingQueueViewModel,
) {
    val audio by viewModel.currentAudio.collectAsState()
    val isPlaying by viewModel.isPlaying.collectAsState()
    val isLiked by viewModel.isLiked.collectAsState()
    val uiState by viewModel.uiState.collectAsState()
    val elapsedMs by viewModel.positionMs.collectAsStateWithLifecycle()
    val forwardMilliseconds by viewModel.forwardMilliseconds.collectAsState(15_000)
    val contextLabel by viewModel.playbackContextLabel.collectAsStateWithLifecycle()
    val bitrateKbps by viewModel.audioBitrateKbps.collectAsStateWithLifecycle()
    val isRemote by viewModel.isRemotePlayback.collectAsStateWithLifecycle()
    val canvasUrl by viewModel.canvasUrl.collectAsStateWithLifecycle()
    val playback by viewModel.state.collectAsStateWithLifecycle()
    val isShuffling by viewModel.isShuffling.collectAsStateWithLifecycle()
    val repeatMode by viewModel.repeatMode.collectAsStateWithLifecycle(RepeatMode.NONE)
    val queueSnapshot by queuePlayback.snapshot.collectAsStateWithLifecycle()
    val queueAudio by queuePlayback.audio.collectAsStateWithLifecycle()
    val smartContext by queuePlayback.smartContext.collectAsStateWithLifecycle()
    val shuffleBusy by queuePlayback.busy.collectAsStateWithLifecycle()
    val queueError by queuePlayback.error.collectAsStateWithLifecycle()
    val details: NowPlayingDetailsViewModel = hiltViewModel()
    val localContextUri by details.localContextUri.collectAsStateWithLifecycle(null)
    val artistInfo by details.artist.collectAsStateWithLifecycle()
    val credits by details.credits.collectAsStateWithLifecycle()
    val following by details.following.collectAsStateWithLifecycle()
    val lyricsViewModel: LyricsViewModel = hiltViewModel(key = "now-playing-lyrics")
    val lyrics by lyricsViewModel.lyrics.collectAsStateWithLifecycle()
    val lyricsTrack by lyricsViewModel.displayedTrack.collectAsStateWithLifecycle()
    val romanize by lyricsViewModel.shouldRomanize.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val smartShuffleUnavailable = stringResource(R.string.queue_smart_shuffle_unavailable)
    LaunchedEffect(queueError) {
        if (queueError == QueueOperationError.SMART_SHUFFLE) {
            android.widget.Toast.makeText(context, smartShuffleUnavailable, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    val palette = LocalNowPlayingPalette.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isEpisode = audio?.isEpisode() ?: false
    val track = audio?.sourceTrack
    val artist = audio?.artists?.firstOrNull()
    LaunchedEffect(details, artist?.uri) { details.loadArtist(artist?.uri) }
    LaunchedEffect(details, track?.uri) { details.loadCredits(track?.uri) }
    LaunchedEffect(lyricsViewModel) { lyricsViewModel.followNowPlaying() }

    var lyricsMode by rememberSaveable { mutableStateOf(false) }
    val canShowLyrics = !isEpisode && track != null
    LaunchedEffect(canShowLyrics) { if (!canShowLyrics) lyricsMode = false }
    BackHandler(enabled = lyricsMode) { lyricsMode = false }
    val artworkUrl = audio?.getCover(CoverSize.LARGE)?.uri?.let { if (it.startsWith("https://")) it else ALBUM_COVER_URL + it }
    val source = nowPlayingSource(if (isRemote) playback.remoteContextUri else localContextUri, audio)
    val contextName = when (val label = contextLabel) {
        PlaybackContextLabel.LikedSongs -> stringResource(R.string.common_liked_songs)
        is PlaybackContextLabel.Named -> label.title
        null -> track?.album?.name ?: audio?.showName
    }
    val qualityLabel = bitrateKbps?.let { stringResource(R.string.player_audio_quality_ogg, it) }

    val onMoreClick: (() -> Unit)? = track?.let { t ->
        { GlobalPopupController.show(PopupSpec.TrackInfo(t, isLiked = isLiked, nowPlaying = true)) }
    }
    val onToggleFavorite: (() -> Unit)? = track?.let { t ->
        {
            if (isLiked) GlobalPopupController.show(PopupSpec.AddToPlaylist(listOf(t)))
            else viewModel.toggleFavorite()
        }
    }

    val chrome = PlayerChrome(
        header = { headerModifier ->
            NowPlayingHeader(
                source = source,
                contextName = contextName,
                onOpenContext = source?.route?.let { route -> { onOpenRoute(route) } }
                    ?: if (isEpisode) ({ onShowClick(audio?.sourceEpisode) }) else null,
                onCollapse = onCollapse,
                onMore = onMoreClick,
                modifier = headerModifier,
            )
        },
        titleRow = { compact, rowModifier ->
            Column(rowModifier) {
                if (!compact) JamNowPlayingBanner(Modifier.padding(bottom = 10.dp))
                NowPlayingTitleRow(
                    audio = audio,
                    isLiked = isLiked,
                    isPlaying = isPlaying,
                    expansionFractionProvider = expansionFractionProvider,
                    onArtistClick = onArtistClick,
                    onShowClick = onShowClick,
                    onToggleFavorite = onToggleFavorite,
                    compact = compact,
                    modifier = Modifier,
                )
            }
        },
        speedControl = {
            if (isEpisode) {
                PlaybackSpeedControl(
                    currentSpeed = uiState.playbackSpeed,
                    onSpeedChange = viewModel::setPlaybackSpeed,
                )
            }
        },
        scrubber = {
            NowPlayingScrubber(
                elapsedMs = elapsedMs,
                durationMs = audio?.duration ?: 0L,
                isPlaying = isPlaying,
                qualityLabel = qualityLabel,
                onSeek = { viewModel.onAction(PlayerAction.SeekTo(it)) },
            )
        },
        transport = { height ->
            val canSeek = isEpisode && forwardMilliseconds > 0
            NowPlayingTransport(
                isAudioSet = audio != null,
                isBuffering = uiState.isBuffering,
                isPlaying = isPlaying,
                onPrevious = { viewModel.onAction(PlayerAction.Previous) },
                onNext = { viewModel.onAction(PlayerAction.Next) },
                onPlayPause = { viewModel.onAction(PlayerAction.PlayPause) },
                onRewind = if (canSeek) {
                    {
                        val position = (elapsedMs - forwardMilliseconds).coerceAtLeast(0)
                        viewModel.onAction(PlayerAction.SeekTo(position))
                    }
                } else null,
                onForward = if (canSeek) {
                    {
                        val position = (elapsedMs + forwardMilliseconds).coerceAtMost(uiState.totalLengthMs)
                        viewModel.onAction(PlayerAction.SeekTo(position))
                    }
                } else null,
                height = height,
                shuffle = if (!isEpisode && audio != null) ({
                    ShuffleButton(isShuffling, smartContext != null, !shuffleBusy, queuePlayback::toggleShuffle)
                }) else null,
                repeat = if (!isEpisode && audio != null) ({
                    RepeatButton(repeatMode) { viewModel.onAction(PlayerAction.RepeatToggle) }
                }) else null,
            )
        },
        drawer = { bottomInset ->
            NowPlayingDrawer(
                showLyricsButton = canShowLyrics,
                lyricsActive = lyricsMode,
                isRemotePlayback = isRemote,
                onLyricsClick = { lyricsMode = !lyricsMode },
                onDevicesClick = viewModel::openDevices,
                onQueueClick = onShowQueue,
                onShareClick = audio?.takeIf { it.uri.startsWith("spotify:track:") || it.uri.startsWith("spotify:episode:") }
                    ?.let { media -> { shareNowPlaying(context, media) } },
                bottomInset = bottomInset,
            )
        },
    )

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val viewportHeight = maxHeight

        // The room runs on under the gesture bar: the sheet stops at the navigation inset, and
        // whatever sat behind it showed through as a lighter strip.
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        NowPlayingBackdrop(
            palette = palette,
            isPlaying = isPlaying,
            artworkUrl = artworkUrl,
            modifier = Modifier.layout { measurable, constraints ->
                val extra = navBottom.roundToPx()
                val height = constraints.maxHeight + extra
                val placeable = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
                layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, 0) }
            },
        )

        if (isLandscape) {
            LandscapeNowPlaying(
                chrome = chrome,
                artworkUrl = artworkUrl,
                isPlaying = isPlaying,
                lyricsMode = lyricsMode,
                onExitLyrics = { lyricsMode = false },
                paddingValues = paddingValues,
            )
        } else {
            // A 1dp lead item lets lyrics mode park the list off its first item, so the sheet's
            // drag-to-dismiss doesn't take lyrics scrolls before the lyrics list sees them.
            LaunchedEffect(lyricsMode) {
                if (lyricsMode) listState.scrollToItem(1) else listState.scrollToItem(0)
            }
            LazyColumn(
                state = listState,
                userScrollEnabled = !lyricsMode,
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "lead") { Spacer(Modifier.height(1.dp)) }
                item(key = "player") {
                    PortraitNowPlaying(
                        chrome = chrome,
                        artworkUrl = artworkUrl,
                        canvasUrl = canvasUrl,
                        isPlaying = isPlaying,
                        lyricsMode = lyricsMode,
                        onExitLyrics = { lyricsMode = false },
                        paddingValues = paddingValues,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(viewportHeight),
                    )
                }
                if (!lyricsMode) {
                    val info = artistInfo?.takeIf { it.uri == artist?.uri }
                    val trackCredits = credits?.takeIf { it.first == track?.uri }?.second
                    val preview = lyrics.takeIf { track != null && lyricsTrack?.uri == track.uri }.orEmpty()
                        .filter { it.text.isNotBlank() && !it.effectiveIsBackground }.take(4)
                    if (preview.isNotEmpty()) item(key = "lyrics") {
                        Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            NowPlayingCard(stringResource(R.string.now_playing_lyrics), { lyricsMode = true }) {
                                preview.forEach { line ->
                                    Text(
                                        if (romanize) line.roman ?: line.text else line.text,
                                        style = MusiqueType.cardTitle,
                                        color = MusiqueColors.textPrimary,
                                    )
                                }
                            }
                        }
                    }
                    if (info != null && artist != null) item(key = "artist") {
                        Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            NowPlayingArtistCard(info, following, { onArtistClick(artist) }, { details.toggleFollow(info.uri) })
                        }
                    }
                    if (trackCredits?.sections?.isNotEmpty() == true && track != null) item(key = "credits") {
                        Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            NowPlayingCreditsCard(trackCredits) { onOpenRoute(Route.TrackCreditsScreen(track.uri)) }
                        }
                    }
                    val next = queueSnapshot?.tracks?.firstOrNull()?.uri?.let(queueAudio::get)
                    if (next != null) item(key = "queue-preview") {
                        Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            NowPlayingQueuePreview(next, onShowQueue)
                        }
                    }
                    item(key = "bottom-inset") { Spacer(Modifier.height(paddingValues.calculateBottomPadding())) }
                }
            }
        }
    }
}

/** The pieces of Now Playing, shared by the portrait and landscape layouts. */
private class PlayerChrome(
    val header: @Composable (Modifier) -> Unit,
    val titleRow: @Composable (compact: Boolean, modifier: Modifier) -> Unit,
    val speedControl: @Composable () -> Unit,
    val scrubber: @Composable () -> Unit,
    val transport: @Composable (height: Dp) -> Unit,
    val drawer: @Composable (bottomInset: Dp) -> Unit,
)

/**
 * Lyrics mode controls auto hide: while playing they fade out after [ControlsIdleMs] without
 * interaction; a hand scroll, a background tap or pausing brings them back. Never hidden while
 * paused or outside lyrics mode.
 */
private class ControlsAutoHide {
    var visible by mutableStateOf(true)
    var userScrolling by mutableStateOf(false)
    var wakeCount by mutableIntStateOf(0)

    fun wake() {
        visible = true
        wakeCount++
    }
}

@Composable
private fun rememberControlsAutoHide(lyricsMode: Boolean, isPlaying: Boolean): ControlsAutoHide {
    val state = remember { ControlsAutoHide() }
    LaunchedEffect(lyricsMode, isPlaying, state.userScrolling, state.wakeCount) {
        if (!lyricsMode || !isPlaying || state.userScrolling) {
            state.visible = true
            return@LaunchedEffect
        }
        delay(ControlsIdleMs)
        state.visible = false
    }
    return state
}

@Composable
private fun PortraitNowPlaying(
    chrome: PlayerChrome,
    artworkUrl: String?,
    canvasUrl: String? = null,
    isPlaying: Boolean,
    lyricsMode: Boolean,
    onExitLyrics: () -> Unit,
    paddingValues: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val statusTop = paddingValues.calculateTopPadding()
    val bottomInset = paddingValues.calculateBottomPadding()
    val side = MusiqueDimens.playerHorizontalPadding

    val pausedFraction = remember { Animatable(if (isPlaying) 0f else 1f) }
    LaunchedEffect(isPlaying) { pausedFraction.animateTo(if (isPlaying) 0f else 1f, MusiqueMotion.artwork()) }
    val lyricsFraction = remember { Animatable(if (lyricsMode) 1f else 0f) }
    LaunchedEffect(lyricsMode) {
        lyricsFraction.animateTo(if (lyricsMode) 1f else 0f, spring(dampingRatio = 0.86f, stiffness = 360f))
    }

    val autoHide = rememberControlsAutoHide(lyricsMode, isPlaying)
    // Height of the bottom chrome with the controls showing; the lyrics keep clear of it.
    var bottomChromeHeight by remember { mutableStateOf(0.dp) }
    // Height of the drawer alone: when the controls auto hide, the lyrics extend down to it.
    var drawerHeight by remember { mutableStateOf(0.dp) }
    val lyricsBottomPadding by animateDpAsState(
        targetValue = if (autoHide.visible || drawerHeight == 0.dp) bottomChromeHeight else drawerHeight,
        animationSpec = MusiqueMotion.lyricScroll(),
        label = "lyricsBottomPadding",
    )

    val thumbX = 20.dp
    val thumbY = statusTop + 12.dp + (LyricsHeaderHeight - 12.dp - MusiqueDimens.lyricsCompactArtSize) / 2

    // Height of the title, scrubber, transport and drawer in artwork mode, for sizing the cover.
    var artworkChromeHeight by remember { mutableStateOf(0.dp) }
    if (!lyricsMode && autoHide.visible && bottomChromeHeight > 0.dp) artworkChromeHeight = bottomChromeHeight

    BoxWithConstraints(modifier = modifier) {
        // The cover fills the space down to the title (cropping its sides a little on tall screens,
        // as Cider does) instead of leaving an empty band between them.
        val artworkSize = if (artworkChromeHeight == 0.dp) maxWidth
        else (maxHeight - artworkChromeHeight + 28.dp).coerceIn(maxWidth, maxWidth * 1.22f)

        if (lyricsMode || lyricsFraction.value > 0.01f) {
            SyncedLyricsView(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = lyricsFraction.value },
                contentPadding = PaddingValues(
                    top = statusTop + LyricsHeaderHeight,
                    bottom = lyricsBottomPadding,
                ),
                onUserScrollingChange = { scrolling ->
                    autoHide.userScrolling = scrolling
                    if (scrolling) autoHide.wake()
                },
                onBackgroundTap = autoHide::wake,
            )
        }

        NowPlayingArtwork(
            artworkUrl = artworkUrl,
            // Lyrics shrink the cover to a thumbnail; a video there is just noise.
            canvasUrl = canvasUrl.takeIf { !lyricsMode },
            playing = isPlaying,
            fullSize = artworkSize,
            containerWidth = maxWidth,
            topInset = statusTop + 54.dp,
            pausedTopInset = statusTop + 56.dp,
            thumbX = thumbX,
            thumbY = thumbY,
            pausedFraction = { pausedFraction.value },
            lyricsFraction = { lyricsFraction.value },
        )

        // A wide, tall grab zone around the pill: drags go to the sheet as nested scroll, so the
        // handle is easy to catch with a thumb instead of a 36x4dp sliver.
        Box(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth(0.6f)
                .height(statusTop + 30.dp)
                .sheetDragHandle(),
        ) {
            SheetGrabber(Modifier.padding(top = statusTop + 6.dp))
        }
        if (!lyricsMode) chrome.header(Modifier.padding(top = statusTop + 8.dp).sheetDragHandle())

        AnimatedVisibility(
            visible = lyricsMode,
            enter = fadeIn(tween(220, delayMillis = 80)),
            exit = fadeOut(tween(120)),
            modifier = Modifier
                .padding(top = statusTop + 12.dp)
                .fillMaxWidth()
                .height(LyricsHeaderHeight - 12.dp)
                .sheetDragHandle(),
        ) {
            Box(Modifier.fillMaxSize()) {
                // Tapping the thumbnail goes back to the artwork.
                Box(
                    modifier = Modifier
                        .offset(x = thumbX)
                        .size(MusiqueDimens.lyricsCompactArtSize)
                        .align(Alignment.CenterStart)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onExitLyrics,
                        ),
                )
                chrome.titleRow(
                    true,
                    Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = thumbX + MusiqueDimens.lyricsCompactArtSize + 12.dp, end = 8.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged {
                    if (autoHide.visible) bottomChromeHeight = with(density) { it.height.toDp() }
                },
        ) {
            AnimatedVisibility(
                visible = !lyricsMode,
                enter = fadeIn(tween(220, delayMillis = 60)) + expandVertically(MusiqueMotion.sheet()),
                exit = fadeOut(tween(120)) + shrinkVertically(MusiqueMotion.sheet()),
            ) {
                Column(modifier = Modifier.padding(horizontal = side)) {
                    chrome.titleRow(false, Modifier)
                    Box(Modifier.padding(top = 8.dp)) { chrome.speedControl() }
                }
            }

            AnimatedVisibility(
                visible = autoHide.visible,
                enter = fadeIn(tween(120)) + slideInVertically(tween(120)) { with(density) { 10.dp.roundToPx() } },
                exit = fadeOut(tween(400, easing = FastOutSlowInEasing)) +
                    slideOutVertically(tween(400, easing = FastOutSlowInEasing)) { with(density) { 10.dp.roundToPx() } },
            ) {
                Column(
                    modifier = Modifier
                        .padding(horizontal = side)
                        .padding(top = 12.dp, bottom = 20.dp),
                ) {
                    chrome.scrubber()
                    Spacer(Modifier.height(18.dp))
                    chrome.transport(MusiqueDimens.transportHeight)
                }
            }

            Box(Modifier.onSizeChanged { drawerHeight = with(density) { it.height.toDp() } }) {
                chrome.drawer(bottomInset)
            }
        }


    }
}

@Composable
private fun LandscapeNowPlaying(
    chrome: PlayerChrome,
    artworkUrl: String?,
    isPlaying: Boolean,
    lyricsMode: Boolean,
    onExitLyrics: () -> Unit,
    paddingValues: PaddingValues,
) {
    val autoHide = rememberControlsAutoHide(lyricsMode, isPlaying)
    val artworkScale = remember { Animatable(if (isPlaying) 1f else 0.9f) }
    LaunchedEffect(isPlaying) { artworkScale.animateTo(if (isPlaying) 1f else 0.9f, MusiqueMotion.artwork()) }

    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (!lyricsMode) chrome.header(Modifier)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (lyricsMode) {
                Column(Modifier.fillMaxSize()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SmartImage(
                            url = artworkUrl,
                            shape = MusiqueShapes.artworkSmall,
                            modifier = Modifier
                                .size(MusiqueDimens.lyricsCompactArtSize)
                                .clickable(onClick = onExitLyrics),
                        )
                        Spacer(Modifier.size(12.dp))
                        chrome.titleRow(true, Modifier.weight(1f))
                    }
                    SyncedLyricsView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        onUserScrollingChange = { scrolling ->
                            autoHide.userScrolling = scrolling
                            if (scrolling) autoHide.wake()
                        },
                        onBackgroundTap = autoHide::wake,
                    )
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    SmartImage(
                        url = artworkUrl,
                        shape = MusiqueShapes.cardLarge,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .widthIn(max = 420.dp)
                            .aspectRatio(1f)
                            .graphicsLayer {
                                scaleX = artworkScale.value
                                scaleY = artworkScale.value
                            },
                    )
                    chrome.titleRow(false, Modifier)
                    chrome.speedControl()
                }
            }
        }

        AnimatedVisibility(
            visible = autoHide.visible,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(400)),
        ) {
            Column {
                chrome.scrubber()
                Spacer(Modifier.height(10.dp))
                chrome.transport(64.dp)
            }
        }

        chrome.drawer(0.dp)
    }
}

/**
 * Turns a region into a handle for the player sheet: vertical drags are offered to the sheet's
 * nested scroll connection (which pulls it down and settles it on release); taps still reach
 * whatever sits inside.
 */
@Composable
private fun Modifier.sheetDragHandle(): Modifier =
    scrollable(
        orientation = androidx.compose.foundation.gestures.Orientation.Vertical,
        state = androidx.compose.foundation.gestures.rememberScrollableState { 0f },
    )
