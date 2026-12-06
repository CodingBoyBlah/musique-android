package app.musique.ui.screens.library.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.BlendInvitation
import app.musique.core.BlendInvitationMember
import app.musique.core.BlendMember
import app.musique.ui.components.SmartImage
import app.musique.ui.components.musique.ActionSquircleButton
import app.musique.ui.components.musique.AppleListRow
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.GroupedTrackItemContainer
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.notifications.InAppNotificationController
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import app.musique.ui.viewmodel.library.BlendViewModel
import app.musique.ui.viewmodel.library.InvitationState

private val BlendGradient = Brush.verticalGradient(listOf(Color(0xFF3D2A8C), Color(0xFF14102B), Color.Black))

/**
 * Spotify's Blend page: "Create a Blend" with an invite link for one friend, joining from an
 * invite link ([invitationId]), and the Blends you're in.
 */
@Composable
fun BlendScreen(
    viewModel: BlendViewModel,
    invitationId: String?,
    onBack: () -> Unit,
    onOpenPlaylist: (String) -> Unit,
) {
    val context = LocalContext.current
    val blends by viewModel.blends.collectAsState()
    val invitation by viewModel.invitation.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val lazyList = rememberLazyListState()
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 200.dp)

    LaunchedEffect(invitationId) { viewModel.load(invitationId) }
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is BlendViewModel.Event.ShareInvite -> {
                    InAppNotificationController.show(context.getString(R.string.blend_invite_copied), durationMillis = 2000L)
                    shareBlendInvite(context, event.link)
                }
                is BlendViewModel.Event.OpenBlend -> onOpenPlaylist(event.playlistUri)
                is BlendViewModel.Event.Failed -> InAppNotificationController.show(
                    event.reason?.takeIf { it.isNotBlank() }
                        ?: context.getString(if (invitationId != null) R.string.blend_join_failed else R.string.blend_invite_failed)
                )
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(BlendGradient)
    ) {
        LazyColumn(
            state = lazyList,
            contentPadding = PaddingValues(
                top = statusBarTop + MusiqueDimens.collapsedBarHeight + 16.dp,
                bottom = ScreenBottomPadding + 24.dp,
            ),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "hero") {
                if (invitationId != null) {
                    JoinHero(state = invitation, busy = busy, onJoin = { viewModel.join() }, onOpen = onOpenPlaylist)
                } else {
                    CreateHero(busy = busy, onInvite = { viewModel.createInvite() })
                }
            }

            val list = blends
            item(key = "blends_header") {
                SectionHeader(
                    title = stringResource(R.string.blends_title),
                    modifier = Modifier.padding(top = 28.dp, bottom = 10.dp),
                )
            }
            when {
                list == null -> item(key = "blends_loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                    }
                }
                list.isEmpty() -> item(key = "blends_empty") {
                    Text(
                        text = stringResource(R.string.blends_empty),
                        style = MusiqueType.cardSubtitle,
                        color = MusiqueColors.textSecondary,
                        modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 8.dp),
                    )
                }
                else -> itemsIndexed(list, key = { _, b -> b.playlist.uri }) { index, blend ->
                    GroupedTrackItemContainer(
                        index = index,
                        count = list.size,
                        containerColor = Color.White.copy(alpha = 0.08f),
                        dividerStartInset = 76.dp,
                    ) {
                        AppleListRow(
                            title = blend.playlist.attributes.name,
                            subtitle = blend.members.joinToString(", ") { it.displayName }
                                .ifBlank { stringResource(R.string.blend_label) },
                            onClick = { onOpenPlaylist(blend.playlist.uri) },
                            leading = {
                                val cover = blend.playlist.attributes.pictureId.takeIf { it.isNotBlank() }
                                    ?.let { "https://i.scdn.co/image/$it" }
                                if (cover != null) {
                                    SmartImage(url = cover, imageSize = MusiqueDimens.rowArtworkSize, shape = MusiqueShapes.artworkSmall)
                                } else {
                                    AvatarStack(members = blend.members, size = 28.dp, max = 2)
                                }
                            },
                        )
                    }
                }
            }
        }
        DetailFloatingTopBar(
            title = stringResource(if (invitationId != null) R.string.blend_join_title else R.string.blend_create),
            collapseFraction = collapseFraction,
            onBack = onBack,
            tintColor = Color(0xFF14102B),
        )
    }
}

