package app.musique.ui.screens.library

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.RemoveCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.core.model.CoverSize
import app.musique.core.model.Playlist
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.components.bottomsheet.SheetContent
import app.musique.ui.components.bottomsheet.SheetDivider
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.detail.CoverChange
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

/**
 * Spotify's playlist edit screen: cover, name, description, then every song with a remove
 * button and a drag handle. Nothing is sent until Save; Cancel with changes asks first.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistEditScreen(
    playlist: Playlist,
    artworkUrl: String?,
    tracks: Map<String, Track>,
    canEditDetails: Boolean,
    onCancel: () -> Unit,
    onSave: (name: String, description: String, keep: List<Int>, cover: CoverChange) -> Unit,
) {
    var name by remember(playlist.id) { mutableStateOf(playlist.attributes.name) }
    var description by remember(playlist.id) { mutableStateOf(playlist.attributes.description) }
    var rows by remember(playlist.id) { mutableStateOf(playlist.contents.indices.toList()) }
    var cover by remember(playlist.id) { mutableStateOf<CoverChange>(CoverChange.Keep) }
    var showCoverSheet by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }

    val changed = name != playlist.attributes.name ||
        description != playlist.attributes.description ||
        rows != playlist.contents.indices.toList() ||
        cover != CoverChange.Keep

    fun cancel() {
        if (changed) confirmDiscard = true else onCancel()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) cover = CoverChange.Replace(uri)
    }

    val haptics = LocalHapticFeedback.current
    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(lazyListState = listState) { from, to ->
        val fromKey = from.key as? Int ?: return@rememberReorderableLazyListState
        val toKey = to.key as? Int ?: return@rememberReorderableLazyListState
        val fromIndex = rows.indexOf(fromKey)
        val toIndex = rows.indexOf(toKey)
        if (fromIndex >= 0 && toIndex >= 0) {
            rows = rows.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
        }
    }

    Dialog(
        onDismissRequest = { cancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler { cancel() }
        Surface(color = MusiqueColors.canvas, modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding())
                        .height(56.dp)
                        .padding(horizontal = 8.dp),
                ) {
                    TextButton(onClick = { cancel() }) {
                        Text(stringResource(R.string.common_cancel), color = MusiqueColors.textPrimary)
                    }
                    Text(
                        text = stringResource(R.string.playlist_edit_title),
                        style = MusiqueType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                        color = MusiqueColors.textPrimary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        enabled = name.isNotBlank(),
                        onClick = {
                            if (changed) onSave(name, description, rows, cover) else onCancel()
                        },
                    ) {
                        Text(
                            stringResource(R.string.common_save),
                            color = if (name.isNotBlank()) MusiqueColors.textPrimary else MusiqueColors.textTertiary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(
                        bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 24.dp
                    ),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "edit_header") {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 12.dp),
                        ) {
                            val shownCover = when (val c = cover) {
                                CoverChange.Keep -> artworkUrl
                                CoverChange.Remove -> playlist.contents.firstOrNull()?.let { first ->
                                    tracks[first.uri]?.album?.getCover(CoverSize.LARGE)?.uri?.let { ALBUM_COVER_URL + it }
                                }
                                is CoverChange.Replace -> c.image.toString()
                            }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(180.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MusiqueColors.cardRaised)
                                    .clickable(enabled = canEditDetails) { showCoverSheet = true },
                            ) {
                                if (!shownCover.isNullOrBlank()) {
                                    SmartImage(
                                        url = shownCover,
                                        contentDescription = null,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Icon(
                                        Icons.Rounded.Album,
                                        contentDescription = null,
                                        tint = MusiqueColors.textTertiary,
                                        modifier = Modifier.size(56.dp),
                                    )
                                }
                            }
                            if (canEditDetails) {
                                TextButton(onClick = { showCoverSheet = true }) {
                                    Text(
                                        stringResource(R.string.playlist_change_cover),
                                        color = MusiqueColors.textPrimary,
                                        style = MusiqueType.cardSubtitle.copy(fontWeight = FontWeight.SemiBold),
                                    )
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            EditField(
                                value = name,
                                onValueChange = { name = it.take(100) },
                                placeholder = stringResource(R.string.playlist_name_hint),
                                enabled = canEditDetails,
                                large = true,
                            )
                            Spacer(Modifier.height(12.dp))
                            EditField(
                                value = description,
                                onValueChange = { description = it.take(300) },
                                placeholder = stringResource(R.string.playlist_add_description),
                                enabled = canEditDetails,
                                large = false,
                            )
                            Spacer(Modifier.height(16.dp))
                        }
                    }

                    items(rows, key = { it }) { originalIndex ->
                        val item = playlist.contents[originalIndex]
                        val track = tracks[item.uri]
                        ReorderableItem(reorderState, key = originalIndex) { dragging ->
                            val elevation by animateDpAsState(if (dragging) 10.dp else 0.dp, label = "editRow")
                            Surface(
                                color = if (dragging) MusiqueColors.cardRaised else MusiqueColors.canvas,
                                shadowElevation = elevation,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 60.dp)
                                        .padding(start = 4.dp, end = 4.dp),
                                ) {
                                    IconButton(onClick = { rows = rows - originalIndex }) {
                                        Icon(
                                            Icons.Rounded.RemoveCircle,
                                            contentDescription = stringResource(R.string.common_remove),
                                            tint = Color(0xFFFF453A),
                                        )
                                    }
                                    SmartImage(
                                        url = track?.album?.getCover(CoverSize.SMALL)?.uri?.let { ALBUM_COVER_URL + it },
                                        imageSize = 44.dp,
                                        shape = RoundedCornerShape(6.dp),
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = track?.name ?: item.uri.substringAfterLast(":"),
                                            style = MusiqueType.rowTitle,
                                            color = MusiqueColors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = track?.artists?.joinToString(", ") { it.name }.orEmpty(),
                                            style = MusiqueType.rowSubtitle,
                                            color = MusiqueColors.textSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .draggableHandle(
                                                onDragStarted = {
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                },
                                                onDragStopped = {
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                },
                                            ),
                                    ) {
                                        Icon(
                                            Icons.Rounded.DragHandle,
                                            contentDescription = stringResource(R.string.cd_reorder),
                                            tint = MusiqueColors.textSecondary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCoverSheet) {
        MusiqueModalSheet(onDismissRequest = { showCoverSheet = false }) {
            SheetContent {
                SheetActionGroup {
                    SheetActionRow(
                        label = stringResource(R.string.playlist_choose_photo),
                        icon = Icons.Rounded.PhotoLibrary,
                        onClick = {
                            showCoverSheet = false
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                    )
                    val hasCustom = playlist.attributes.pictureId.isNotBlank() || cover is CoverChange.Replace
                    if (hasCustom) {
                        SheetDivider()
                        SheetActionRow(
                            label = stringResource(R.string.playlist_remove_photo),
                            icon = Icons.Rounded.DeleteOutline,
                            destructive = true,
                            onClick = {
                                showCoverSheet = false
                                cover = if (playlist.attributes.pictureId.isNotBlank()) CoverChange.Remove else CoverChange.Keep
                            },
                        )
                    }
                }
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            containerColor = MusiqueColors.cardRaised,
            title = { Text(stringResource(R.string.playlist_discard_title), color = MusiqueColors.textPrimary) },
            text = { Text(stringResource(R.string.playlist_discard_body), color = MusiqueColors.textSecondary) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onCancel()
                }) { Text(stringResource(R.string.playlist_discard), color = Color(0xFFFF453A)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) {
                    Text(stringResource(R.string.playlist_keep_editing), color = MusiqueColors.textPrimary)
                }
            },
        )
    }
}

@Composable
private fun EditField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    large: Boolean,
) {
    val style = if (large) {
        MusiqueType.heroTitle.copy(
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = MusiqueColors.textPrimary,
            textAlign = TextAlign.Center,
        )
    } else {
        MusiqueType.cardSubtitle.copy(color = MusiqueColors.textPrimary, textAlign = TextAlign.Center)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = large,
            maxLines = if (large) 1 else 4,
            textStyle = style,
            cursorBrush = SolidColor(MusiqueColors.textPrimary),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                    if (value.isEmpty()) {
                        Text(placeholder, style = style.copy(color = MusiqueColors.textTertiary))
                    }
                    inner()
                }
            },
        )
        HorizontalDivider(color = Color.White.copy(alpha = if (large) 0.35f else 0.18f))
    }
}
