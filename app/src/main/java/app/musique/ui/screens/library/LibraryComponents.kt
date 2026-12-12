package app.musique.ui.screens.library

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.core.library.LibraryEntry
import app.musique.core.library.LibraryKind
import app.musique.ui.components.musique.BrowseFilterPill
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.components.bottomsheet.SheetDivider
import app.musique.ui.components.bottomsheet.SheetMediaHeader
import app.musique.ui.components.bottomsheet.SheetTitle
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.pressScale
import app.musique.ui.viewmodel.library.FolderChoice
import kotlinx.coroutines.launch

/** https://open.spotify.com link for a library uri, or null for collections and folders. */
fun spotifyWebLink(uri: String): String? {
    val parts = uri.split(":")
    if (parts.size < 3 || parts[0] != "spotify") return null
    val type = parts[parts.size - 2]
    val id = parts.last()
    return when (type) {
        "playlist", "album", "artist", "show", "episode", "track", "concert", "user" ->
            "https://open.spotify.com/$type/$id"
        else -> null
    }
}

fun shareSpotifyLink(context: Context, uri: String, title: String) {
    val link = spotifyWebLink(uri) ?: return
    val intent = Intent(Intent.ACTION_SEND).apply {
        putExtra(Intent.EXTRA_TEXT, link)
        type = "text/plain"
    }
    context.startActivity(Intent.createChooser(intent, title))
}

fun copySpotifyLink(context: Context, uri: String) {
    val link = spotifyWebLink(uri) ?: return
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Spotify link", link))
    Toast.makeText(context, context.getString(R.string.ylib_link_copied), Toast.LENGTH_SHORT).show()
}

@Composable
fun libraryEntrySubtitle(entry: LibraryEntry): String {
    val type = when (entry.kind) {
        LibraryKind.Playlist, LibraryKind.LikedSongs -> stringResource(R.string.ylib_type_playlist)
        LibraryKind.Album -> stringResource(
            when (entry.albumType?.uppercase()) {
                "SINGLE" -> R.string.ylib_type_single
                "EP" -> R.string.ylib_type_ep
                "COMPILATION" -> R.string.ylib_type_compilation
                else -> R.string.ylib_type_album
            }
        )
        LibraryKind.Artist -> stringResource(R.string.ylib_type_artist)
        LibraryKind.Show -> stringResource(R.string.ylib_type_podcast)
        LibraryKind.Audiobook -> stringResource(R.string.ylib_type_audiobook)
        LibraryKind.Folder -> stringResource(R.string.ylib_type_folder)
        LibraryKind.YourEpisodes -> stringResource(R.string.ylib_your_episodes_sub)
        LibraryKind.PreRelease -> stringResource(R.string.ylib_type_prerelease)
        LibraryKind.Event -> stringResource(R.string.ylib_type_event)
    }
    val detail = when (entry.kind) {
        LibraryKind.LikedSongs -> entry.songCount?.let { pluralStringResource(R.plurals.ylib_song_count, it, it) }
        LibraryKind.Folder -> buildList {
            if (entry.folderFolders > 0) add(pluralStringResource(R.plurals.ylib_folder_count, entry.folderFolders, entry.folderFolders))
            add(pluralStringResource(R.plurals.ylib_playlist_count, entry.folderPlaylists, entry.folderPlaylists))
        }.joinToString(", ")
        else -> entry.creator
    }
    return if (detail.isNullOrBlank()) type else stringResource(R.string.ylib_with_detail, type, detail)
}

