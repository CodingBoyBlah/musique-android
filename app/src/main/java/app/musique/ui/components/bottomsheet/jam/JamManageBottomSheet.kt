package app.musique.ui.components.bottomsheet.jam

import android.content.ClipData
import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import app.musique.R
import app.musique.core.jam.Jam
import app.musique.core.jam.JamMember
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.MusiqueSheetDefaults
import app.musique.ui.components.jam.JamAvatar
import app.musique.ui.components.jam.JamFacepile
import app.musique.ui.components.jam.jamTitle
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.jam.JamBusy
import app.musique.ui.viewmodel.jam.JamViewModel
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class JamMemberUi(
    val id: String,
    val name: String,
    val imageUrl: String,
    val isHost: Boolean,
    val isYou: Boolean,
)

/**
 * The Jam sheet, as on Spotify mobile. Outside a Jam: start one, or join one from a link or code.
 * Inside: who is in it, inviting (share, copy, QR), the host's settings and removing people,
 * and ending or leaving the Jam.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JamManageBottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: JamViewModel = hiltViewModel(),
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val jam by viewModel.jam.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val error by viewModel.error.collectAsState()
    val available by viewModel.available.collectAsState()

    var showJoin by remember { mutableStateOf(false) }
    var showCode by remember { mutableStateOf(false) }
    var confirmEnd by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<JamMember?>(null) }

    LaunchedEffect(available) {
        if (available) viewModel.refresh()
    }

    MusiqueModalSheet(onDismissRequest = onDismiss, sheetState = sheetState, modifier = modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(
                start = MusiqueSheetDefaults.horizontalPadding,
                end = MusiqueSheetDefaults.horizontalPadding,
                top = 4.dp,
                bottom = 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val current = jam
            item(key = "header") { JamSheetHeader(current) }

            error?.let { message ->
                item(key = "error") { JamErrorBanner(message) }
            }

            if (current == null) {
                item(key = "start") {
                    JamIdleActions(
                        available = available,
                        starting = busy == JamBusy.Starting,
                        enabled = available && busy == null,
                        onStart = viewModel::start,
                        onJoin = { showJoin = true },
                    )
                }
            } else {
                if (current.owner && !current.link.isNullOrBlank()) {
                    item(key = "invite") {
                        JamInviteActions(
                            link = current.link,
                            onShowCode = { showCode = true },
                        )
                    }
                }
                if (!current.owner) {
                    item(key = "guest") { JamGuestInfo(current) }
                }
                item(key = "people_label") { JamSectionLabel(stringResource(R.string.jam_participants)) }
                item(key = "people") {
                    JamParticipants(
                        jam = current,
                        removing = busy == JamBusy.Kicking,
                        onRemove = { confirmRemove = it },
                    )
                }
                if (current.owner) {
                    item(key = "settings_label") { JamSectionLabel(stringResource(R.string.jam_settings)) }
                    item(key = "settings") {
                        JamHostSettings(
                            jam = current,
                            enabled = busy == null,
                            onGuestsCanControl = viewModel::setGuestsCanControl,
                            onVolumeControl = viewModel::setGuestVolumeControl,
                        )
                    }
                }
                item(key = "end") {
                    JamEndButton(
                        isHost = current.owner,
                        busy = busy == JamBusy.Leaving,
                        enabled = busy == null,
                        onClick = { confirmEnd = true },
                    )
                }
            }
        }
    }

    if (showJoin) {
        JamJoinLinkDialog(
            viewModel = viewModel,
            onDismiss = { showJoin = false },
            onToken = { token ->
                showJoin = false
                onDismiss()
                GlobalPopupController.show(PopupSpec.JamJoin(token))
            },
        )
    }

    val link = jam?.link
    if (showCode && link != null) {
        JamCodeDialog(url = link, onDismiss = { showCode = false })
    }

    confirmRemove?.let { member ->
        JamConfirmDialog(
            title = stringResource(R.string.jam_remove_title, member.name),
            body = stringResource(R.string.jam_remove_body),
            confirm = stringResource(R.string.jam_remove),
            onConfirm = {
                confirmRemove = null
                viewModel.kick(member.id)
            },
            onDismiss = { confirmRemove = null },
        )
    }

    if (confirmEnd) {
        val host = jam?.owner == true
        JamConfirmDialog(
            title = stringResource(if (host) R.string.jam_end_title else R.string.jam_leave_title),
            body = stringResource(if (host) R.string.jam_end_body else R.string.jam_leave_body),
            confirm = stringResource(if (host) R.string.jam_end else R.string.jam_leave_confirm),
            onConfirm = {
                confirmEnd = false
                viewModel.leave()
            },
            onDismiss = { confirmEnd = false },
        )
    }
}

@Composable
private fun JamSheetHeader(jam: Jam?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (jam == null || jam.members.isEmpty()) {
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Groups,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(38.dp),
                )
            }
        } else {
            JamFacepile(
                members = jam.members,
                maxVisible = 4,
                avatarSize = 68.dp,
                ringColor = MusiqueColors.cardRaised,
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = if (jam == null) stringResource(R.string.jam_title) else jamTitle(jam),
            style = MusiqueType.heroTitle,
            color = MusiqueColors.textPrimary,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = if (jam == null) stringResource(R.string.jam_start_body)
            else pluralStringResource(R.plurals.jam_listeners, jam.members.size, jam.members.size),
            style = MusiqueType.body,
            color = MusiqueColors.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    }
}

@Composable
private fun JamSectionLabel(text: String) {
    Text(
        text = text,
        style = MusiqueType.sectionTitle.copy(fontWeight = FontWeight.Bold),
        color = MusiqueColors.textPrimary,
        modifier = Modifier.padding(top = 8.dp, start = 2.dp),
    )
}

@Composable
private fun JamErrorBanner(message: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Rounded.ErrorOutline, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(message, style = MusiqueType.rowSubtitle)
        }
    }
}

/* Not in a Jam */

