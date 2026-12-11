package app.musique.ui.components.bottomsheet.playlist

import app.musique.ui.components.jam.JamStartMenuGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.core.model.Playlist
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.components.bottomsheet.SheetCheckRow
import app.musique.ui.components.bottomsheet.SheetContent
import app.musique.ui.components.bottomsheet.SheetDivider
import app.musique.ui.components.bottomsheet.SheetMediaHeader
import app.musique.ui.components.bottomsheet.SheetQuickAction
import app.musique.ui.components.bottomsheet.SheetTitle
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.detail.PlaylistSort

/** What the playlist page's "···" menu can do, wired by the screen. */
class PlaylistMenuActions(
    val onAddSongs: (() -> Unit)? = null,
    val onEdit: (() -> Unit)? = null,
    val onTogglePublic: (() -> Unit)? = null,
    val onToggleCollaborative: (() -> Unit)? = null,
    val onInvite: (() -> Unit)? = null,
    val onToggleLibrary: (() -> Unit)? = null,
    val onDelete: (() -> Unit)? = null,
    val onAddToQueue: () -> Unit,
    val onAddToOtherPlaylist: () -> Unit,
    val onShare: () -> Unit,
    val onCopyLink: () -> Unit,
    val onOpenOwner: (() -> Unit)? = null,
    val isExcludedFromTaste: Boolean = false,
    val onToggleExcludeFromTaste: (() -> Unit)? = null,
    val onGoToRadio: (() -> Unit)? = null,
    val isPinned: Boolean = false,
    val onTogglePin: (() -> Unit)? = null,
    val onAddToFolder: (() -> Unit)? = null,
)

