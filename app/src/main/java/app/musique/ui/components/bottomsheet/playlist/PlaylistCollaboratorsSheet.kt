package app.musique.ui.components.bottomsheet.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.musique.R
import app.musique.core.model.Profile
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.components.bottomsheet.SheetContent
import app.musique.ui.components.bottomsheet.SheetDivider
import app.musique.ui.components.bottomsheet.SheetTitle
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.detail.PlaylistCollaborator

/** Lists the owner and every collaborator on a playlist, with profile navigation and invite. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistCollaboratorsSheet(
    collaborators: List<PlaylistCollaborator>,
    onMemberClick: (Profile) -> Unit,
    onInvite: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    MusiqueModalSheet(onDismissRequest = onDismiss) {
        SheetContent(modifier = Modifier.verticalScroll(rememberScrollState())) {
            SheetTitle(text = stringResource(R.string.playlist_collaborators_title))
            SheetActionGroup {
                collaborators.forEachIndexed { index, member ->
                    if (index > 0) SheetDivider(inset = 64.dp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onDismiss()
                                onMemberClick(member.profile)
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        CollaboratorAvatar(member = member)
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = member.name,
                                style = MusiqueType.rowTitle,
                                color = MusiqueColors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(
                                    if (member.isOwner) R.string.playlist_collaborator_owner
                                    else R.string.playlist_collaborator_role
                                ),
                                style = MusiqueType.cardSubtitle,
                                color = MusiqueColors.textSecondary,
                                maxLines = 1,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MusiqueColors.textTertiary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            if (onInvite != null) {
                SheetActionGroup {
                    SheetActionRow(
                        label = stringResource(R.string.playlist_invite_collaborators),
                        icon = Icons.Rounded.GroupAdd,
                        onClick = {
                            onDismiss()
                            onInvite()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CollaboratorAvatar(member: PlaylistCollaborator) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(MusiqueColors.avatarPlaceholder),
    ) {
        val url = member.imageUrl
        if (!url.isNullOrBlank()) {
            SmartImage(
                url = url,
                shape = CircleShape,
                imageSize = 36.dp,
                contentDescription = member.name,
            )
        } else {
            val initial = member.name.firstOrNull()?.uppercaseChar()
            if (initial != null) {
                Text(
                    text = initial.toString(),
                    style = MusiqueType.caption.copy(fontSize = 15.sp),
                    color = MusiqueColors.textPrimary,
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.Person,
                    contentDescription = null,
                    tint = MusiqueColors.avatarPlaceholderIcon,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
