package app.musique.ui.components.bottomsheet.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.core.model.CoverSize
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.MusiqueSheetDefaults
import app.musique.ui.components.bottomsheet.PillButton
import app.musique.ui.components.bottomsheet.SheetTitle
import app.musique.ui.components.bottomsheet.TonalPillButton
import app.musique.ui.components.musique.CapsuleSearchField
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.bottomsheet.AddToPlaylistViewModel
import app.musique.ui.viewmodel.bottomsheet.AddToPlaylistViewModel.PlaylistPickerState
import app.musique.ui.viewmodel.bottomsheet.AddToPlaylistViewModel.PlaylistUi
import kotlinx.coroutines.launch

/**
 * Spotify's "Add to playlist": a New playlist button, a playlist filter and your playlists.
 * One song gets checkmarks (ticked = already in it) applied with Done; several songs are added
 * on tap, with the "Already added" question when some of them are in that playlist.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToPlaylistBottomSheet(
    viewModel: AddToPlaylistViewModel,
    tracks: List<Track>,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val trackUris = remember(tracks) { tracks.map { it.uri }.toSet() }
    var attempt by remember { mutableStateOf(0) }
    val pickerState by remember(viewModel, trackUris, attempt) { viewModel.playlistsFor(trackUris) }
        .collectAsState(initial = PlaylistPickerState())
    val playlists = pickerState.playlists
    val single = tracks.size == 1

    var filter by remember { mutableStateOf("") }
    /** Single-song mode: playlist id -> ticked, only for rows the user changed. */
    val toggled = remember { mutableStateMapOf<String, Boolean>() }
    var duplicateTarget by remember { mutableStateOf<PlaylistUi?>(null) }

    fun close() {
        scope.launch {
            sheetState.hide()
            onDismiss?.invoke()
        }
    }

    val visible = remember(playlists, filter) {
        if (filter.isBlank()) playlists
        else playlists.filter { it.name.contains(filter.trim(), ignoreCase = true) }
    }

    MusiqueModalSheet(
        onDismissRequest = { onDismiss?.invoke() },
        sheetState = sheetState,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MusiqueSheetDefaults.horizontalPadding)
                .padding(bottom = 16.dp)
        ) {
            SheetTitle(text = stringResource(R.string.menu_add_to_playlist))
            TrackInfoHeader(tracks = tracks)
            Spacer(Modifier.height(14.dp))

            TonalPillButton(
                text = stringResource(R.string.playlist_new),
                onClick = {
                    GlobalPopupController.show(
                        PopupSpec.CreatePlaylist(trackUris = tracks.map { it.uri })
                    )
                    close()
                },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )

            Spacer(Modifier.height(12.dp))
            CapsuleSearchField(
                query = filter,
                onQueryChange = { filter = it },
                placeholder = stringResource(R.string.playlist_find),
                containerColor = MusiqueSheetDefaults.groupColor,
            )
            Spacer(Modifier.height(8.dp))

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                contentPadding = PaddingValues(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (pickerState.failed) {
                    item(key = "retry") {
                        Text(
                            text = stringResource(R.string.playlist_picker_load_failed),
                            style = MusiqueType.cardSubtitle,
                            color = MusiqueColors.textSecondary,
                        )
                        TextButton(onClick = { attempt++ }) {
                            Text(stringResource(R.string.common_retry))
                        }
                    }
                } else if (visible.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            text = stringResource(
                                when {
                                    pickerState.loading -> R.string.common_loading
                                    playlists.isEmpty() -> R.string.playlist_none_yet
                                    else -> R.string.playlist_none_match
                                }
                            ),
                            style = MusiqueType.cardSubtitle,
                            color = MusiqueColors.textTertiary,
                            modifier = Modifier.padding(vertical = 24.dp).fillMaxWidth(),
                        )
                    }
                }
                items(items = visible, key = { it.id }) { playlist ->
                    val contents = playlist.contents
                    val existing = contents?.matchingUris?.size ?: 0
                    val containsAll = trackUris.isNotEmpty() && existing == trackUris.size
                    val ticked = toggled[playlist.id] ?: containsAll
                    PlaylistItem(
                        playlistName = playlist.name,
                        artworkUrl = playlist.artworkUrl,
                        subtitle = when {
                            playlist.contentsFailed -> stringResource(R.string.playlist_picker_check_failed)
                            contents == null -> stringResource(R.string.common_loading)
                            !single && existing > 0 ->
                                stringResource(R.string.playlist_some_already_in, existing)
                            else -> stringResource(R.string.count_tracks, contents.length)
                        },
                        checkMode = single,
                        ticked = ticked,
                        enabled = contents != null,
                        onClick = {
                            if (single) {
                                val next = !ticked
                                if (next == containsAll) toggled.remove(playlist.id) else toggled[playlist.id] = next
                            } else if (existing > 0) {
                                duplicateTarget = playlist
                            } else {
                                viewModel.addToPlaylist(tracks, playlist)
                                close()
                            }
                        },
                    )
                }
            }

            if (single) {
                Spacer(Modifier.height(12.dp))
                PillButton(
                    text = stringResource(R.string.common_done),
                    enabled = !pickerState.loading && playlists.none { it.id in toggled && it.contents == null },
                    onClick = {
                        val add = playlists.filter { toggled[it.id] == true && it.contents?.matchingUris?.isEmpty() == true }
                        val remove = playlists.filter { toggled[it.id] == false && it.contents?.matchingUris?.isNotEmpty() == true }
                        viewModel.applySelection(tracks.first(), add, remove)
                        close()
                    },
                )
            }
        }
    }

    duplicateTarget?.let { playlist ->
        val missing = tracks.filter { it.uri !in playlist.contents?.matchingUris.orEmpty() }
        val allPresent = missing.isEmpty()
        AlertDialog(
            onDismissRequest = { duplicateTarget = null },
            containerColor = MusiqueColors.cardRaised,
            title = { Text(stringResource(R.string.playlist_already_added), color = MusiqueColors.textPrimary) },
            text = {
                Text(
                    stringResource(
                        if (allPresent) R.string.playlist_already_added_all else R.string.playlist_already_added_some,
                        playlist.name,
                    ),
                    color = MusiqueColors.textSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    duplicateTarget = null
                    viewModel.addToPlaylist(if (allPresent) tracks else missing, playlist)
                    close()
                }) {
                    Text(
                        stringResource(if (allPresent) R.string.playlist_add_anyway else R.string.playlist_add_new_ones),
                        color = MusiqueColors.textPrimary,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    duplicateTarget = null
                    if (!allPresent) {
                        viewModel.addToPlaylist(tracks, playlist)
                        close()
                    }
                }) {
                    Text(
                        stringResource(if (allPresent) R.string.playlist_dont_add else R.string.playlist_add_all),
                        color = MusiqueColors.textSecondary,
                    )
                }
            },
        )
    }
}