@Composable
private fun CreateHero(busy: Boolean, onInvite: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 28.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(120.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.18f))
            )
            Box(
                modifier = Modifier
                    .offset(x = (-24).dp)
                    .size(120.dp)
                    .clip(CircleShape)
                    .border(2.dp, Color.White.copy(alpha = 0.8f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Add, null, tint = Color.White, modifier = Modifier.size(48.dp))
            }
        }
        Spacer(Modifier.height(24.dp))
        Text(
            text = stringResource(R.string.blend_create),
            style = MusiqueType.largeTitle,
            color = MusiqueColors.textPrimary,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.blend_create_description),
            style = MusiqueType.body,
            color = MusiqueColors.textSecondary,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        CallToAction(label = stringResource(R.string.blend_invite_send), busy = busy, onClick = onInvite)
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.blend_create_warning),
            style = MusiqueType.caption,
            color = MusiqueColors.textTertiary,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun JoinHero(
    state: InvitationState,
    busy: Boolean,
    onJoin: () -> Unit,
    onOpen: (String) -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 28.dp),
    ) {
        when (state) {
            InvitationState.None, InvitationState.Loading -> CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.padding(48.dp),
            )
            is InvitationState.Error -> Text(
                text = stringResource(R.string.blend_invite_unavailable),
                style = MusiqueType.heroTitle,
                color = MusiqueColors.textPrimary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(vertical = 48.dp),
            )
            is InvitationState.Ready -> {
                val invitation = state.invitation
                val people = buildList {
                    addAll(invitation.members)
                    invitation.recipient?.takeIf { r -> none { it.username == r.username } }?.let(::add)
                }.map { it.toMember() }
                if (people.isNotEmpty()) AvatarStack(members = people, size = 96.dp, max = 4)
                Spacer(Modifier.height(24.dp))
                Text(
                    text = invitation.title?.takeIf { it.isNotBlank() } ?: fallbackTitle(invitation),
                    style = MusiqueType.largeTitle,
                    color = MusiqueColors.textPrimary,
                    textAlign = TextAlign.Center,
                )
                invitation.subtitle?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(it, style = MusiqueType.body, color = MusiqueColors.textSecondary, textAlign = TextAlign.Center)
                }
                if (invitation.members.isNotEmpty() && !invitation.membersTitle.isNullOrBlank()) {
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = invitation.membersTitle,
                        style = MusiqueType.eyebrow,
                        color = MusiqueColors.textTertiary,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = invitation.members.joinToString(", ") { it.name.ifBlank { it.username } },
                        style = MusiqueType.cardSubtitle,
                        color = MusiqueColors.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(24.dp))
                val playlistUri = invitation.playlistUri
                when {
                    invitation.canJoin -> CallToAction(
                        label = invitation.buttonText?.takeIf { it.isNotBlank() } ?: stringResource(R.string.blend_join),
                        busy = busy,
                        onClick = onJoin,
                    )
                    invitation.pageType == BlendInvitation.ALREADY_JOINED && !playlistUri.isNullOrBlank() ->
                        CallToAction(label = stringResource(R.string.blend_open), busy = false, onClick = { onOpen(playlistUri) })
                }
                invitation.footnote?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(14.dp))
                    Text(it, style = MusiqueType.caption, color = MusiqueColors.textTertiary, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun fallbackTitle(invitation: BlendInvitation): String = stringResource(
    when (invitation.pageType) {
        BlendInvitation.DELETED -> R.string.blend_invite_deleted
        BlendInvitation.MAX_MEMBERS -> R.string.blend_invite_full
        else -> R.string.blend_join_title
    }
)

@Composable
private fun CallToAction(label: String, busy: Boolean, onClick: () -> Unit) {
    ActionSquircleButton(
        onClick = onClick,
        enabled = !busy,
        containerColor = Color.White,
        contentColor = MusiqueColors.onDarkPlay,
        shape = CircleShape,
        modifier = Modifier
            .height(50.dp)
            .fillMaxWidth(0.7f),
    ) {
        Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            if (busy) {
                CircularProgressIndicator(color = MusiqueColors.onDarkPlay, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
            } else {
                Text(label, style = MusiqueType.button)
            }
        }
    }
}

private fun BlendInvitationMember.toMember() =
    BlendMember(username = username, name = name.ifBlank { null }, imageUrl = imageUrl)
