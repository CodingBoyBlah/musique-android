package app.musique.ui.screens.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.musique.ALBUM_COVER_URL
import app.musique.OutifyApplication
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.downloads.DownloadCollection
import app.musique.core.downloads.DownloadManager
import app.musique.core.model.CoverSize
import app.musique.core.model.PlayableAudio
import app.musique.core.model.getCover
import app.musique.ui.components.SmartImage
import app.musique.ui.components.musique.AppleListRow
import app.musique.ui.components.musique.DownloadButton
import app.musique.ui.components.musique.DownloadedIndicator
import app.musique.ui.components.musique.LargeTitleTopBar
import app.musique.ui.components.musique.PlayShuffleRow
import app.musique.ui.components.musique.rememberDownloadManager
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType

@Composable
internal fun DownloadedLibrary(
    online: Boolean,
    onClearFilter: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val manager = rememberDownloadManager()
    val application = LocalContext.current.applicationContext as OutifyApplication
    val offlinePlayback = remember(application) { application.offlinePlayback.get() }
    val collections by manager.collections.collectAsState()
    val downloaded by manager.downloaded.collectAsState()
    var selectedUri by rememberSaveable { mutableStateOf<String?>(null) }
    val visible = remember(collections, downloaded) {
        collections.filter { collection -> collection.wantedItems.any { it in downloaded } }
            .sortedByDescending { it.addedAt }
    }
    val selected = visible.firstOrNull { it.uri == selectedUri }
    val selectedItems = remember(selected, downloaded) {
        selected?.wantedItems.orEmpty().filter { it in downloaded }
    }
    val audio by produceState<Map<String, PlayableAudio>>(emptyMap(), manager, selectedItems) {
        value = manager.savedAudio(selectedItems)
    }
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    BackHandler(selected != null) { selectedUri = null }

    Box(modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        LazyColumn(
            contentPadding = PaddingValues(
                top = statusBar + MusiqueDimens.topBarHeight + 4.dp,
                bottom = ScreenBottomPadding + 16.dp,
            ),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (selected == null) {
                item(key = "filter") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp)) {
                        LibraryChipPill(
                            label = stringResource(R.string.library_filter_downloaded),
                            selected = true,
                            onClick = { if (online) onClearFilter() },
                        )
                    }
                }
                if (!online) item(key = "status") {
                    Text(
                        stringResource(R.string.downloads_offline_title),
                        style = MusiqueType.rowSubtitle,
                        color = MusiqueColors.textSecondary,
                        modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
                    )
                }
                if (visible.isEmpty()) item(key = "empty") {
                    LibraryEmptyState(
                        stringResource(R.string.downloads_empty_title),
                        stringResource(R.string.downloads_empty_message),
                    )
                }
                itemsIndexed(visible, key = { _, collection -> collection.uri }) { _, collection ->
                    val singleItem = DownloadManager.isDownloadable(collection.uri)
                    AppleListRow(
                        title = collection.name,
                        subtitle = collection.subtitle,
                        leading = { DownloadArtwork(collection.imageUrl) },
                        trailing = {
                            if (singleItem) DownloadButton(collection)
                            else Icon(Icons.Rounded.ChevronRight, null, tint = MusiqueColors.textTertiary)
                        },
                        onClick = {
                            if (singleItem) offlinePlayback.play(listOf(collection.uri))
                            else selectedUri = collection.uri
                        },
                    )
                }
            } else {
                item(key = "actions") {
                    PlayShuffleRow(
                        onPlayClick = { offlinePlayback.play(selectedItems, contextUri = selected.uri) },
                        onShuffleClick = { offlinePlayback.play(selectedItems, shuffle = true, contextUri = selected.uri) },
                        download = { DownloadButton(selected) },
                        modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 12.dp),
                    )
                }
                itemsIndexed(selectedItems, key = { index, uri -> "$index:$uri" }) { _, uri ->
                    val item = audio[uri] ?: return@itemsIndexed
                    AppleListRow(
                        title = item.name,
                        subtitle = item.showName ?: item.artists?.joinToString { it.name },
                        leading = {
                            val cover = item.getCover(CoverSize.SMALL) ?: item.getCover(CoverSize.MEDIUM)
                            DownloadArtwork(cover?.uri?.let { ALBUM_COVER_URL + it })
                        },
                        trailing = { DownloadedIndicator(uri) },
                        onClick = { offlinePlayback.play(selectedItems, uri, contextUri = selected.uri) },
                    )
                }
            }
        }
        LargeTitleTopBar(
            title = selected?.name ?: stringResource(R.string.library_title),
            collapseFraction = 0f,
            onBack = if (selected != null) ({ selectedUri = null }) else null,
        )
    }
}

@Composable
private fun DownloadArtwork(url: String?) {
    SmartImage(url = url, imageSize = 48.dp, shape = RoundedCornerShape(6.dp))
}
