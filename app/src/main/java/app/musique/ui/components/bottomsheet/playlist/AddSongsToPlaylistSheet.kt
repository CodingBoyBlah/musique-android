package app.musique.ui.components.bottomsheet.playlist

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.core.model.CoverSize
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.MusiqueSheetDefaults
import app.musique.ui.components.bottomsheet.SheetSectionLabel
import app.musique.ui.components.bottomsheet.SheetTitle
import app.musique.ui.components.musique.CapsuleSearchField
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType

/**
 * "Add to this playlist": search Spotify's catalog, or pick from the recommendations, and tap
 * the plus to append a song. Songs already in the playlist show a check.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddSongsToPlaylistSheet(
    playlistName: String,
    query: String,
    searching: Boolean,
    results: List<String>,
    suggestions: List<String>,
    inPlaylist: Set<String>,
    tracks: Map<String, Track>,
    onQueryChange: (String) -> Unit,
    onAdd: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(query) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val showing = if (text.isBlank()) suggestions else results

    MusiqueModalSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .padding(horizontal = MusiqueSheetDefaults.horizontalPadding)
        ) {
            SheetTitle(text = stringResource(R.string.playlist_add_to_this), subtitle = playlistName)
            Spacer(Modifier.height(12.dp))
            CapsuleSearchField(
                query = text,
                onQueryChange = {
                    text = it
                    onQueryChange(it)
                },
                placeholder = stringResource(R.string.playlist_add_songs_search),
                isLoading = searching,
                autoFocus = true,
                containerColor = MusiqueSheetDefaults.groupColor,
            )
            Spacer(Modifier.height(8.dp))
            if (text.isBlank() && suggestions.isNotEmpty()) {
                SheetSectionLabel(stringResource(R.string.playlist_recommended))
            }
            LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                if (text.isNotBlank() && !searching && results.isEmpty()) {
                    item(key = "none") {
                        Text(
                            text = stringResource(R.string.playlist_add_songs_no_results),
                            style = MusiqueType.cardSubtitle,
                            color = MusiqueColors.textTertiary,
                            modifier = Modifier.padding(vertical = 24.dp),
                        )
                    }
                }
                items(showing, key = { it }) { uri ->
                    AddableTrackRow(
                        track = tracks[uri],
                        added = uri in inPlaylist,
                        onAdd = { onAdd(uri) },
                    )
                }
            }
        }
    }
}

/** Song row with a trailing plus (or a check once it's in the playlist). */
@Composable
fun AddableTrackRow(
    track: Track?,
    added: Boolean,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 6.dp),
    ) {
        SmartImage(
            url = track?.album?.getCover(CoverSize.SMALL)?.uri?.let { ALBUM_COVER_URL + it },
            imageSize = 48.dp,
            shape = RoundedCornerShape(6.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track?.name.orEmpty(),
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
        if (track == null) {
            CircularProgressIndicator(
                strokeWidth = 2.dp,
                color = MusiqueColors.textTertiary,
                modifier = Modifier.size(18.dp),
            )
        } else {
            IconButton(onClick = onAdd, enabled = !added) {
                Icon(
                    imageVector = if (added) Icons.Rounded.CheckCircle else Icons.Rounded.AddCircleOutline,
                    contentDescription = stringResource(
                        if (added) R.string.playlist_added_check else R.string.common_add
                    ),
                    tint = if (added) MusiqueColors.textPrimary else MusiqueColors.textSecondary,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
    }
}
