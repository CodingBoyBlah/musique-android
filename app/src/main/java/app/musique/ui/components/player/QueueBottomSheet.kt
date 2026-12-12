package app.musique.ui.components.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.Explicit
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RemoveCircle
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.core.model.Artist
import app.musique.core.model.CoverSize
import app.musique.core.model.PlayableAudio
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.SmartImage
import app.musique.ui.components.jam.JamAddedByAvatar
import app.musique.ui.components.rows.SwipeGesture
import app.musique.ui.components.rows.SwipeableRowWithGestures
import app.musique.ui.screens.player.NowPlayingBackdrop
import app.musique.ui.screens.player.NowPlayingQueueViewModel
import app.musique.ui.screens.player.PlayerIconButton
import app.musique.ui.screens.player.QueueOperationError
import app.musique.ui.screens.player.QueueSection
import app.musique.ui.screens.player.RepeatButton
import app.musique.ui.screens.player.SheetGrabber
import app.musique.ui.screens.player.ShuffleButton
import app.musique.ui.screens.player.UpcomingQueueSnapshot
import app.musique.ui.screens.player.UpcomingTrack
import app.musique.ui.screens.player.formatPlayerTime
import app.musique.ui.theme.LocalNowPlayingPalette
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.player.MultiQueueViewModel
import app.musique.ui.viewmodel.player.PlaybackContextLabel
import app.musique.ui.viewmodel.player.QueueViewModel
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private data class QueueRow(val key: String, val index: Int, val track: UpcomingTrack)

