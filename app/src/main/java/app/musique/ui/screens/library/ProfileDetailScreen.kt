package app.musique.ui.screens.library

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.ProfileCard
import app.musique.core.ProfileViewPlaylist
import app.musique.core.spotifyImageUrl
import app.musique.data.setting.LocalUiSettings
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.ProfileDetailSkeleton
import app.musique.ui.components.ScreenshotAvatar
import app.musique.ui.components.SmartImage
import app.musique.ui.components.bottomsheet.MusiqueModalSheet
import app.musique.ui.components.bottomsheet.SheetActionGroup
import app.musique.ui.components.bottomsheet.SheetActionRow
import app.musique.ui.components.bottomsheet.SheetContent
import app.musique.ui.components.bottomsheet.SheetDivider
import app.musique.ui.components.musique.ActionSquircleButton
import app.musique.ui.components.musique.AppleListRow
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.DetailPaletteGradientBackdrop
import app.musique.ui.components.musique.FloatingRoundButton
import app.musique.ui.components.musique.GroupedTrackItemContainer
import app.musique.ui.components.musique.SectionHeader
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.notifications.InAppNotificationController
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueShapes
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.rememberArtworkPalette
import app.musique.ui.viewmodel.library.ProfileDetailViewModel
import app.musique.ui.viewmodel.library.ProfileUiState
import java.text.NumberFormat

private const val PREVIEW_ROWS = 5

