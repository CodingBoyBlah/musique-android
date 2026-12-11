package app.musique.ui.components.bottomsheet.playlist

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetButtonRow
import app.musique.ui.components.bottomsheet.SheetContent
import app.musique.ui.components.bottomsheet.SheetDivider
import app.musique.ui.components.bottomsheet.SheetSwitchRow
import app.musique.ui.components.bottomsheet.SheetTextField
import app.musique.ui.components.bottomsheet.SheetTitle
import app.musique.ui.notifications.InAppNotificationController
import app.musique.ui.viewmodel.bottomsheet.CreatePlaylistViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreatePlaylistBottomSheet(
    viewModel: CreatePlaylistViewModel,
    requestId: String,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
    modifier: Modifier = Modifier,
    playlistId: String? = null,
    initialName: String = "",
    initialDescription: String = "",
    initialPublic: Boolean = true,
    initialCollaborative: Boolean = false,
    /** Songs the new playlist starts with ("New playlist" from the add-to-playlist sheet). */
    trackUris: List<String> = emptyList(),
    onCreatedPlaylist: ((CreatePlaylistViewModel.SavedPlaylist) -> Unit)? = null,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = playlistId == null)
    val coroutineScope = rememberCoroutineScope()
    val isEditMode = playlistId != null

    var name by rememberSaveable(requestId, playlistId) {
        mutableStateOf(initialName.takeIf { isEditMode || it.isNotEmpty() })
    }
    var description by rememberSaveable(requestId, playlistId) { mutableStateOf(initialDescription) }
    var isPublic by rememberSaveable(requestId, playlistId) { mutableStateOf(initialPublic) }
    var isCollaborative by rememberSaveable(requestId, playlistId) { mutableStateOf(initialCollaborative) }
    var isSaving by rememberSaveable(requestId) { mutableStateOf(false) }

    LaunchedEffect(requestId, playlistId) {
        if (name == null) {
            name = viewModel.nextPlaylistName { context.getString(R.string.playlist_default_name, it) }
        }
    }

    LaunchedEffect(requestId) {
        viewModel.result.collect { result ->
            isSaving = false
            result.fold(
                onSuccess = { playlist ->
                    InAppNotificationController.show(
                        context.getString(
                            when {
                                isEditMode -> R.string.toast_playlist_updated
                                !playlist.addedRequestedSongs -> R.string.playlist_created_songs_failed
                                trackUris.isNotEmpty() -> R.string.playlist_created_with_songs
                                else -> R.string.playlist_created
                            }
                        ),
                        durationMillis = 2000L,
                    )
                    onDismiss()
                    onCreated(playlist.id)
                    onCreatedPlaylist?.invoke(playlist)
                },
                onFailure = { error ->
                    val message = error.message ?: context.getString(R.string.error_unknown)
                    InAppNotificationController.show(message, durationMillis = 3000L)
                }
            )
        }
    }

    MusiqueModalSheet(
        onDismissRequest = {
            if (!isSaving) {
                coroutineScope.launch {
                    sheetState.hide()
                    onDismiss()
                }
            }
        },
        sheetState = sheetState,
        modifier = modifier,
    ) {
        SheetContent(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            spacing = 16.dp
        ) {
            SheetTitle(
                text = if (isEditMode) stringResource(R.string.createplaylist_edit_title)
                else stringResource(R.string.playlist_give_name)
            )

            SheetActionGroup {
                SheetTextField(
                    value = name.orEmpty(),
                    onValueChange = { name = it },
                    placeholder = stringResource(R.string.playlist_name),
                    enabled = name != null && !isSaving,
                )
                SheetDivider()
                SheetTextField(
                    value = description,
                    onValueChange = { description = it },
                    placeholder = stringResource(R.string.playlist_desc_optional),
                    singleLine = false,
                    maxLines = 3,
                )
            }

            SheetActionGroup {
                SheetSwitchRow(
                    label = stringResource(R.string.playlist_public),
                    supportingText = stringResource(
                        if (isPublic) R.string.sheet_playlist_public_desc
                        else R.string.sheet_playlist_private_desc
                    ),
                    checked = isPublic,
                    onCheckedChange = { isPublic = it },
                    enabled = !isCollaborative,
                )
                SheetDivider()
                SheetSwitchRow(
                    label = stringResource(R.string.playlist_collaborative),
                    supportingText = stringResource(R.string.playlist_others),
                    checked = isCollaborative,
                    onCheckedChange = { collaborative ->
                        isCollaborative = collaborative
                        if (collaborative) isPublic = false
                    },
                )
            }

            SheetButtonRow(
                primaryText = when {
                    isSaving && isEditMode -> stringResource(R.string.createplaylist_saving)
                    isSaving -> stringResource(R.string.createplaylist_creating)
                    isEditMode -> stringResource(R.string.common_save)
                    else -> stringResource(R.string.common_create)
                },
                primaryEnabled = !name.isNullOrBlank() && !isSaving,
                onPrimary = {
                    if (isSaving) return@SheetButtonRow
                    isSaving = true
                    if (isEditMode) {
                        viewModel.modifyPlaylist(
                            playlistId = playlistId,
                            name = name.orEmpty().trim(),
                            description = description.trim().ifEmpty { "" },
                            isPublic = isPublic,
                            isCollaborative = isCollaborative,
                        )
                    } else {
                        viewModel.createPlaylist(
                            requestId = requestId,
                            name = name.orEmpty().trim(),
                            description = description.trim().ifEmpty { "" },
                            isPublic = isPublic,
                            isCollaborative = isCollaborative,
                            trackUris = trackUris,
                        )
                    }
                },
                secondaryText = stringResource(R.string.common_cancel),
                onSecondary = {
                    if (!isSaving) {
                        coroutineScope.launch {
                            sheetState.hide()
                            onDismiss()
                        }
                    }
                },
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}
