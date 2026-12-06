package app.musique.ui.screens.library.playlist

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.musique.R
import app.musique.core.BlendMember
import app.musique.core.PlaylistFormatInfo
import app.musique.core.model.Playlist
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.components.bottomsheet.SheetContent
import app.musique.ui.components.bottomsheet.SheetDivider
import app.musique.ui.components.bottomsheet.SheetTitle
import app.musique.ui.components.musique.formatSongCountLabel
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType

/** Spotify allows up to 10 people in a Blend. */
const val BLEND_MAX_MEMBERS = 10

/**
 * A Blend's hero, like Spotify mobile: the generated cover, "A + B", every member's avatar
 * (tap for the member sheet), an invite button and the taste match when Spotify reports one.
 */
@Composable
fun BlendHeader(
    playlist: Playlist,
    artworkUrl: String?,
    info: PlaylistFormatInfo,
    onMembersClick: () -> Unit,
    onInviteClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val members = info.members
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(MusiqueDimens.detailArtworkSize)
                .shadow(20.dp, MusiqueShapes.artworkHero, ambientColor = Color.Black, spotColor = Color.Black)
                .clip(MusiqueShapes.artworkHero)
                .background(MusiqueColors.cardRaised),
            contentAlignment = Alignment.Center,
        ) {
            if (!artworkUrl.isNullOrBlank()) {
                SmartImage(
                    url = artworkUrl,
                    contentDescription = playlist.attributes.name,
                    shape = MusiqueShapes.artworkHero,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(Icons.Rounded.Album, null, tint = MusiqueColors.textTertiary, modifier = Modifier.size(64.dp))
            }
        }

        Spacer(Modifier.height(20.dp))
        Text(
            text = playlist.attributes.name,
            style = MusiqueType.heroTitle.copy(fontWeight = FontWeight.Bold, fontSize = 23.sp, lineHeight = 28.sp),
            color = MusiqueColors.textPrimary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (members.isNotEmpty()) {
                AvatarStack(
                    members = members,
                    size = 36.dp,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onMembersClick),
                )
            }
            if (members.size < BLEND_MAX_MEMBERS) {
                Spacer(Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .border(1.5.dp, Color.White.copy(alpha = 0.7f), CircleShape)
                        .clickable(onClick = onInviteClick),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.blend_invite),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        info.tasteMatch?.let { match ->
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.blend_taste_match, match),
                style = MusiqueType.caption,
                color = MusiqueColors.textPrimary,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.14f))
                    .clickable(onClick = onMembersClick)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = listOf(
                stringResource(R.string.blend_label),
                formatSongCountLabel(playlist.contents.size),
            ).joinToString(" · "),
            style = MusiqueType.rowSubtitle.copy(fontWeight = FontWeight.Medium),
            color = MusiqueColors.textSecondary,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
        val description = playlist.attributes.description.stripSpotifyHtml()
        if (description.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = description,
                style = MusiqueType.cardSubtitle,
                color = MusiqueColors.textSecondary,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun AvatarStack(
    members: List<BlendMember>,
    size: Dp,
    modifier: Modifier = Modifier,
    max: Int = 5,
) {
    val shown = members.take(max)
    val step = size * 0.62f
    val width = size + step * (shown.size - 1).coerceAtLeast(0)
    Box(modifier = modifier.width(width).height(size)) {
        shown.forEachIndexed { index, member ->
            MemberAvatar(
                member = member,
                size = size,
                modifier = Modifier
                    .offset(x = step * index)
                    .zIndex((shown.size - index).toFloat())
                    .border(2.dp, MusiqueColors.canvas, CircleShape),
            )
        }
    }
}

@Composable
fun MemberAvatar(member: BlendMember?, size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(MusiqueColors.avatarPlaceholder),
        contentAlignment = Alignment.Center,
    ) {
        val url = member?.imageUrl
        if (!url.isNullOrBlank()) {
            SmartImage(url = url, shape = CircleShape, imageSize = size, contentDescription = member.displayName)
        } else {
            val initial = member?.displayName?.firstOrNull()?.uppercaseChar()
            if (initial != null) {
                Text(
                    text = initial.toString(),
                    style = MusiqueType.caption.copy(fontSize = (size.value * 0.42f).sp),
                    color = MusiqueColors.textPrimary,
                )
            } else {
                Icon(Icons.Rounded.Person, null, tint = MusiqueColors.avatarPlaceholderIcon, modifier = Modifier.size(size * 0.6f))
            }
        }
    }
}

/** The small avatar on each Blend row: who the song was picked for. */
@Composable
fun BlendTrackAvatar(
    trackUri: String,
    info: PlaylistFormatInfo,
    onMemberClick: (BlendMember) -> Unit,
) {
    val users = info.contributors[trackUri].orEmpty()
    if (users.isEmpty()) return
    val members = users.mapNotNull { user -> info.members.firstOrNull { it.username == user } ?: BlendMember(user) }
    AvatarStack(
        members = members,
        size = 22.dp,
        max = 3,
        modifier = Modifier
            .clip(CircleShape)
            .clickable { onMemberClick(members.first()) },
    )
}

/** Everyone in the Blend, with invite and leave. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BlendMembersSheet(
    playlistName: String,
    info: PlaylistFormatInfo,
    inviteBusy: Boolean,
    onMemberClick: (BlendMember) -> Unit,
    onInvite: () -> Unit,
    onLeave: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmLeave by remember { mutableStateOf(false) }
    MusiqueModalSheet(onDismissRequest = onDismiss) {
        SheetContent(modifier = Modifier.verticalScroll(rememberScrollState())) {
            SheetTitle(
                text = stringResource(R.string.blend_members_title),
                subtitle = info.tasteMatch?.let { stringResource(R.string.blend_taste_match, it) },
            )
            SheetActionGroup {
                info.members.forEachIndexed { index, member ->
                    if (index > 0) SheetDivider(inset = 64.dp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onDismiss()
                                onMemberClick(member)
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        MemberAvatar(member, 36.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            member.displayName,
                            style = MusiqueType.rowTitle,
                            color = MusiqueColors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            SheetActionGroup {
                if (info.members.size < BLEND_MAX_MEMBERS) {
                    SheetActionRow(
                        label = stringResource(R.string.blend_invite_friends),
                        icon = Icons.Rounded.GroupAdd,
                        supportingText = stringResource(R.string.blend_invite_hint),
                        enabled = !inviteBusy,
                        onClick = onInvite,
                    )
                    SheetDivider()
                }
                SheetActionRow(
                    label = stringResource(R.string.blend_leave),
                    icon = Icons.AutoMirrored.Rounded.ExitToApp,
                    destructive = true,
                    onClick = { confirmLeave = true },
                )
            }
        }
    }
    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            containerColor = MusiqueColors.cardRaised,
            title = { Text(stringResource(R.string.blend_leave_confirm_title), color = MusiqueColors.textPrimary) },
            text = {
                Text(
                    stringResource(R.string.blend_leave_confirm_body, playlistName),
                    color = MusiqueColors.textSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmLeave = false
                    onDismiss()
                    onLeave()
                }) { Text(stringResource(R.string.blend_leave), color = Color(0xFFFF453A)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) {
                    Text(stringResource(R.string.common_cancel), color = MusiqueColors.textPrimary)
                }
            },
        )
    }
}

/** Copies the link and opens the share sheet, the way Spotify hands out a Blend invite. */
fun shareBlendInvite(context: Context, link: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText("Blend invite", link))
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, context.getString(R.string.blend_invite_message, link))
    }
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.blend_invite_friends)))
}