/** Artwork for a library entry: real covers, or Spotify's own tiles for Liked Songs, Your Episodes and folders. */
@Composable
fun LibraryArtwork(entry: LibraryEntry, size: Dp?, modifier: Modifier = Modifier) {
    val shape: Shape = when {
        entry.kind == LibraryKind.Artist -> CircleShape
        size == null -> MusiqueShapes.tile
        else -> MusiqueShapes.artworkSmall
    }
    val sized = if (size != null) modifier.size(size) else modifier.fillMaxWidth().aspectRatio(1f)
    val tile: Pair<ImageVector, Brush>? = when (entry.kind) {
        LibraryKind.LikedSongs -> Icons.Rounded.Favorite to Brush.linearGradient(listOf(Color(0xFF450AF5), Color(0xFFC4EFD9)))
        LibraryKind.YourEpisodes -> Icons.Rounded.Bookmark to Brush.linearGradient(listOf(Color(0xFF006450), Color(0xFF1ED760)))
        LibraryKind.Folder -> Icons.Rounded.Folder to Brush.linearGradient(
            listOf(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f), MusiqueColors.cardRaised)
        )
        LibraryKind.Event -> if (entry.imageUrl == null) Icons.Rounded.Event to Brush.linearGradient(listOf(MusiqueColors.cardRaised, MusiqueColors.cardRaised)) else null
        else -> if (entry.imageUrl == null) Icons.AutoMirrored.Rounded.QueueMusic to Brush.linearGradient(listOf(MusiqueColors.cardRaised, MusiqueColors.cardRaised)) else null
    }
    Box(
        modifier = sized.clip(shape)
            .background(MusiqueColors.cardRaised)
            .border(MusiqueDimens.hairlineWidth, MusiqueColors.hairline, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (tile != null && (entry.imageUrl == null || entry.kind == LibraryKind.Folder || entry.kind == LibraryKind.LikedSongs)) {
            Box(Modifier.fillMaxSize().background(tile.second), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = tile.first,
                    contentDescription = null,
                    tint = if (entry.kind == LibraryKind.Folder) MaterialTheme.colorScheme.primary else Color.White,
                    modifier = Modifier.fillMaxSize(0.42f),
                )
            }
        } else {
            SmartImage(url = entry.imageUrl, shape = shape, modifier = Modifier.fillMaxSize())
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryListRow(
    entry: LibraryEntry,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    showDivider: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val artworkSize = 56.dp
    val gap = 12.dp
    Box(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .pressScale(interaction, pressedScale = 0.985f, pressedAlpha = 0.75f)
                .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
        ) {
            LibraryArtwork(entry, size = artworkSize)
            Spacer(Modifier.width(gap))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = entry.name,
                    style = MusiqueType.rowTitle,
                    fontWeight = FontWeight.Medium,
                    color = MusiqueColors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (entry.pinned) {
                        Icon(
                            Icons.Rounded.PushPin,
                            contentDescription = stringResource(R.string.ylib_pinned),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp).padding(end = 2.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        text = libraryEntrySubtitle(entry),
                        style = MusiqueType.rowSubtitle,
                        color = MusiqueColors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (entry.kind == LibraryKind.Folder) {
                Icon(
                    Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MusiqueColors.textTertiary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.align(Alignment.BottomStart)
                    .padding(start = MusiqueDimens.screenPadding + artworkSize + gap, end = MusiqueDimens.screenPadding),
                thickness = MusiqueDimens.hairlineWidth,
                color = MusiqueColors.hairline,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryGridTile(
    entry: LibraryEntry,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = modifier
            .pressScale(interaction, pressedScale = 0.97f)
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick, onLongClick = onLongClick)
            .padding(bottom = 18.dp),
    ) {
        LibraryArtwork(entry, size = null)
        Spacer(Modifier.size(8.dp))
        Text(
            text = entry.name,
            style = MusiqueType.cardTitle,
            color = MusiqueColors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (entry.pinned) {
                Icon(
                    Icons.Rounded.PushPin,
                    contentDescription = stringResource(R.string.ylib_pinned),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(12.dp),
                )
                Spacer(Modifier.width(3.dp))
            }
            Text(
                text = libraryEntrySubtitle(entry),
                style = MusiqueType.cardSubtitle,
                color = MusiqueColors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A filter or sort chip in the Cider pill style. */
@Composable
fun LibraryChipPill(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    BrowseFilterPill(label, selected, onClick, modifier)
}

/** Every action a library row offers on long-press, filtered by what the item supports. */
data class LibraryItemActions(
    val onPin: (() -> Unit)? = null,
    val onAddToFolder: (() -> Unit)? = null,
    val onRemoveFromFolder: (() -> Unit)? = null,
    val onEdit: (() -> Unit)? = null,
    val onRename: (() -> Unit)? = null,
    val onRemove: (() -> Unit)? = null,
    val removeIsDelete: Boolean = false,
    val onDeleteFolder: (() -> Unit)? = null,
    val canShare: Boolean = false,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryItemSheet(entry: LibraryEntry, actions: LibraryItemActions, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val close: (() -> Unit) -> Unit = { action ->
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onDismiss()
            action()
        }
    }
    MusiqueModalSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            SheetMediaHeader(
                artworkUrl = entry.imageUrl,
                title = entry.name,
                artworkShape = if (entry.kind == LibraryKind.Artist) CircleShape else RoundedCornerShape(8.dp),
                subtitle = {
                    Text(
                        libraryEntrySubtitle(entry),
                        style = MusiqueType.rowSubtitle,
                        color = MusiqueColors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
            Spacer(Modifier.size(8.dp))
            SheetActionGroup(Modifier.padding(horizontal = 16.dp)) {
                val rows = buildList<@Composable () -> Unit> {
                    actions.onPin?.let { pin ->
                        add {
                            SheetActionRow(
                                label = stringResource(if (entry.pinned) R.string.ylib_unpin else R.string.ylib_pin),
                                icon = if (entry.pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                                onClick = { close(pin) },
                            )
                        }
                    }
                    actions.onAddToFolder?.let { move ->
                        add { SheetActionRow(stringResource(R.string.ylib_add_to_folder), { close(move) }, icon = Icons.AutoMirrored.Rounded.DriveFileMove) }
                    }
                    actions.onRemoveFromFolder?.let { out ->
                        add { SheetActionRow(stringResource(R.string.ylib_move_out), { close(out) }, icon = Icons.Rounded.RemoveCircleOutline) }
                    }
                    actions.onEdit?.let { edit ->
                        add { SheetActionRow(stringResource(R.string.ylib_edit_details), { close(edit) }, icon = Icons.Rounded.Edit) }
                    }
                    actions.onRename?.let { rename ->
                        add { SheetActionRow(stringResource(R.string.ylib_rename_folder), { close(rename) }, icon = Icons.Rounded.DriveFileRenameOutline) }
                    }
                    if (actions.canShare) {
                        add {
                            SheetActionRow(
                                stringResource(R.string.ylib_share),
                                { close { shareSpotifyLink(context, entry.uri, entry.name) } },
                                icon = Icons.Rounded.Share,
                            )
                        }
                        add {
                            SheetActionRow(
                                stringResource(R.string.ylib_copy_link),
                                { close { copySpotifyLink(context, entry.uri) } },
                                icon = Icons.Rounded.ContentCopy,
                            )
                        }
                    }
                    actions.onRemove?.let { remove ->
                        add {
                            SheetActionRow(
                                label = stringResource(if (actions.removeIsDelete) R.string.ylib_delete_playlist else R.string.ylib_remove),
                                icon = if (actions.removeIsDelete) Icons.Rounded.Delete else Icons.Rounded.RemoveCircleOutline,
                                destructive = actions.removeIsDelete,
                                onClick = { close(remove) },
                            )
                        }
                    }
                    actions.onDeleteFolder?.let { delete ->
                        add {
                            SheetActionRow(
                                stringResource(R.string.ylib_delete_folder),
                                { close(delete) },
                                icon = Icons.Rounded.Delete,
                                destructive = true,
                            )
                        }
                    }
                }
                rows.forEachIndexed { index, row ->
                    row()
                    if (index < rows.lastIndex) SheetDivider()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryCreateSheet(
    onPlaylist: () -> Unit,
    onCollaborativePlaylist: () -> Unit,
    onBlend: () -> Unit,
    onJam: () -> Unit,
    onFolder: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val close: (() -> Unit) -> Unit = { action ->
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onDismiss()
            action()
        }
    }
    MusiqueModalSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            SheetTitle(stringResource(R.string.ylib_create), Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            SheetActionGroup(Modifier.padding(horizontal = 16.dp)) {
                SheetActionRow(
                    stringResource(R.string.ylib_create_playlist),
                    { close(onPlaylist) },
                    icon = Icons.AutoMirrored.Rounded.QueueMusic,
                    supportingText = stringResource(R.string.ylib_create_playlist_sub),
                )
                SheetDivider()
                SheetActionRow(
                    stringResource(R.string.ylib_create_collaborative_playlist),
                    { close(onCollaborativePlaylist) },
                    icon = Icons.Rounded.GroupAdd,
                    supportingText = stringResource(R.string.ylib_create_collaborative_playlist_sub),
                )
                SheetDivider()
                SheetActionRow(
                    stringResource(R.string.ylib_create_blend),
                    { close(onBlend) },
                    icon = Icons.Rounded.Groups,
                    supportingText = stringResource(R.string.ylib_create_blend_sub),
                )
                SheetDivider()
                SheetActionRow(
                    stringResource(R.string.jam_title),
                    { close(onJam) },
                    icon = Icons.Rounded.Headphones,
                    supportingText = stringResource(R.string.jam_start_with_this_desc),
                )
                SheetDivider()
                SheetActionRow(
                    stringResource(R.string.ylib_create_folder),
                    { close(onFolder) },
                    icon = Icons.Rounded.CreateNewFolder,
                    supportingText = stringResource(R.string.ylib_create_folder_sub),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibrarySortSheet(
    sorts: List<app.musique.core.library.LibraryChip>,
    selected: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    MusiqueModalSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            SheetTitle(stringResource(R.string.ylib_sort_title), Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            SheetActionGroup(Modifier.padding(horizontal = 16.dp)) {
                sorts.forEachIndexed { index, sort ->
                    SheetActionRow(
                        label = sort.name,
                        onClick = {
                            scope.launch { sheetState.hide() }.invokeOnCompletion {
                                onDismiss()
                                onSelect(sort.id)
                            }
                        },
                        trailing = if (sort.id == selected) {
                            { Icon(Icons.Rounded.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
                        } else null,
                    )
                    if (index < sorts.lastIndex) SheetDivider()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoveToLibraryFolderSheet(
    folders: List<FolderChoice>,
    excludeUri: String?,
    showRoot: Boolean,
    onSelect: (String?) -> Unit,
    onNewFolder: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val scope = rememberCoroutineScope()
    val pick: (() -> Unit) -> Unit = { action ->
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onDismiss()
            action()
        }
    }
    MusiqueModalSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        SheetTitle(stringResource(R.string.ylib_move_title), Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            item(key = "new") {
                SheetActionRow(stringResource(R.string.ylib_move_new_folder), { pick(onNewFolder) }, icon = Icons.Rounded.CreateNewFolder)
            }
            if (showRoot) {
                item(key = "root") {
                    SheetActionRow(stringResource(R.string.ylib_move_root), { pick { onSelect(null) } }, icon = Icons.AutoMirrored.Rounded.QueueMusic)
                }
            }
            items(folders.filter { it.uri != excludeUri }, key = { it.uri }) { folder ->
                SheetActionRow(
                    label = folder.name,
                    onClick = { pick { onSelect(folder.uri) } },
                    icon = Icons.Rounded.Folder,
                    modifier = Modifier.padding(start = (folder.depth * 20).dp),
                )
            }
        }
    }
}

/** Name prompt for creating or renaming a folder. */
@Composable
fun FolderNameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MusiqueColors.cardRaised,
        title = { Text(title, color = MusiqueColors.textPrimary) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(100) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = MusiqueColors.textPrimary,
                    unfocusedTextColor = MusiqueColors.textPrimary,
                ),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/** Confirmation for destructive library actions. */
@Composable
fun LibraryConfirmDialog(title: String, body: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MusiqueColors.cardRaised,
        title = { Text(title, color = MusiqueColors.textPrimary) },
        text = { Text(body, color = MusiqueColors.textSecondary) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirm, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

@Composable
fun LibraryEmptyState(title: String, body: String, modifier: Modifier = Modifier) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
    ) {
        Text(title, style = MusiqueType.sectionTitle, color = MusiqueColors.textPrimary)
        Text(body, style = MusiqueType.body, color = MusiqueColors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}