private fun UpcomingQueueSnapshot.rows(): List<QueueRow> {
    val occurrences = mutableMapOf<UpcomingTrack, Int>()
    return tracks.mapIndexed { index, track ->
        val occurrence = occurrences.getOrDefault(track, 0)
        occurrences[track] = occurrence + 1
        QueueRow("${track.provider}:${track.uid}:${track.uri}:$occurrence", index, track)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueBottomSheet(
    sheetState: SheetState,
    viewModel: QueueViewModel,
    queuePlayback: NowPlayingQueueViewModel,
    multiQueueViewModel: MultiQueueViewModel,
    onDismissRequest: () -> Unit,
    onArtistClick: (Artist) -> Unit,
    onArtworkClick: (Track) -> Unit,
) {
    val palette = LocalNowPlayingPalette.current
    val haptics = LocalHapticFeedback.current
    val snapshot by queuePlayback.snapshot.collectAsStateWithLifecycle()
    val audio by queuePlayback.audio.collectAsStateWithLifecycle()
    val smartContext by queuePlayback.smartContext.collectAsStateWithLifecycle()
    val busy by queuePlayback.busy.collectAsStateWithLifecycle()
    val error by queuePlayback.error.collectAsStateWithLifecycle()
    val timer by queuePlayback.timer.collectAsStateWithLifecycle()
    val local by queuePlayback.localPlayback.collectAsStateWithLifecycle(false)
    val current by viewModel.currentAudio.collectAsStateWithLifecycle()
    val playing by viewModel.isPlaying.collectAsStateWithLifecycle()
    val shuffling by viewModel.isShuffling.collectAsStateWithLifecycle()
    val repeat by viewModel.repeatMode.collectAsStateWithLifecycle()
    val label by viewModel.playbackContextLabel.collectAsStateWithLifecycle()
    val flipGestures by viewModel.flipQueueGestures.collectAsStateWithLifecycle()
    val activeQueueId by multiQueueViewModel.activeQueueId.collectAsStateWithLifecycle()
    val savedQueues by multiQueueViewModel.queues.collectAsStateWithLifecycle()
    val source = savedQueues.firstOrNull { it.id == activeQueueId }?.name ?: when (val value = label) {
        PlaybackContextLabel.LikedSongs -> stringResource(R.string.common_liked_songs)
        is PlaybackContextLabel.Named -> value.title
        null -> current?.sourceTrack?.album?.name ?: current?.showName
    }

    var editing by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf(emptySet<String>()) }
    var dragSnapshot by remember { mutableStateOf<UpcomingQueueSnapshot?>(null) }
    var draft by remember { mutableStateOf(emptyList<QueueRow>()) }
    var showSwitcher by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }

    val rows = remember(snapshot) { snapshot?.rows().orEmpty() }
    val shown = if (dragSnapshot != null) draft else rows
    val manual = shown.filter { it.track.section == QueueSection.MANUAL }
    val context = shown.filter { it.track.section == QueueSection.CONTEXT }
    val autoplay = shown.filter { it.track.section == QueueSection.AUTOPLAY }
    val editable = local && snapshot != null && !busy

    LaunchedEffect(rows, local) {
        selection = selection.intersect(rows.map { it.key }.toSet())
        if (!local) editing = false
    }
    LaunchedEffect(Unit) { queuePlayback.dismissError() }

    fun remove(keys: Set<String>) {
        val expected = snapshot ?: return
        queuePlayback.edit(expected, rows.filterNot { it.key in keys }.map { it.index })
        selection = selection - keys
    }

    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        val fromIndex = draft.indexOfFirst { it.key == from.key }
        val toIndex = draft.indexOfFirst { it.key == to.key }
        if (fromIndex >= 0 && toIndex >= 0 && draft[fromIndex].track.section == draft[toIndex].track.section) {
            draft = draft.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        shape = MusiqueShapes.sheetTop,
        containerColor = palette.backgroundBottom,
        contentColor = MusiqueColors.textPrimary,
        dragHandle = null,
    ) {
        Box(Modifier.fillMaxSize()) {
            NowPlayingBackdrop(palette = palette, isPlaying = playing)
            Column(Modifier.fillMaxSize().navigationBarsPadding()) {
                SheetGrabber(Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp, bottom = 4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.common_queue), style = MusiqueType.heroTitle)
                        source?.let {
                            Text(stringResource(R.string.queue_playing_context, it), style = MusiqueType.rowSubtitle,
                                color = MusiqueColors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (!editing) {
                        PlayerIconButton(Icons.AutoMirrored.Rounded.PlaylistAdd, stringResource(R.string.common_save_queue),
                            { showSaveDialog = true }, enabled = current != null, iconSize = 21.dp)
                        PlayerIconButton(Icons.Rounded.LibraryMusic, stringResource(R.string.common_saved_queues),
                            { showSwitcher = true }, iconSize = 21.dp)
                    }
                    if (local) TextButton(
                        onClick = { editing = !editing; selection = emptySet() },
                        enabled = !busy && (editing || rows.isNotEmpty()),
                    ) {
                        Text(stringResource(if (editing) R.string.common_done else R.string.queue_edit), color = palette.accent)
                    }
                }
                if (editing) {
                    TextButton(
                        onClick = { remove(selection) },
                        enabled = editable && selection.isNotEmpty(),
                        modifier = Modifier.align(Alignment.End).padding(end = 8.dp),
                    ) {
                        Text(stringResource(R.string.queue_edit_selection_remove, selection.size))
                    }
                }
                LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                    current?.let { currentAudio ->
                        item(key = "now-heading") { SectionHeading(stringResource(R.string.queue_now_playing)) }
                        item(key = "now") {
                            QueueTrackRow(
                                audio = currentAudio,
                                smart = false,
                                isCurrent = true,
                                onArtworkClick = currentAudio.sourceTrack?.let { { onArtworkClick(it) } },
                                onArtistClick = currentAudio.artists?.firstOrNull()?.let { { onArtistClick(it) } },
                            ) {
                                PlayerIconButton(
                                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    stringResource(if (playing) R.string.common_pause else R.string.common_play),
                                    { viewModel.spirc.playerPlayPause() },
                                    tint = palette.onAccent,
                                    background = palette.accent,
                                )
                            }
                        }
                    }
                    for ((section, entries) in listOf(QueueSection.MANUAL to manual, QueueSection.CONTEXT to context, QueueSection.AUTOPLAY to autoplay)) {
                        if (entries.isEmpty()) continue
                        item(key = section.name) {
                            val title = when (section) {
                                QueueSection.MANUAL -> stringResource(R.string.queue_next_in_queue)
                                QueueSection.CONTEXT -> source?.let { stringResource(R.string.queue_next_from_context, it) }
                                    ?: stringResource(R.string.queue_tab_up_next)
                                QueueSection.AUTOPLAY -> stringResource(R.string.queue_autoplay)
                            }
                            SectionHeading(title) {
                                if (section == QueueSection.MANUAL && !editing && local) {
                                    TextButton(onClick = { remove(manual.map { it.key }.toSet()) }, enabled = editable) {
                                        Text(stringResource(R.string.queue_clear_manual), color = palette.accent)
                                    }
                                }
                            }
                        }
                        if (section == QueueSection.AUTOPLAY) item(key = "autoplay-description") {
                            Text(stringResource(R.string.queue_autoplay_explanation), style = MusiqueType.rowSubtitle,
                                color = MusiqueColors.textSecondary, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
                        }
                        items(entries, key = QueueRow::key) { row ->
                            val track = audio[row.track.uri]
                            val canEditRow = editable && section != QueueSection.AUTOPLAY
                            ReorderableItem(reorderState, key = row.key) { dragging ->
                                val removeLabel = stringResource(R.string.queue_remove_action)
                                val moveUp = stringResource(R.string.queue_move_up)
                                val moveDown = stringResource(R.string.queue_move_down)
                                val selectLabel = stringResource(R.string.queue_select_track, track?.name ?: stringResource(R.string.common_track))
                                val removeAction = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    remove(setOf(row.key))
                                }
                                val removeSwipe = if (canEditRow && !editing && dragSnapshot == null) listOf(
                                    SwipeGesture(
                                        thresholdFraction = 0.25f,
                                        backgroundColor = Color(0xFFF63E51),
                                        icon = { Icon(Icons.Rounded.RemoveCircle, removeLabel, tint = Color.White) },
                                        onTrigger = removeAction,
                                    ),
                                ) else emptyList()
                                val moveUpIndex = entries.indexOf(row) - 1
                                val moveDownIndex = moveUpIndex + 2
                                fun moveTo(target: QueueRow): Boolean {
                                    val expected = snapshot ?: return false
                                    val order = rows.map { it.index }.toMutableList()
                                    order.add(target.index, order.removeAt(row.index))
                                    queuePlayback.edit(expected, order)
                                    return true
                                }
                                val accessibility = if (canEditRow) buildList {
                                    add(CustomAccessibilityAction(removeLabel) { removeAction(); true })
                                    entries.getOrNull(moveUpIndex)?.let { add(CustomAccessibilityAction(moveUp) { moveTo(it) }) }
                                    entries.getOrNull(moveDownIndex)?.let { add(CustomAccessibilityAction(moveDown) { moveTo(it) }) }
                                } else emptyList()
                                SwipeableRowWithGestures(
                                    startGestures = if (flipGestures) removeSwipe else emptyList(),
                                    endGestures = if (flipGestures) emptyList() else removeSwipe,
                                    containerColor = Color.Transparent,
                                ) {
                                    val toggleSelection = {
                                        selection = if (row.key in selection) selection - row.key else selection + row.key
                                    }
                                    QueueTrackRow(
                                        audio = track,
                                        smart = row.track.smart,
                                        isCurrent = false,
                                        modifier = Modifier
                                            .background(if (dragging) MusiqueColors.fillOnArtworkPressed else Color.Transparent)
                                            .semantics { customActions = accessibility }
                                            .then(if (editing && canEditRow) Modifier.clickable(onClick = toggleSelection) else Modifier),
                                        onArtworkClick = track?.sourceTrack?.takeUnless { editing }?.let { { onArtworkClick(it) } },
                                        onArtistClick = track?.artists?.firstOrNull()?.takeUnless { editing }?.let { { onArtistClick(it) } },
                                        leading = {
                                            if (editing && section != QueueSection.AUTOPLAY) {
                                                Checkbox(
                                                    checked = row.key in selection,
                                                    onCheckedChange = if (canEditRow) ({ toggleSelection() }) else null,
                                                    modifier = Modifier.semantics { contentDescription = selectLabel },
                                                )
                                            }
                                        },
                                    ) {
                                        if (canEditRow && entries.size > 1) {
                                            Box(
                                                modifier = Modifier.size(MusiqueDimens.minTouchTarget)
                                                    .draggableHandle(
                                                        onDragStarted = {
                                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                            draft = rows
                                                            dragSnapshot = snapshot
                                                        },
                                                        onDragStopped = {
                                                            dragSnapshot?.let { expected ->
                                                                val keep = draft.map { it.index }
                                                                if (keep != expected.tracks.indices.toList()) queuePlayback.edit(expected, keep)
                                                            }
                                                            dragSnapshot = null
                                                        },
                                                    ),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(Icons.Rounded.DragHandle, stringResource(R.string.cd_reorder), tint = MusiqueColors.textSecondary)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (snapshot == null && current != null) item(key = "loading") {
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(22.dp), color = palette.accent, strokeWidth = 2.dp)
                        }
                    }
                    if (snapshot?.tracks?.isEmpty() == true || current == null) item(key = "empty") {
                        Text(stringResource(R.string.queue_next_empty), style = MusiqueType.rowSubtitle,
                            color = MusiqueColors.textSecondary, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
                    }
                }
                error?.let {
                    Text(
                        stringResource(if (it == QueueOperationError.SMART_SHUFFLE) R.string.queue_smart_shuffle_unavailable else R.string.queue_edit_unavailable),
                        style = MusiqueType.caption,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                    )
                }
                Row(
                    Modifier.fillMaxWidth()
                        .background(MusiqueColors.hairline, MusiqueShapes.sheetTop)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShuffleButton(shuffling, smartContext != null, !busy && current?.isTrack() == true, queuePlayback::toggleShuffle)
                    RepeatButton(repeat, viewModel::toggleRepeat)
                    PlayerIconButton(
                        Icons.Rounded.Timer,
                        stringResource(R.string.sleep_timer),
                        { GlobalPopupController.show(PopupSpec.SleepTimer()) },
                        tint = if (timer != null) palette.accent else MusiqueColors.textPrimary,
                    )
                }
            }
        }
    }

    if (showSwitcher) {
        QueueSwitcherBottomSheet(
            viewModel = multiQueueViewModel,
            currentAudio = current,
            onDismiss = { showSwitcher = false },
        )
    }
    if (showSaveDialog) {
        QueueNameDialog(
            title = stringResource(R.string.common_save_queue),
            confirmLabel = stringResource(R.string.common_save),
            onConfirm = { name ->
                multiQueueViewModel.saveCurrentQueue(name, current)
                showSaveDialog = false
            },
            onDismiss = { showSaveDialog = false },
        )
    }
}

@Composable
private fun SectionHeading(title: String, action: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = MusiqueColors.textPrimary, style = MusiqueType.barTitle,
            modifier = Modifier.weight(1f).padding(vertical = 6.dp))
        action()
    }
}

@Composable
private fun QueueTrackRow(
    audio: PlayableAudio?,
    smart: Boolean,
    isCurrent: Boolean,
    modifier: Modifier = Modifier,
    onArtworkClick: (() -> Unit)? = null,
    onArtistClick: (() -> Unit)? = null,
    leading: @Composable RowScope.() -> Unit = {},
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val palette = LocalNowPlayingPalette.current
    Row(
        modifier.fillMaxWidth().then(
            if (isCurrent) Modifier
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .background(palette.accent.copy(alpha = 0.12f), MusiqueShapes.cardLarge)
                .padding(start = 8.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
            else Modifier.heightIn(min = MusiqueDimens.queueRowHeight).padding(start = 20.dp, end = 8.dp)
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        val cover = audio?.getCover(CoverSize.SMALL)?.uri
        SmartImage(
            url = cover?.let { if (it.startsWith("https://")) it else ALBUM_COVER_URL + it },
            shape = MusiqueShapes.artworkSmall,
            modifier = Modifier.size(if (isCurrent) 52.dp else 44.dp).clip(MusiqueShapes.artworkSmall)
                .then(if (onArtworkClick != null) Modifier.clickable(onClick = onArtworkClick) else Modifier),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                audio?.name ?: stringResource(R.string.queue_track_details_unavailable),
                style = if (isCurrent) MusiqueType.button else MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (smart) {
                    Icon(Icons.Rounded.AutoAwesome, stringResource(R.string.queue_smart_shuffle_recommendation),
                        tint = palette.accent, modifier = Modifier.padding(end = 5.dp).size(15.dp))
                }
                if (audio?.explicit == true) {
                    Icon(Icons.Rounded.Explicit, null, tint = MusiqueColors.textSecondary,
                        modifier = Modifier.padding(end = 4.dp).size(14.dp))
                }
                Text(audio?.artists?.joinToString { it.name } ?: audio?.showName.orEmpty(),
                    style = MusiqueType.rowSubtitle, color = MusiqueColors.textSecondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = if (onArtistClick != null) Modifier.clickable(onClick = onArtistClick) else Modifier)
            }
        }
        audio?.let {
            JamAddedByAvatar(it.uri, Modifier.padding(start = 8.dp))
            if (it.duration > 0) {
                Text(formatPlayerTime(it.duration), style = MusiqueType.rowDuration,
                    color = MusiqueColors.textSecondary, modifier = Modifier.padding(horizontal = 4.dp))
            }
        }
        trailing()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberQueueBottomSheetState(): QueueBottomSheetController {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val visible = remember { mutableStateOf(false) }
    return remember { QueueBottomSheetController(sheetState, visible) }
}

class QueueBottomSheetController @OptIn(ExperimentalMaterial3Api::class) constructor(
    val sheetState: SheetState,
    val visible: MutableState<Boolean>,
) {
    fun show() { visible.value = true }
    fun hide() { visible.value = false }
}
