package app.musique.ui.screens.library.playlist

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.BlendInvitation
import app.musique.core.BlendInvitationMember
import app.musique.core.BlendMember
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.MusiqueSheetDefaults
import app.musique.ui.components.bottomsheet.PillButton
import app.musique.ui.components.bottomsheet.SheetContent
import app.musique.ui.components.bottomsheet.SheetExplainer
import app.musique.ui.components.bottomsheet.SheetTextButton
import app.musique.ui.components.bottomsheet.TonalPillButton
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
import app.musique.ui.viewmodel.library.PendingInvitePhase
import app.musique.ui.viewmodel.library.PendingInviteUiState
import kotlinx.coroutines.launch

private val BlendGradient = Brush.verticalGradient(listOf(Color(0xFF3D2A8C), Color(0xFF14102B), Color.Black))

/**
 * Spotify's Blend page: "Create a Blend" with an invite link (copy / share + pending/joined state),
 * joining from an invite link ([invitationId]), and the Blends you're in.
 */
@Composable
fun BlendScreen(
    viewModel: BlendViewModel,
    invitationId: String?,
    onBack: () -> Unit,
    onOpenPlaylist: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val blends by viewModel.blends.collectAsState()
    val invitation by viewModel.invitation.collectAsState()
    val pendingInvite by viewModel.pendingInvite.collectAsState()
    val activeInviteSheetLink by viewModel.activeInviteSheetLink.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val lazyList = rememberLazyListState()
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 200.dp)
    var showPasteLinkDialog by remember { mutableStateOf(false) }

    LaunchedEffect(invitationId) { viewModel.load(invitationId) }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.setForeground(true)
                    viewModel.refreshOnResume()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    viewModel.setForeground(false)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            viewModel.setForeground(true)
        }
        onDispose {
            viewModel.setForeground(false)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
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
                    JoinHero(
                        state = invitation,
                        busy = busy,
                        onJoin = { viewModel.join() },
                        onCheckStatus = { viewModel.refreshInvitationStatus() },
                        onOpen = onOpenPlaylist,
                    )
                } else {
                    CreateHero(
                        busy = busy,
                        onInvite = { viewModel.createInvite() },
                        onPasteLink = { showPasteLinkDialog = true },
                    )
                }
            }

            if (invitationId == null) {
                pendingInvite?.let { invite ->
                    item(key = "pending_invite") {
                        PendingInviteCard(
                            invite = invite,
                            onCopy = {
                                copyBlendLink(context, invite.link)
                                InAppNotificationController.show(context.getString(R.string.blend_invite_copied))
                            },
                            onShare = { shareBlendInvite(context, invite.link) },
                            onCheckStatus = { viewModel.refreshPendingInvite(autoOpenOnJoin = true) },
                            onOpenBlend = { invite.playlistUri?.let(onOpenPlaylist) },
                            onDismiss = { viewModel.dismissPendingInvite() },
                            modifier = Modifier.padding(horizontal = MusiqueDimens.screenPadding, vertical = 16.dp),
                        )
                    }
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
                else -> itemsIndexed(list, key = { _, b -> b.uri }) { index, blend ->
                    GroupedTrackItemContainer(
                        index = index,
                        count = list.size,
                        containerColor = Color.White.copy(alpha = 0.08f),
                        dividerStartInset = 76.dp,
                    ) {
                        val memberText = blend.members.joinToString(", ") { it.displayName }
                            .ifBlank { stringResource(R.string.blend_label) }
                        val subtitle = blend.tasteMatch?.let { match ->
                            listOf(stringResource(R.string.blend_taste_match, match), memberText).joinToString(" · ")
                        } ?: memberText
                        AppleListRow(
                            title = blend.name,
                            subtitle = subtitle,
                            onClick = { onOpenPlaylist(blend.uri) },
                            leading = {
                                if (!blend.coverUrl.isNullOrBlank()) {
                                    SmartImage(url = blend.coverUrl, imageSize = MusiqueDimens.rowArtworkSize, shape = MusiqueShapes.artworkSmall)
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

    activeInviteSheetLink?.let { link ->
        BlendInviteLinkSheet(
            link = link,
            pendingPhase = pendingInvite?.takeIf { it.link == link }?.phase,
            playlistUri = pendingInvite?.takeIf { it.link == link }?.playlistUri,
            onShare = { shareBlendInvite(context, link) },
            onCopy = {
                copyBlendLink(context, link)
                InAppNotificationController.show(context.getString(R.string.blend_invite_copied), durationMillis = 2000L)
            },
            onOpenBlend = { uri ->
                viewModel.dismissInviteSheet()
                onOpenPlaylist(uri)
            },
            onDismiss = { viewModel.dismissInviteSheet() },
        )
    }

    if (showPasteLinkDialog) {
        var rawLink by remember { mutableStateOf("") }
        var resolving by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!resolving) showPasteLinkDialog = false },
            containerColor = MusiqueColors.cardRaised,
            title = { Text(stringResource(R.string.blend_join_with_link), color = MusiqueColors.textPrimary) },
            text = {
                OutlinedTextField(
                    value = rawLink,
                    onValueChange = { rawLink = it },
                    placeholder = { Text(stringResource(R.string.blend_join_link_hint)) },
                    singleLine = true,
                    enabled = !resolving,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = MusiqueColors.textPrimary,
                        unfocusedTextColor = MusiqueColors.textPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = rawLink.isNotBlank() && !resolving,
                    onClick = {
                        resolving = true
                        scope.launch {
                            val id = viewModel.resolveInvitationIdFromLink(rawLink)
                            resolving = false
                            if (!id.isNullOrBlank()) {
                                showPasteLinkDialog = false
                                viewModel.load(id)
                            } else {
                                InAppNotificationController.show(context.getString(R.string.blend_join_link_invalid))
                            }
                        }
                    },
                ) { Text(stringResource(R.string.blend_join)) }
            },
            dismissButton = {
                TextButton(enabled = !resolving, onClick = { showPasteLinkDialog = false }) {
                    Text(stringResource(R.string.common_cancel), color = MusiqueColors.textPrimary)
                }
            },
        )
    }
}

@Composable
private fun CreateHero(busy: Boolean, onInvite: () -> Unit, onPasteLink: () -> Unit) {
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
        Spacer(Modifier.height(8.dp))
        SheetTextButton(
            text = stringResource(R.string.blend_join_with_link),
            onClick = onPasteLink,
            color = MusiqueColors.textPrimary.copy(alpha = 0.85f),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.blend_create_warning),
            style = MusiqueType.caption,
            color = MusiqueColors.textTertiary,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun PendingInviteCard(
    invite: PendingInviteUiState,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onCheckStatus: () -> Unit,
    onOpenBlend: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val badgeColor = when (invite.phase) {
        PendingInvitePhase.Joined -> Color(0xFF1ED760)
        PendingInvitePhase.Pending -> Color(0xFFFFD60A)
        PendingInvitePhase.Expired, PendingInvitePhase.Full -> Color(0xFFFF453A)
    }
    val badgeLabel = when (invite.phase) {
        PendingInvitePhase.Pending -> stringResource(R.string.blend_status_pending)
        PendingInvitePhase.Joined -> stringResource(R.string.blend_status_joined)
        PendingInvitePhase.Expired -> stringResource(R.string.blend_invite_deleted)
        PendingInvitePhase.Full -> stringResource(R.string.blend_invite_full)
    }
    val bodyText = when (invite.phase) {
        PendingInvitePhase.Pending -> stringResource(R.string.blend_status_pending_body)
        PendingInvitePhase.Joined -> stringResource(R.string.blend_status_joined_body)
        PendingInvitePhase.Expired -> stringResource(R.string.blend_invite_deleted)
        PendingInvitePhase.Full -> stringResource(R.string.blend_invite_full)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color.White.copy(alpha = 0.10f))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(badgeColor.copy(alpha = 0.18f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = badgeLabel,
                    style = MusiqueType.caption.copy(fontWeight = FontWeight.SemiBold),
                    color = badgeColor,
                )
            }
            if (invite.members.isNotEmpty()) {
                Spacer(Modifier.width(10.dp))
                AvatarStack(members = invite.members, size = 24.dp, max = 4)
            }
            Spacer(Modifier.weight(1f))
            if (invite.checking) {
                CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = null, tint = MusiqueColors.textSecondary, modifier = Modifier.size(18.dp))
            }
        }

        Text(
            text = bodyText,
            style = MusiqueType.cardSubtitle,
            color = MusiqueColors.textPrimary,
        )

        Text(
            text = invite.link,
            style = MusiqueType.caption,
            color = MusiqueColors.textTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        when (invite.phase) {
            PendingInvitePhase.Joined -> {
                if (!invite.playlistUri.isNullOrBlank()) {
                    PillButton(
                        text = stringResource(R.string.blend_open),
                        onClick = onOpenBlend,
                    )
                }
            }
            PendingInvitePhase.Pending -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    TonalPillButton(
                        text = stringResource(R.string.blend_copy_link),
                        icon = Icons.Rounded.ContentCopy,
                        onClick = onCopy,
                        modifier = Modifier.weight(1f),
                    )
                    TonalPillButton(
                        text = stringResource(R.string.common_share),
                        icon = Icons.Rounded.IosShare,
                        onClick = onShare,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (invite.invitationId != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(enabled = !invite.checking, onClick = onCheckStatus)
                            .padding(vertical = 4.dp, horizontal = 6.dp),
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, tint = MusiqueColors.textSecondary, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.blend_check_status),
                            style = MusiqueType.caption.copy(fontWeight = FontWeight.Medium),
                            color = MusiqueColors.textSecondary,
                        )
                    }
                }
            }
            PendingInvitePhase.Expired, PendingInvitePhase.Full -> Unit
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BlendInviteLinkSheet(
    link: String,
    pendingPhase: PendingInvitePhase?,
    playlistUri: String?,
    onShare: () -> Unit,
    onCopy: () -> Unit,
    onOpenBlend: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    MusiqueModalSheet(onDismissRequest = onDismiss) {
        SheetContent {
            SheetExplainer(
                icon = Icons.Rounded.GroupAdd,
                title = stringResource(R.string.blend_invite_sheet_title),
                body = stringResource(R.string.blend_invite_sheet_body),
                extra = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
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
                                text = link,
                                style = MusiqueType.cardSubtitle,
                                color = MusiqueColors.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (pendingPhase == PendingInvitePhase.Joined && !playlistUri.isNullOrBlank()) {
                            PillButton(
                                text = stringResource(R.string.blend_open),
                                onClick = { onOpenBlend(playlistUri) },
                            )
                        } else {
                            PillButton(
                                text = stringResource(R.string.blend_share_link),
                                icon = Icons.Rounded.IosShare,
                                onClick = onShare,
                            )
                            TonalPillButton(
                                text = stringResource(R.string.blend_copy_link),
                                icon = Icons.Rounded.ContentCopy,
                                onClick = onCopy,
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun JoinHero(
    state: InvitationState,
    busy: Boolean,
    onJoin: () -> Unit,
    onCheckStatus: () -> Unit,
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
                if (people.isNotEmpty()) {
                    AvatarStack(members = people, size = 96.dp, max = 4)
                    Spacer(Modifier.height(16.dp))
                }
                if (invitation.pageType == BlendInvitation.PENDING_INVITATION ||
                    invitation.pageType == BlendInvitation.ALREADY_JOINED
                ) {
                    val isJoined = invitation.pageType == BlendInvitation.ALREADY_JOINED
                    val badgeColor = if (isJoined) Color(0xFF1ED760) else Color(0xFFFFD60A)
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(badgeColor.copy(alpha = 0.18f))
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = stringResource(if (isJoined) R.string.blend_status_joined else R.string.blend_status_pending),
                            style = MusiqueType.caption.copy(fontWeight = FontWeight.SemiBold),
                            color = badgeColor,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }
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
                    invitation.pageType == BlendInvitation.PENDING_INVITATION ->
                        CallToAction(label = stringResource(R.string.blend_check_status), busy = false, onClick = onCheckStatus)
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
        BlendInvitation.PENDING_INVITATION -> R.string.blend_status_pending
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

private fun copyBlendLink(context: Context, link: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText("Blend invite", link))
}
