package app.musique.ui.components.musique

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowCircleDown
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.musique.OutifyApplication
import app.musique.R
import app.musique.core.downloads.CollectionDownloadState
import app.musique.core.downloads.DownloadBlock
import app.musique.core.downloads.DownloadCollection
import app.musique.core.downloads.DownloadIndicators
import app.musique.core.downloads.DownloadKind
import app.musique.core.downloads.DownloadManager
import app.musique.core.downloads.ItemDownloadState
import app.musique.core.model.Episode
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.theme.MusiqueColors
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val downloadGreen = Color(0xFF37CB76)

@Composable
internal fun rememberDownloadManager(): DownloadManager {
    val application = LocalContext.current.applicationContext as OutifyApplication
    return remember(application) { application.downloadManager.get() }
}

@Composable
fun DownloadButton(
    collection: DownloadCollection,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val manager = rememberDownloadManager()
    val state by remember(manager, collection.uri) { manager.observeCollection(collection.uri) }
        .collectAsState(initial = CollectionDownloadState.NotDownloaded)
    var confirm by remember(collection.uri) { mutableStateOf(false) }
    val active = state != CollectionDownloadState.NotDownloaded
    if (collection.items.isNotEmpty()) {
        LaunchedEffect(manager, collection.uri, collection.items) {
            manager.updateItems(collection.uri, collection.items)
        }
    }
    val description = when (val current = state) {
        CollectionDownloadState.NotDownloaded -> ""
        CollectionDownloadState.Downloaded -> stringResource(R.string.download_cd_downloaded)
        is CollectionDownloadState.Failed -> if (current.total == 0) {
            stringResource(R.string.download_no_items)
        } else stringResource(R.string.downloads_failed_count, current.total - current.downloaded)
        is CollectionDownloadState.Downloading -> when (current.block) {
            DownloadBlock.WAITING_FOR_WIFI -> stringResource(R.string.download_waiting_wifi)
            DownloadBlock.NO_NETWORK, DownloadBlock.NOT_SIGNED_IN -> stringResource(R.string.download_waiting_network)
            DownloadBlock.NONE -> if (current.total > 0) {
                stringResource(R.string.download_progress, current.downloaded, current.total)
            } else stringResource(R.string.download_action_downloading)
        }
    }
    IconButton(
        onClick = {
            if (active) confirm = true else manager.download(collection)
        },
        enabled = enabled || active,
        modifier = modifier.semantics { if (description.isNotEmpty()) stateDescription = description },
    ) {
        val label = stringResource(if (active) R.string.download_cd_remove else R.string.download_cd_download)
        when (val current = state) {
            is CollectionDownloadState.Downloading -> Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    progress = { current.fraction },
                    modifier = Modifier.matchParentSize(),
                    color = downloadGreen,
                    trackColor = MusiqueColors.textTertiary,
                    strokeWidth = 2.dp,
                )
                Icon(Icons.Rounded.ArrowCircleDown, label, Modifier.size(17.dp), tint = MusiqueColors.textPrimary)
            }
            CollectionDownloadState.Downloaded -> Icon(Icons.Rounded.DownloadForOffline, label, tint = downloadGreen)
            is CollectionDownloadState.Failed -> Icon(Icons.Rounded.ErrorOutline, label, tint = MusiqueColors.textSecondary)
            CollectionDownloadState.NotDownloaded -> Icon(Icons.Rounded.ArrowCircleDown, label)
        }
    }
    if (confirm) {
        DownloadRemovalDialog(
            onDismiss = { confirm = false },
            onRemove = {
                if (DownloadManager.isDownloadable(collection.uri)) manager.removeItem(collection.uri)
                else manager.remove(collection.uri)
            },
        )
    }
}

@Composable
internal fun DownloadRemovalDialog(
    onDismiss: () -> Unit,
    onRemove: () -> Unit,
    all: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (all) R.string.downloads_remove_all_title else R.string.download_remove_title)) },
        text = { Text(stringResource(if (all) R.string.downloads_remove_all_message else R.string.download_remove_message)) },
        confirmButton = {
            TextButton(onClick = { onRemove(); onDismiss() }) { Text(stringResource(R.string.download_remove_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.download_cancel)) } },
    )
}

@Composable
fun DownloadedIndicator(uri: String?, modifier: Modifier = Modifier) {
    if (uri == null) return
    val downloaded by remember(uri) {
        DownloadIndicators.states.map { it[uri] == ItemDownloadState.Downloaded }.distinctUntilChanged()
    }.collectAsState(initial = false)
    if (downloaded) {
        Icon(
            Icons.Rounded.DownloadForOffline,
            stringResource(R.string.download_cd_downloaded),
            modifier.size(15.dp),
            tint = downloadGreen,
        )
    }
}

@Composable
fun DownloadMenuAction(collection: DownloadCollection, onDismiss: () -> Unit) {
    val manager = rememberDownloadManager()
    val removable = hasDownloadRequest(manager, collection.uri)
    SheetActionRow(
        label = stringResource(if (removable) R.string.download_cd_remove else R.string.download_cd_download),
        icon = if (removable) Icons.Rounded.DownloadForOffline else Icons.Rounded.ArrowCircleDown,
        onClick = {
            if (removable) manager.removeItem(collection.uri) else manager.download(collection)
            onDismiss()
        },
    )
}

@Composable
fun EpisodeDownloadMenu(
    episode: Episode,
    artworkUrl: String?,
    extraActions: @Composable ((dismiss: () -> Unit) -> Unit)? = null,
) {
    val manager = rememberDownloadManager()
    val removable = hasDownloadRequest(manager, episode.uri)
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.download_episode_actions))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(if (removable) R.string.download_cd_remove else R.string.download_cd_download)) },
                leadingIcon = { Icon(Icons.Rounded.ArrowCircleDown, contentDescription = null) },
                onClick = {
                    if (removable) manager.removeItem(episode.uri)
                    else manager.download(
                        episode.uri, DownloadKind.EPISODE, episode.name, episode.showName, artworkUrl,
                        listOf(episode.uri),
                    )
                    expanded = false
                },
            )
            extraActions?.invoke { expanded = false }
        }
    }
}

@Composable
private fun hasDownloadRequest(manager: DownloadManager, uri: String): Boolean {
    fun requested(collections: List<DownloadCollection>) =
        collections.any { uri in it.items && uri !in it.excludedItems }

    return remember(manager, uri) { manager.collections.map(::requested).distinctUntilChanged() }
        .collectAsState(initial = requested(manager.collections.value)).value
}

private fun DownloadManager.download(collection: DownloadCollection) {
    download(
        collection.uri, collection.kind, collection.name, collection.subtitle, collection.imageUrl,
        collection.items.takeIf { it.isNotEmpty() },
    )
}