@Composable
private fun JamIdleActions(
    available: Boolean,
    starting: Boolean,
    enabled: Boolean,
    onStart: () -> Unit,
    onJoin: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            onClick = onStart,
            enabled = enabled,
            colors = ButtonDefaults.buttonColors(
                containerColor = MusiqueColors.pillSelected,
                contentColor = MusiqueColors.onPillSelected,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp),
        ) {
            if (starting) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    color = MusiqueColors.onPillSelected,
                    modifier = Modifier.size(20.dp),
                )
            } else {
                Icon(Icons.Rounded.Groups, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.jam_start), style = MusiqueType.button)
            }
        }
        JamGroup {
            JamActionRow(
                icon = Icons.Rounded.QrCode2,
                title = stringResource(R.string.jam_join_existing),
                subtitle = stringResource(R.string.jam_join_body),
                onClick = onJoin,
            )
        }
        if (!available) {
            Text(
                stringResource(R.string.jam_unavailable),
                style = MusiqueType.caption,
                color = MusiqueColors.textTertiary,
                modifier = Modifier.padding(start = 2.dp),
            )
        }
    }
}

/* Inviting */

@Composable
private fun JamInviteActions(link: String, onShowCode: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    val shareText = stringResource(R.string.jam_share_invite_text, link)
    val chooserTitle = stringResource(R.string.jam_share_chooser)

    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000)
            copied = false
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        JamPillButton(
            icon = Icons.Rounded.Share,
            label = stringResource(R.string.jam_share_link),
            modifier = Modifier.weight(1f),
        ) {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
            }
            context.startActivity(Intent.createChooser(send, chooserTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        JamPillButton(
            icon = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            label = stringResource(if (copied) R.string.jam_copied else R.string.jam_copy_link),
            modifier = Modifier.weight(1f),
        ) {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Jam link", link)))
                copied = true
            }
        }
        JamPillButton(
            icon = Icons.Rounded.QrCode2,
            label = stringResource(R.string.jam_show_code),
            modifier = Modifier.weight(1f),
            onClick = onShowCode,
        )
    }
}

