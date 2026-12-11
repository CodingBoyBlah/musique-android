package app.musique.ui.components.bottomsheet.playlist

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.MusiqueSheetDefaults
import app.musique.ui.components.bottomsheet.PillButton
import app.musique.ui.components.bottomsheet.SheetContent
import app.musique.ui.components.bottomsheet.SheetExplainer
import app.musique.ui.components.bottomsheet.TonalPillButton
import app.musique.ui.notifications.InAppNotificationController
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.bottomsheet.PlaylistInviteUiState
import app.musique.ui.viewmodel.bottomsheet.PlaylistInviteViewModel

/** Sheet showing a collaborative playlist invite link with Copy link and Share actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistInviteBottomSheet(
    playlistId: String,
    playlistName: String,
    viewModel: PlaylistInviteViewModel,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()

    LaunchedEffect(playlistId) {
        viewModel.load(playlistId)
    }

    MusiqueModalSheet(onDismissRequest = onDismiss) {
        SheetContent {
            SheetExplainer(
                icon = Icons.Rounded.GroupAdd,
                title = stringResource(R.string.playlist_invite_collaborators),
                body = stringResource(R.string.playlist_invite_sheet_desc, playlistName),
                extra = {
                    when (val s = state) {
                        PlaylistInviteUiState.Loading -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 20.dp),
                            ) {
                                CircularProgressIndicator(
                                    color = MusiqueColors.textPrimary,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = stringResource(R.string.playlist_invite_generating),
                                    style = MusiqueType.cardSubtitle,
                                    color = MusiqueColors.textSecondary,
                                )
                            }
                        }

                        is PlaylistInviteUiState.Error -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = s.message?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.error_unknown),
                                    style = MusiqueType.cardSubtitle,
                                    color = MusiqueSheetDefaults.destructive,
                                )
                                TonalPillButton(
                                    text = stringResource(R.string.common_retry),
                                    icon = Icons.Rounded.Refresh,
                                    onClick = { viewModel.load(playlistId, force = true) },
                                )
                            }
                        }

                        is PlaylistInviteUiState.Ready -> {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MusiqueSheetDefaults.groupShape)
                                        .background(MusiqueSheetDefaults.groupColor)
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                ) {
                                    Text(
                                        text = s.link,
                                        style = MusiqueType.cardSubtitle,
                                        color = MusiqueColors.textPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                PillButton(
                                    text = stringResource(R.string.playlist_invite_share_link),
                                    icon = Icons.Rounded.IosShare,
                                    onClick = {
                                        copyInviteLink(context, playlistName, s.link)
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            putExtra(
                                                Intent.EXTRA_TEXT,
                                                context.getString(R.string.playlist_invite_message, s.link),
                                            )
                                            type = "text/plain"
                                        }
                                        context.startActivity(
                                            Intent.createChooser(
                                                shareIntent,
                                                context.getString(R.string.playlist_invite_collaborators),
                                            )
                                        )
                                    },
                                )
                                TonalPillButton(
                                    text = stringResource(R.string.playlist_copy_link),
                                    icon = Icons.Rounded.ContentCopy,
                                    onClick = {
                                        copyInviteLink(context, playlistName, s.link)
                                        InAppNotificationController.show(
                                            context.getString(R.string.playlist_invite_copied),
                                            durationMillis = 2000L,
                                        )
                                    },
                                )
                            }
                        }
                    }
                },
            )
        }
    }
}

private fun copyInviteLink(context: Context, label: String, link: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, link))
}