/**
 * A Spotify profile like the mobile app: photo, name, followers / following, follow or edit,
 * share, recently played artists and public playlists.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileDetailScreen(
    viewModel: ProfileDetailViewModel,
    onBack: () -> Unit,
    onPlaylistClick: (String) -> Unit,
    onArtistClick: (String) -> Unit,
    onFollowersClick: () -> Unit,
    onFollowingClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsState()
    val currentUserId by viewModel.currentUserId.collectAsState(initial = null)
    val saving by viewModel.saving.collectAsState()
    val screenshotMode = LocalUiSettings.current.screenshotMode
    val lazyList = rememberLazyListState()
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val collapseFraction = rememberCollapseFraction(lazyList, thresholdDp = 220.dp)
    val context = LocalContext.current

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { reason ->
            InAppNotificationController.show(
                reason?.takeIf { it.isNotBlank() } ?: context.getString(R.string.profile_follow_failed)
            )
        }
    }

    when (val state = uiState) {
        is ProfileUiState.Loading -> {
            Box(modifier.fillMaxSize().background(MusiqueColors.canvas)) {
                ProfileDetailSkeleton(modifier = Modifier.fillMaxSize())
                DetailFloatingTopBar(title = "", collapseFraction = 0f, onBack = onBack)
            }
        }

        is ProfileUiState.Error -> {
            Box(modifier.fillMaxSize().background(MusiqueColors.canvas)) {
                ErrorScreen(message = state.message, onRetry = { viewModel.retry() })
                DetailFloatingTopBar(title = "", collapseFraction = 0f, onBack = onBack)
            }
        }

        is ProfileUiState.Success -> {
            val profile = state.profile
            val hideProfile = screenshotMode && (state.isCurrentUser || state.username == currentUserId)
            val artworkUrl = if (hideProfile) null else spotifyImageUrl(profile.imageUrl)
            val name = if (hideProfile) {
                stringResource(R.string.screenshot_mode_username)
            } else {
                profile.name?.takeIf { it.isNotBlank() } ?: state.username
            }
            val palette = rememberArtworkPalette(artworkUrl)
            val playlists = profile.publicPlaylists
            val artists = profile.recentlyPlayedArtists
            var showAllPlaylists by rememberSaveable { mutableStateOf(false) }
            var showAllArtists by rememberSaveable { mutableStateOf(false) }
            var showMenu by remember { mutableStateOf(false) }
            var showEdit by remember { mutableStateOf(false) }
            val profileLink = "https://open.spotify.com/user/${state.username}"

            Box(modifier = modifier.fillMaxSize()) {
                DetailPaletteGradientBackdrop(palette = palette)

                LazyColumn(
                    state = lazyList,
                    contentPadding = PaddingValues(
                        top = statusBarTop + MusiqueDimens.collapsedBarHeight + 12.dp,
                        bottom = ScreenBottomPadding + 24.dp,
                    ),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "profile_hero") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ProfileAvatar(
                                url = artworkUrl,
                                name = name,
                                hidden = hideProfile,
                                size = 168,
                                onClick = if (state.isCurrentUser) ({ showEdit = true }) else null,
                            )
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text = name,
                                style = MusiqueType.heroTitle,
                                color = MusiqueColors.textPrimary,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(8.dp))
                            if (profile.showFollows || state.isCurrentUser) {
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    ProfileStat(
                                        text = pluralStringResource(
                                            R.plurals.profile_followers_count,
                                            state.followersCount,
                                            formatCount(state.followersCount),
                                        ),
                                        onClick = onFollowersClick,
                                    )
                                    ProfileStat(
                                        text = pluralStringResource(
                                            R.plurals.profile_following_count,
                                            state.followingCount,
                                            formatCount(state.followingCount),
                                        ),
                                        onClick = onFollowingClick,
                                    )
                                }
                            }
                        }
                    }

                    item(key = "profile_actions") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 18.dp),
                        ) {
                            when {
                                state.isCurrentUser -> PillButton(
                                    label = stringResource(R.string.profile_edit),
                                    filled = false,
                                    surface = palette.surface,
                                    onClick = { showEdit = true },
                                )
                                profile.allowFollows -> PillButton(
                                    label = stringResource(
                                        if (state.isFollowing) R.string.common_unfollow else R.string.common_follow
                                    ),
                                    filled = !state.isFollowing,
                                    surface = palette.surface,
                                    onClick = { viewModel.toggleFollow() },
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.14f))
                                    .clickable { shareText(context, profileLink, context.getString(R.string.profile_share)) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Rounded.IosShare,
                                    contentDescription = stringResource(R.string.profile_share),
                                    tint = MusiqueColors.textPrimary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }

                    if (artists.isNotEmpty()) {
                        item(key = "profile_artists_header") {
                            SectionHeader(
                                title = stringResource(R.string.profile_recent_artists),
                                actionLabel = if (artists.size > PREVIEW_ROWS && !showAllArtists) {
                                    stringResource(R.string.profile_show_all)
                                } else null,
                                onClick = if (artists.size > PREVIEW_ROWS && !showAllArtists) {
                                    { showAllArtists = true }
                                } else null,
                                modifier = Modifier.padding(top = 8.dp, bottom = 10.dp),
                            )
                        }
                        val shownArtists = if (showAllArtists) artists else artists.take(PREVIEW_ROWS)
                        itemsIndexed(shownArtists, key = { _, a -> "artist_" + a.uri }) { index, artist ->
                            GroupedTrackItemContainer(
                                index = index,
                                count = shownArtists.size,
                                containerColor = palette.surface,
                                dividerStartInset = 76.dp,
                            ) {
                                ProfileCardRow(card = artist, onClick = { onArtistClick(artist.uri) })
                            }
                        }
                    }

                    if (playlists.isNotEmpty()) {
                        item(key = "profile_playlists_header") {
                            SectionHeader(
                                title = stringResource(R.string.profile_public_playlists),
                                actionLabel = if (playlists.size > PREVIEW_ROWS && !showAllPlaylists) {
                                    stringResource(R.string.profile_show_all)
                                } else null,
                                onClick = if (playlists.size > PREVIEW_ROWS && !showAllPlaylists) {
                                    { showAllPlaylists = true }
                                } else null,
                                modifier = Modifier.padding(top = 18.dp, bottom = 10.dp),
                            )
                        }
                        val shownPlaylists = if (showAllPlaylists) playlists else playlists.take(PREVIEW_ROWS)
                        itemsIndexed(shownPlaylists, key = { _, p -> "playlist_" + p.uri }) { index, playlist ->
                            GroupedTrackItemContainer(
                                index = index,
                                count = shownPlaylists.size,
                                containerColor = palette.surface,
                                dividerStartInset = 76.dp,
                            ) {
                                ProfilePlaylistRow(playlist = playlist, onClick = { onPlaylistClick(playlist.uri) })
                            }
                        }
                    }

                    if (artists.isEmpty() && playlists.isEmpty()) {
                        item(key = "profile_empty") {
                            Text(
                                text = stringResource(R.string.profile_empty),
                                style = MusiqueType.cardSubtitle,
                                color = MusiqueColors.textSecondary,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                            )
                        }
                    }
                }

                DetailFloatingTopBar(
                    title = name,
                    collapseFraction = collapseFraction,
                    onBack = onBack,
                    tintColor = palette.backgroundTop,
                    trailingContent = {
                        FloatingRoundButton(
                            onClick = { showMenu = true },
                            contentDescription = stringResource(R.string.common_more_information),
                        ) {
                            Icon(Icons.Rounded.MoreHoriz, contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                    },
                )
            }

            if (showMenu) {
                MusiqueModalSheet(onDismissRequest = { showMenu = false }) {
                    SheetContent {
                        SheetActionGroup {
                            if (state.isCurrentUser) {
                                SheetActionRow(
                                    label = stringResource(R.string.profile_edit_title),
                                    icon = Icons.Rounded.Edit,
                                    onClick = {
                                        showMenu = false
                                        showEdit = true
                                    },
                                )
                                SheetDivider()
                            }
                            SheetActionRow(
                                label = stringResource(R.string.profile_share),
                                icon = Icons.Rounded.IosShare,
                                onClick = {
                                    showMenu = false
                                    shareText(context, profileLink, context.getString(R.string.profile_share))
                                },
                            )
                            SheetDivider()
                            SheetActionRow(
                                label = stringResource(R.string.profile_copy_link),
                                icon = Icons.Rounded.Link,
                                onClick = {
                                    showMenu = false
                                    copyText(context, name, profileLink)
                                    InAppNotificationController.show(context.getString(R.string.toast_copied_to_clipboard))
                                },
                            )
                        }
                    }
                }
            }

            if (showEdit && state.isCurrentUser) {
                EditProfileSheet(
                    currentName = profile.name.orEmpty(),
                    currentPhoto = spotifyImageUrl(profile.imageUrl),
                    saving = saving,
                    onSave = { newName, photo, remove ->
                        viewModel.saveProfile(newName, photo, remove) { showEdit = false }
                    },
                    onDismiss = { if (!saving) showEdit = false },
                )
            }
        }
    }
}

@Composable
private fun ProfileAvatar(url: String?, name: String, hidden: Boolean, size: Int, onClick: (() -> Unit)?) {
    Box(
        modifier = Modifier
            .size(size.dp)
            .shadow(16.dp, CircleShape)
            .clip(CircleShape)
            .background(MusiqueColors.avatarPlaceholder)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        when {
            hidden -> ScreenshotAvatar(Modifier.size(size.dp))
            !url.isNullOrBlank() -> SmartImage(
                url = url,
                shape = CircleShape,
                contentDescription = name,
                modifier = Modifier.fillMaxSize(),
            )
            else -> Icon(
                Icons.Rounded.Person,
                contentDescription = null,
                tint = MusiqueColors.avatarPlaceholderIcon,
                modifier = Modifier.size((size * 0.43f).dp),
            )
        }
    }
}

@Composable
private fun PillButton(label: String, filled: Boolean, surface: Color, onClick: () -> Unit) {
    ActionSquircleButton(
        onClick = onClick,
        containerColor = if (filled) Color.White else surface.copy(alpha = 0.94f),
        contentColor = if (filled) MusiqueColors.onDarkPlay else MusiqueColors.textPrimary,
        shape = CircleShape,
        modifier = Modifier
            .width(150.dp)
            .height(46.dp),
    ) {
        Text(text = label, style = MusiqueType.button)
    }
}

@Composable
private fun ProfileStat(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        style = MusiqueType.cardSubtitle,
        color = MusiqueColors.textSecondary,
        modifier = Modifier
            .clip(MusiqueShapes.artworkSmall)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
    )
}

@Composable
private fun ProfilePlaylistRow(playlist: ProfileViewPlaylist, onClick: () -> Unit) {
    val followers = playlist.followersCount ?: 0
    AppleListRow(
        title = playlist.name,
        subtitle = if (followers > 0) {
            pluralStringResource(R.plurals.profile_followers_count, followers, formatCount(followers))
        } else playlist.ownerName,
        onClick = onClick,
        leading = {
            SmartImage(
                url = spotifyImageUrl(playlist.imageUrl),
                imageSize = MusiqueDimens.rowArtworkSize,
                shape = MusiqueShapes.artworkSmall,
                monochrome = LocalUiSettings.current.monochromePlaylists,
            )
        },
    )
}

/** A user or artist row (followers / following / recently played artists). */
@Composable
fun ProfileCardRow(card: ProfileCard, onClick: () -> Unit) {
    val followers = card.followersCount ?: 0
    val kind = stringResource(if (card.isArtist) R.string.profile_artist else R.string.profile_profile)
    AppleListRow(
        title = card.displayName,
        subtitle = if (followers > 0) {
            kind + " · " + pluralStringResource(R.plurals.profile_followers_count, followers, formatCount(followers))
        } else kind,
        onClick = onClick,
        leading = {
            Box(
                modifier = Modifier
                    .size(MusiqueDimens.rowArtworkSize)
                    .clip(CircleShape)
                    .background(MusiqueColors.avatarPlaceholder),
                contentAlignment = Alignment.Center,
            ) {
                val url = spotifyImageUrl(card.imageUrl)
                if (url != null) {
                    SmartImage(url = url, imageSize = MusiqueDimens.rowArtworkSize, shape = CircleShape)
                } else {
                    Icon(
                        Icons.Rounded.Person,
                        contentDescription = null,
                        tint = MusiqueColors.avatarPlaceholderIcon,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        },
    )
}

/** Spotify's "Edit profile": photo (change / remove) and display name. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditProfileSheet(
    currentName: String,
    currentPhoto: String?,
    saving: Boolean,
    onSave: (name: String, photo: Uri?, removePhoto: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(currentName) }
    var photo by remember { mutableStateOf<Uri?>(null) }
    var removePhoto by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) {
            photo = uri
            removePhoto = false
        }
    }
    val shownPhoto: Any? = when {
        photo != null -> photo
        removePhoto -> null
        else -> currentPhoto
    }

    MusiqueModalSheet(onDismissRequest = onDismiss) {
        SheetContent {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismiss, enabled = !saving) {
                    Text(stringResource(R.string.common_cancel), color = MusiqueColors.textPrimary)
                }
                Text(
                    text = stringResource(R.string.profile_edit_title),
                    style = MusiqueType.barTitle,
                    color = MusiqueColors.textPrimary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                if (saving) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.dp,
                        modifier = Modifier
                            .padding(horizontal = 20.dp)
                            .size(22.dp),
                    )
                } else {
                    TextButton(
                        onClick = { onSave(name, photo, removePhoto) },
                        enabled = name.isNotBlank() && name.length <= 32,
                    ) {
                        Text(stringResource(R.string.common_save), color = MusiqueColors.textPrimary)
                    }
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .size(140.dp)
                        .clip(CircleShape)
                        .background(MusiqueColors.avatarPlaceholder)
                        .clickable(enabled = !saving) {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    when (shownPhoto) {
                        is Uri -> coil3.compose.AsyncImage(
                            model = shownPhoto,
                            contentDescription = null,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        is String -> SmartImage(url = shownPhoto, shape = CircleShape, modifier = Modifier.fillMaxSize())
                        else -> Icon(
                            Icons.Rounded.Person,
                            contentDescription = null,
                            tint = MusiqueColors.avatarPlaceholderIcon,
                            modifier = Modifier.size(64.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(MusiqueColors.cardRaised),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.CameraAlt, null, tint = MusiqueColors.textPrimary, modifier = Modifier.size(18.dp))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        enabled = !saving,
                        onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    ) { Text(stringResource(R.string.profile_change_photo), color = MusiqueColors.textPrimary) }
                    if (shownPhoto != null) {
                        TextButton(
                            enabled = !saving,
                            onClick = {
                                photo = null
                                removePhoto = currentPhoto != null
                            },
                        ) { Text(stringResource(R.string.profile_remove_photo), color = MusiqueColors.textSecondary) }
                    }
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { if (it.length <= 32) name = it },
                label = { Text(stringResource(R.string.profile_name_label)) },
                singleLine = true,
                enabled = !saving,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words,
                    imeAction = ImeAction.Done,
                ),
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = MusiqueColors.textPrimary,
                    unfocusedTextColor = MusiqueColors.textPrimary,
                    focusedBorderColor = Color.White.copy(alpha = 0.6f),
                    unfocusedBorderColor = Color.White.copy(alpha = 0.2f),
                    focusedLabelColor = MusiqueColors.textSecondary,
                    unfocusedLabelColor = MusiqueColors.textSecondary,
                    cursorColor = Color.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
            )
        }
    }
}

private fun shareText(context: Context, text: String, title: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, title))
}

private fun copyText(context: Context, label: String, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
        ?.setPrimaryClip(ClipData.newPlainText(label, text))
}

internal fun formatCount(count: Int): String = when {
    count >= 1_000_000 -> String.format("%.1fM", count / 1_000_000.0)
    count >= 10_000 -> String.format("%.1fK", count / 1_000.0)
    else -> NumberFormat.getIntegerInstance().format(count)
}