@Composable
fun TrackInfoHeader(tracks: List<Track>) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (tracks.size == 1) {
            val track = tracks.first()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.size(56.dp)
                ) {
                    val artworkUrl = remember(track) {
                        ALBUM_COVER_URL + (track.album?.getCover(CoverSize.MEDIUM)?.uri ?: "")
                    }
                    SmartImage(
                        url = artworkUrl,
                        contentDescription = stringResource(R.string.common_artwork),
                        modifier = Modifier.fillMaxSize(),
                        monochrome = LocalUiSettings.current.monochromeTracks
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.name,
                        style = MusiqueType.cardTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = track.artists.joinToString(", ") { it.name },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                tracks.take(3).forEach { track ->
                    val artworkUrl = remember(track) {
                        ALBUM_COVER_URL + (track.album?.getCover(CoverSize.SMALL)?.uri ?: "")
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.size(48.dp)
                    ) {
                        if (artworkUrl.isNotBlank()) {
                            SmartImage(
                                url = artworkUrl,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                monochrome = LocalUiSettings.current.monochromeTracks
                            )
                        } else {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.MusicNote,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = stringResource(R.string.queue_tracks_selected, tracks.size),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PlaylistItem(
    playlistName: String,
    artworkUrl: String?,
    subtitle: String,
    checkMode: Boolean,
    ticked: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
            .padding(vertical = 6.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MusiqueSheetDefaults.groupColor)
        ) {
            if (!artworkUrl.isNullOrBlank()) {
                SmartImage(
                    url = artworkUrl,
                    contentDescription = null,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxSize(),
                    monochrome = LocalUiSettings.current.monochromeImages
                )
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.PlaylistAdd,
                    contentDescription = null,
                    tint = MusiqueColors.textTertiary
                )
            }
        }

        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = playlistName,
                style = MusiqueType.rowTitle,
                color = MusiqueColors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MusiqueType.rowSubtitle,
                color = MusiqueColors.textTertiary,
                maxLines = 1
            )
        }

        Spacer(Modifier.width(8.dp))

        if (!enabled) return@Row
        if (checkMode) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(if (ticked) MusiqueColors.textPrimary else Color.Transparent)
                    .then(
                        if (ticked) Modifier
                        else Modifier.background(Color.White.copy(alpha = 0.12f), CircleShape)
                    )
            ) {
                if (ticked) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = stringResource(R.string.in_playlist),
                        tint = MusiqueColors.cardRaised,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        } else {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = stringResource(R.string.common_add),
                tint = MusiqueColors.textPrimary,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
