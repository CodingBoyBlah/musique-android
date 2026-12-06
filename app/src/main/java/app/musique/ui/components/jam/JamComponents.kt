package app.musique.ui.components.jam

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import app.musique.R
import app.musique.core.jam.Jam
import app.musique.core.jam.JamMember
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.GlobalPopupController
import app.musique.ui.PopupSpec
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueSheetDefaults
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.jam.JamViewModel

/** Opens the Jam sheet (participants, invite, settings; or start/join when not in one). */
fun openJamSheet() {
    GlobalPopupController.show(PopupSpec.Jam())
}

/** A member's picture, or their initial while it loads or when they have none. */
@Composable
fun JamAvatar(
    member: JamMember,
    size: Dp,
    modifier: Modifier = Modifier,
    ringColor: Color = Color.Transparent,
    ringWidth: Dp = 0.dp,
) {
    val hide = LocalUiSettings.current.screenshotMode && member.you
    val name = if (hide) stringResource(R.string.screenshot_mode_username) else member.name
    val image = if (hide) null else member.image
    val accent = MaterialTheme.colorScheme.primary
    Box(
        modifier = modifier
            .size(size)
            .background(ringColor, CircleShape)
            .padding(ringWidth)
            .clip(CircleShape)
            .background(if (member.host) accent.copy(alpha = 0.32f) else MusiqueColors.avatarPlaceholder),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = name.take(1).uppercase().ifEmpty { "?" },
            style = if (size >= 48.dp) MusiqueType.sectionTitle else MusiqueType.caption,
            fontWeight = FontWeight.SemiBold,
            color = MusiqueColors.textPrimary,
        )
        if (!image.isNullOrEmpty()) {
            SmartImage(url = image, imageSize = size - ringWidth * 2, shape = CircleShape)
        }
    }
}

/** Overlapping avatars, host first, with a "+n" chip past [maxVisible]. */
@Composable
fun JamFacepile(
    members: List<JamMember>,
    modifier: Modifier = Modifier,
    maxVisible: Int = 3,
    avatarSize: Dp = 24.dp,
    ringColor: Color = MusiqueColors.canvas,
) {
    val ordered = members.sortedByDescending { it.host }
    val visible = ordered.take(maxVisible)
    val extra = ordered.size - visible.size
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(-(avatarSize / 3)),
    ) {
        visible.forEach { JamAvatar(it, avatarSize, ringColor = ringColor, ringWidth = 1.5.dp) }
        if (extra > 0) {
            Box(
                modifier = Modifier
                    .size(avatarSize)
                    .background(ringColor, CircleShape)
                    .padding(1.5.dp)
                    .clip(CircleShape)
                    .background(MusiqueColors.chrome),
                contentAlignment = Alignment.Center,
            ) {
                Text("+$extra", style = MusiqueType.caption, color = MusiqueColors.textSecondary)
            }
        }
    }
}

/** "Your Jam" for the host, "Ana's Jam" for guests. */
@Composable
fun jamTitle(jam: Jam): String {
    val host = jam.host
    return when {
        jam.owner || host == null -> stringResource(R.string.jam_banner_host)
        LocalUiSettings.current.screenshotMode && host.you -> stringResource(R.string.jam_banner_host)
        else -> stringResource(R.string.jam_banner_guest, host.name)
    }
}

/**
 * Now playing: a pill over the title while in a Jam, like Spotify's Jam header. Tapping it opens
 * the Jam sheet. Renders nothing outside a Jam.
 */