/** Spotify's playlist context menu, in the Cider sheet style. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistActionsSheet(
    playlist: Playlist,
    artworkUrl: String?,
    ownerName: String,
    isOwner: Boolean,
    isPublic: Boolean,
    inLibrary: Boolean,
    actions: PlaylistMenuActions,
    onDismiss: () -> Unit,
) {
    fun run(action: (() -> Unit)?) {
        onDismiss()
        action?.invoke()
    }

    MusiqueModalSheet(onDismissRequest = onDismiss) {
        SheetContent(modifier = Modifier.verticalScroll(rememberScrollState())) {
            SheetMediaHeader(
                artworkUrl = artworkUrl,
                title = playlist.attributes.name,
                subtitle = { Text(ownerName, style = MusiqueType.rowSubtitle) },
                modifier = Modifier.padding(bottom = 4.dp),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SheetQuickAction(
                    icon = Icons.AutoMirrored.Rounded.QueueMusic,
                    label = stringResource(R.string.playlist_add_to_queue),
                    onClick = { run(actions.onAddToQueue) },
                    modifier = Modifier.weight(1f),
                )
                SheetQuickAction(
                    icon = Icons.AutoMirrored.Rounded.PlaylistAdd,
                    label = stringResource(R.string.playlist_add_to_other),
                    onClick = { run(actions.onAddToOtherPlaylist) },
                    modifier = Modifier.weight(1f),
                )
                SheetQuickAction(
                    icon = Icons.Rounded.IosShare,
                    label = stringResource(R.string.common_share),
                    onClick = { run(actions.onShare) },
                    modifier = Modifier.weight(1f),
                )
            }

            if (actions.onAddSongs != null || actions.onEdit != null) {
                SheetActionGroup {
                    actions.onAddSongs?.let { add ->
                        SheetActionRow(
                            label = stringResource(R.string.playlist_add_to_this),
                            icon = Icons.Rounded.AddCircleOutline,
                            onClick = { run(add) },
                        )
                    }
                    actions.onEdit?.let { edit ->
                        if (actions.onAddSongs != null) SheetDivider()
                        SheetActionRow(
                            label = stringResource(R.string.playlist_edit_title),
                            icon = Icons.Rounded.Edit,
                            onClick = { run(edit) },
                        )
                    }
                }
            }

            if (isOwner) {
                SheetActionGroup {
                    actions.onTogglePublic?.let { toggle ->
                        SheetActionRow(
                            label = stringResource(
                                if (isPublic) R.string.playlist_make_private else R.string.playlist_make_public
                            ),
                            icon = if (isPublic) Icons.Rounded.Lock else Icons.Rounded.Public,
                            supportingText = if (playlist.attributes.isCollaborative) {
                                stringResource(R.string.playlist_collaborative_private_note)
                            } else null,
                            enabled = !playlist.attributes.isCollaborative,
                            onClick = { run(toggle) },
                        )
                        SheetDivider()
                    }
                    actions.onToggleCollaborative?.let { toggle ->
                        SheetActionRow(
                            label = stringResource(
                                if (playlist.attributes.isCollaborative) R.string.playlist_stop_collaborative
                                else R.string.playlist_make_collaborative
                            ),
                            icon = Icons.Rounded.Group,
                            onClick = { run(toggle) },
                        )
                    }
                    actions.onInvite?.let { invite ->
                        SheetDivider()
                        SheetActionRow(
                            label = stringResource(R.string.playlist_invite_collaborators),
                            icon = Icons.Rounded.GroupAdd,
                            onClick = { run(invite) },
                        )
                    }
                    actions.onToggleExcludeFromTaste?.let { toggleTaste ->
                        SheetDivider()
                        SheetActionRow(
                            label = stringResource(
                                if (actions.isExcludedFromTaste) R.string.playlist_include_in_taste
                                else R.string.playlist_exclude_from_taste
                            ),
                            icon = if (actions.isExcludedFromTaste) Icons.Rounded.AutoAwesome else Icons.Rounded.DoNotDisturbOn,
                            onClick = { run(toggleTaste) },
                        )
                    }
                }
            } else {
                SheetActionGroup {
                    actions.onToggleLibrary?.let { toggle ->
                        SheetActionRow(
                            label = stringResource(
                                if (inLibrary) R.string.playlist_remove_from_library
                                else R.string.playlist_save_to_library
                            ),
                            icon = if (inLibrary) Icons.Rounded.CheckCircle else Icons.Rounded.AddCircleOutline,
                            onClick = { run(toggle) },
                        )
                        SheetDivider()
                    }
                    actions.onInvite?.let { invite ->
                        SheetActionRow(
                            label = stringResource(R.string.playlist_invite_collaborators),
                            icon = Icons.Rounded.GroupAdd,
                            onClick = { run(invite) },
                        )
                        SheetDivider()
                    }
                    actions.onOpenOwner?.let { open ->
                        SheetActionRow(
                            label = stringResource(R.string.playlist_go_to_owner, ownerName),
                            icon = Icons.Rounded.Person,
                            onClick = { run(open) },
                        )
                    }
                }
            }

            if (actions.onGoToRadio != null || actions.onTogglePin != null || actions.onAddToFolder != null) {
                SheetActionGroup {
                    val rows = buildList<@Composable () -> Unit> {
                        actions.onGoToRadio?.let { radio ->
                            add {
                                SheetActionRow(
                                    label = stringResource(R.string.playlist_go_to_radio),
                                    icon = Icons.Rounded.Radio,
                                    onClick = { run(radio) },
                                )
                            }
                        }
                        actions.onTogglePin?.let { togglePin ->
                            add {
                                SheetActionRow(
                                    label = stringResource(
                                        if (actions.isPinned) R.string.playlist_unpin else R.string.playlist_pin
                                    ),
                                    icon = if (actions.isPinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                                    onClick = { run(togglePin) },
                                )
                            }
                        }
                        actions.onAddToFolder?.let { addToFolder ->
                            add {
                                SheetActionRow(
                                    label = stringResource(R.string.ylib_add_to_folder),
                                    icon = Icons.AutoMirrored.Rounded.DriveFileMove,
                                    onClick = { run(addToFolder) },
                                )
                            }
                        }
                    }
                    rows.forEachIndexed { index, row ->
                        if (index > 0) SheetDivider()
                        row()
                    }
                }
            }

            JamStartMenuGroup(onDismiss = onDismiss, contextUri = playlist.uri)

            SheetActionGroup {
                SheetActionRow(
                    label = stringResource(R.string.playlist_copy_link),
                    icon = Icons.Rounded.Link,
                    onClick = { run(actions.onCopyLink) },
                )
                actions.onDelete?.let { delete ->
                    SheetDivider()
                    SheetActionRow(
                        label = stringResource(R.string.playlist_delete),
                        icon = Icons.Rounded.DeleteOutline,
                        destructive = true,
                        onClick = { run(delete) },
                    )
                }
            }
        }
    }
}

/** "Sort by" choices; the playlist's own order is "Custom order". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistSortSheet(
    current: PlaylistSort,
    onSelect: (PlaylistSort) -> Unit,
    onDismiss: () -> Unit,
) {
    MusiqueModalSheet(onDismissRequest = onDismiss) {
        SheetContent {
            SheetTitle(text = stringResource(R.string.playlist_sort_title))
            SheetActionGroup {
                PlaylistSort.entries.forEachIndexed { index, sort ->
                    if (index > 0) SheetDivider()
                    SheetCheckRow(
                        label = stringResource(
                            when (sort) {
                                PlaylistSort.Custom -> R.string.playlist_sort_custom
                                PlaylistSort.Title -> R.string.playlist_sort_name
                                PlaylistSort.Artist -> R.string.playlist_sort_artist
                                PlaylistSort.Album -> R.string.playlist_sort_album
                                PlaylistSort.RecentlyAdded -> R.string.playlist_sort_recent
                            }
                        ),
                        selected = sort == current,
                        onClick = {
                            onSelect(sort)
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}