@Composable
private fun JamPillButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(MusiqueSheetDefaults.groupColor)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MusiqueColors.textPrimary, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(6.dp))
        Text(
            label,
            style = MusiqueType.caption.copy(fontWeight = FontWeight.SemiBold),
            color = MusiqueColors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/* Guests */

@Composable
private fun JamGuestInfo(jam: Jam) {
    JamGroup {
        JamActionRow(
            icon = Icons.Rounded.QueueMusic,
            title = stringResource(R.string.jam_add_songs),
            subtitle = when {
                jam.paused -> stringResource(R.string.jam_paused_by_host)
                jam.queueOnly -> stringResource(R.string.jam_guest_queue_only)
                else -> stringResource(R.string.jam_add_songs_desc)
            },
            onClick = null,
        )
    }
}

/* People */

@Composable
private fun JamParticipants(
    jam: Jam,
    removing: Boolean,
    onRemove: (JamMember) -> Unit,
) {
    val screenshotMode = LocalUiSettings.current.screenshotMode
    val developerName = stringResource(R.string.screenshot_mode_username)
    val members = remember(jam.members) { jam.members.sortedWith(compareByDescending<JamMember> { it.host }.thenByDescending { it.you }) }
    JamGroup {
        members.forEachIndexed { index, member ->
            if (index > 0) JamDivider()
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                JamAvatar(member, size = 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = if (screenshotMode && member.you) developerName else member.name,
                        style = MusiqueType.rowTitle,
                        color = MusiqueColors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val tags = buildList {
                        if (member.host) add(stringResource(R.string.jam_host))
                        if (member.you) add(stringResource(R.string.jam_you))
                        add(stringResource(if (member.listening || member.host) R.string.jam_listening else R.string.jam_controlling))
                    }
                    Text(
                        text = tags.joinToString(" · "),
                        style = MusiqueType.cardSubtitle,
                        color = MusiqueColors.textTertiary,
                        maxLines = 1,
                    )
                }
                if (jam.owner && !member.you && !member.host) {
                    TextButton(onClick = { onRemove(member) }, enabled = !removing) {
                        Icon(
                            Icons.Rounded.PersonRemove,
                            contentDescription = stringResource(R.string.jam_kick_member, member.name),
                            tint = MusiqueColors.textSecondary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

/* Host settings */

@Composable
private fun JamHostSettings(
    jam: Jam,
    enabled: Boolean,
    onGuestsCanControl: (Boolean) -> Unit,
    onVolumeControl: (Boolean) -> Unit,
) {
    JamGroup {
        JamSwitchRow(
            title = stringResource(R.string.jam_setting_control),
            subtitle = stringResource(R.string.jam_setting_control_desc),
            checked = jam.guestsCanControl,
            enabled = enabled,
            onChange = onGuestsCanControl,
        )
        JamDivider()
        JamSwitchRow(
            title = stringResource(R.string.jam_setting_volume),
            subtitle = stringResource(R.string.jam_setting_volume_desc),
            checked = jam.volumeControl,
            enabled = enabled,
            onChange = onVolumeControl,
        )
    }
}

@Composable
private fun JamSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MusiqueType.rowTitle, color = MusiqueColors.textPrimary)
            Text(subtitle, style = MusiqueType.cardSubtitle, color = MusiqueColors.textTertiary)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(checkedTrackColor = MaterialTheme.colorScheme.primary),
        )
    }
}

/* End / leave */

@Composable
private fun JamEndButton(isHost: Boolean, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = MusiqueSheetDefaults.groupColor,
            contentColor = MaterialTheme.colorScheme.error,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .heightIn(min = 52.dp),
    ) {
        if (busy) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
        } else {
            Icon(Icons.AutoMirrored.Rounded.ExitToApp, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(if (isHost) R.string.jam_end else R.string.jam_leave_confirm), style = MusiqueType.button)
        }
    }
}

/* Building blocks */

@Composable
private fun JamGroup(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MusiqueSheetDefaults.groupColor),
    ) { content() }
}

@Composable
private fun JamDivider() {
    Box(
        Modifier
            .padding(start = 14.dp)
            .fillMaxWidth()
            .height(0.5.dp)
            .background(MusiqueColors.hairline),
    )
}

@Composable
private fun JamActionRow(icon: ImageVector, title: String, subtitle: String, onClick: (() -> Unit)?) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.1f)),
        ) {
            Icon(icon, contentDescription = null, tint = MusiqueColors.textPrimary, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MusiqueType.rowTitle, color = MusiqueColors.textPrimary)
            Text(subtitle, style = MusiqueType.cardSubtitle, color = MusiqueColors.textTertiary)
        }
    }
}

@Composable
internal fun JamConfirmDialog(
    title: String,
    body: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MusiqueColors.cardRaised,
        titleContentColor = MusiqueColors.textPrimary,
        textContentColor = MusiqueColors.textSecondary,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirm, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.jam_cancel), color = MusiqueColors.textPrimary)
            }
        },
    )
}

/* QR code */

@Composable
private fun JamCodeDialog(url: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MusiqueColors.cardRaised,
        iconContentColor = MusiqueColors.textPrimary,
        titleContentColor = MusiqueColors.textPrimary,
        textContentColor = MusiqueColors.textSecondary,
        icon = { Icon(Icons.Rounded.QrCode2, contentDescription = null) },
        title = { Text(stringResource(R.string.jam_invite_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = stringResource(R.string.jam_invite_body),
                    style = MusiqueType.body,
                    textAlign = TextAlign.Center,
                )
                // A light background and quiet zone keep the code scannable in any theme.
                Surface(shape = RoundedCornerShape(24.dp), color = Color.White) {
                    QrCode(content = url, modifier = Modifier.padding(16.dp).size(220.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(url, style = MusiqueType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close), color = MusiqueColors.textPrimary)
            }
        },
    )
}

@Composable
private fun QrCode(content: String, modifier: Modifier = Modifier) {
    val matrix = remember(content) {
        QRCodeWriter().encode(
            content,
            BarcodeFormat.QR_CODE,
            0,
            0,
            mapOf<EncodeHintType, Any>(
                EncodeHintType.MARGIN to 0,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            ),
        )
    }
    Canvas(modifier = modifier) {
        val cell = size.width / matrix.width
        for (x in 0 until matrix.width) {
            for (y in 0 until matrix.height) {
                if (matrix.get(x, y)) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(x * cell, y * cell),
                        // tiny overdraw avoids hairline seams between modules
                        size = Size(cell + 0.5f, cell + 0.5f),
                    )
                }
            }
        }
    }
}