@Composable
fun JamNowPlayingBanner(modifier: Modifier = Modifier) {
    if (LocalInspectionMode.current) return
    val viewModel: JamViewModel = hiltViewModel()
    val jam by viewModel.jam.collectAsState()
    AnimatedVisibility(
        visible = jam != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier,
    ) {
        val current = jam ?: return@AnimatedVisibility
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(CircleShape)
                .background(MusiqueColors.fillOnArtwork)
                .clickable(onClick = ::openJamSheet)
                .padding(start = 6.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
        ) {
            if (current.members.isEmpty()) {
                Icon(Icons.Rounded.Groups, null, tint = MusiqueColors.textPrimary, modifier = Modifier.size(20.dp))
            } else {
                JamFacepile(current.members, avatarSize = 22.dp, ringColor = Color(0xFF2A2A2A))
            }
            Spacer(Modifier.width(8.dp))
            Column {
                Text(
                    text = jamTitle(current),
                    style = MusiqueType.caption.copy(fontWeight = FontWeight.SemiBold),
                    color = MusiqueColors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val status = when {
                    current.paused -> stringResource(R.string.jam_paused_by_host)
                    else -> stringResource(R.string.jam_banner_count, current.members.size.coerceAtLeast(1))
                }
                Text(status, style = MusiqueType.caption, color = MusiqueColors.textSecondary, maxLines = 1)
            }
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = stringResource(R.string.jam_manage),
                tint = MusiqueColors.textSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Mini player: a small Jam mark next to the title while in a Jam. Nothing otherwise. */
@Composable
fun JamMiniPlayerBadge(modifier: Modifier = Modifier) {
    if (LocalInspectionMode.current) return
    val viewModel: JamViewModel = hiltViewModel()
    val jam by viewModel.jam.collectAsState()
    val current = jam ?: return
    val description = jamTitle(current)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(CircleShape)
            .clickable(onClick = ::openJamSheet)
            .semantics { contentDescription = description }
            .padding(2.dp),
    ) {
        if (current.members.size > 1) {
            JamFacepile(current.members, maxVisible = 2, avatarSize = 18.dp, ringColor = MusiqueColors.chrome)
        } else {
            Icon(
                Icons.Rounded.Groups,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Device picker: the Jam row Spotify shows above the device list. "Start a Jam" outside one,
 * the Jam with its people inside one. Either way it opens the Jam sheet.
 */
@Composable
fun JamDevicesEntry(modifier: Modifier = Modifier) {
    if (LocalInspectionMode.current) return
    val viewModel: JamViewModel = hiltViewModel()
    val jam by viewModel.jam.collectAsState()
    val accent = MaterialTheme.colorScheme.primary
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MusiqueSheetDefaults.groupColor)
            .clickable(onClick = ::openJamSheet)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        val current = jam
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(if (current != null) accent else Color.White.copy(alpha = 0.1f)),
        ) {
            Icon(
                Icons.Rounded.Groups,
                contentDescription = null,
                tint = if (current != null) MaterialTheme.colorScheme.onPrimary else MusiqueColors.textPrimary,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = if (current != null) jamTitle(current) else stringResource(R.string.jam_devices_entry_idle),
                style = MusiqueType.rowTitle,
                color = if (current != null) accent else MusiqueColors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (current != null) {
                    stringResource(R.string.jam_banner_count, current.members.size.coerceAtLeast(1))
                } else {
                    stringResource(R.string.jam_devices_entry_idle_desc)
                },
                style = MusiqueType.cardSubtitle,
                color = MusiqueColors.textTertiary,
                maxLines = 1,
            )
        }
        if (current != null && current.members.isNotEmpty()) {
            JamFacepile(current.members, avatarSize = 24.dp, ringColor = MusiqueSheetDefaults.groupColor)
            Spacer(Modifier.width(6.dp))
        }
        Icon(
            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MusiqueColors.textTertiary,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * Queue rows: the avatar of whoever added [trackUri] to the Jam queue, as Spotify shows it.
 * Nothing outside a Jam or for songs nobody queued.
 */
@Composable
fun JamAddedByAvatar(trackUri: String, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    if (LocalInspectionMode.current) return
    val viewModel: JamViewModel = hiltViewModel()
    val jam by viewModel.jam.collectAsState()
    val adder = jam?.adderOf(trackUri) ?: return
    val description = stringResource(R.string.jam_added_by, adder.name)
    JamAvatar(
        member = adder,
        size = size,
        modifier = modifier.semantics { contentDescription = description },
    )
}

/**
 * Context menus: Spotify's "Start a Jam". Plays [contextUri] / [trackUri] here (when given), opens
 * the Jam around it and shows the Jam sheet. Nothing while already in a Jam or before Spotify is
 * connected. Leave both null to start the Jam around what is already playing.
 */
@Composable
fun JamStartMenuGroup(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    contextUri: String? = null,
    trackUri: String? = null,
) {
    if (LocalInspectionMode.current) return
    val viewModel: JamViewModel = hiltViewModel()
    val jam by viewModel.jam.collectAsState()
    val available by viewModel.available.collectAsState()
    if (jam != null || !available) return
    SheetActionGroup(modifier) {
        SheetActionRow(
            label = stringResource(R.string.jam_start_with_this),
            supportingText = stringResource(R.string.jam_start_with_this_desc),
            icon = Icons.Rounded.Groups,
            onClick = {
                onDismiss()
                viewModel.startWith(contextUri, trackUri)
                openJamSheet()
            },
        )
    }
}
