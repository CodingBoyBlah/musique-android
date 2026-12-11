package app.musique.ui.screens.library.show

import app.musique.core.downloads.DownloadCollection
import app.musique.core.downloads.DownloadKind
import app.musique.ui.components.musique.DownloadButton
import app.musique.ui.components.musique.EpisodeDownloadMenu
import androidx.compose.material3.DropdownMenuItem

import android.text.format.DateUtils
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.musique.ALBUM_COVER_URL
import app.musique.R
import app.musique.ScreenBottomPadding
import app.musique.core.model.CoverSize
import app.musique.core.model.getCover
import app.musique.ui.components.ErrorScreen
import app.musique.ui.components.SmartImage
import app.musique.ui.components.musique.ActionSquircleButton
import app.musique.ui.components.musique.DetailFloatingTopBar
import app.musique.ui.components.musique.DetailPaletteGradientBackdrop
import app.musique.ui.components.musique.rememberCollapseFraction
import app.musique.ui.screens.library.copySpotifyLink
import app.musique.ui.screens.library.shareSpotifyLink
import app.musique.ui.theme.MusiqueColors
import app.musique.ui.theme.MusiqueDimens
import app.musique.ui.theme.MusiqueType
import app.musique.ui.theme.rememberArtworkPalette
import app.musique.ui.viewmodel.library.EpisodeDetailViewModel

/** A podcast episode's page, as in Spotify: show, date and length, progress, play, save, share, notes. */
@Composable
fun EpisodeScreen(
    episodeUri: String,
    viewModel: EpisodeDetailViewModel,
    onBack: () -> Unit,
    onOpenShow: (String) -> Unit,
) {
    LaunchedEffect(episodeUri) { viewModel.load(episodeUri) }
    val state by viewModel.state.collectAsState()
    val currentAudio by viewModel.currentAudio.collectAsState()
    val isPlaying by viewModel.isPlaying.collectAsState()
    val context = LocalContext.current

    val episode = state.episode
    if (episode == null) {
        Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
            if (state.error != null) {
                ErrorScreen(message = state.error!!, onRetry = { viewModel.load(episodeUri, force = true) })
            } else {
                CircularProgressIndicator(Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.primary)
            }
            DetailFloatingTopBar(title = "", collapseFraction = 0f, onBack = onBack)
        }
        return
    }

    val artworkUrl = (episode.getCover(CoverSize.LARGE) ?: episode.getCover(CoverSize.MEDIUM))?.uri?.let { ALBUM_COVER_URL + it }
    val palette = rememberArtworkPalette(
        (episode.getCover(CoverSize.SMALL) ?: episode.getCover(CoverSize.MEDIUM))?.uri?.let { ALBUM_COVER_URL + it } ?: artworkUrl
    )
    val listState = rememberLazyListState()
    val collapseFraction = rememberCollapseFraction(listState, thresholdDp = 240.dp)
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val isThis = currentAudio?.uri == episode.uri
    val playingThis = isThis && isPlaying

    val date = remember(episode.publishTime) {
        val millis = if (episode.publishTime < 10_000_000_000L) episode.publishTime * 1000 else episode.publishTime
        DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    }
    val durationMin = (episode.duration / 60_000).coerceAtLeast(1)
    val progress = when {
        state.fullyPlayed -> 1f
        episode.duration > 0 && state.resumePositionMs > 0 -> (state.resumePositionMs.toFloat() / episode.duration).coerceIn(0f, 1f)
        else -> 0f
    }
    val timeLine = when {
        state.fullyPlayed -> stringResource(R.string.episode_played)
        state.resumePositionMs > 0 -> stringResource(
            R.string.episode_min_left,
            ((episode.duration - state.resumePositionMs) / 60_000).coerceAtLeast(1),
        )
        else -> stringResource(R.string.episode_min, durationMin)
    }
    val description = remember(episode.description) {
        if (episode.description.contains('<')) AnnotatedString.fromHtml(episode.description)
        else AnnotatedString(episode.description)
    }

    Box(Modifier.fillMaxSize().background(MusiqueColors.canvas)) {
        DetailPaletteGradientBackdrop(palette = palette)
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(
                top = statusBar + MusiqueDimens.collapsedBarHeight + 12.dp,
                bottom = ScreenBottomPadding + 24.dp,
            ),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "hero") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SmartImage(
                            url = artworkUrl,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.size(112.dp).clip(RoundedCornerShape(10.dp)),
                        )
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = episode.showName,
                                style = MusiqueType.rowTitle,
                                color = MusiqueColors.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clickable(enabled = state.showUri != null) {
                                    state.showUri?.let(onOpenShow)
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = episode.name,
                        style = MusiqueType.heroTitle,
                        color = MusiqueColors.textPrimary,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = listOfNotNull(
                            stringResource(R.string.episode_type_label),
                            date,
                            timeLine,
                        ).joinToString(" • "),
                        style = MusiqueType.rowSubtitle,
                        color = MusiqueColors.textSecondary,
                    )
                    if (progress > 0f) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { progress },
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = Color.White.copy(alpha = 0.18f),
                            modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                        )
                    }
                }
            }

            item(key = "actions") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    IconButton(onClick = viewModel::toggleSaved) {
                        Icon(
                            imageVector = if (state.isSaved) Icons.Rounded.CheckCircle else Icons.Rounded.AddCircleOutline,
                            contentDescription = stringResource(
                                if (state.isSaved) R.string.episode_remove_from_your_episodes else R.string.episode_add_to_your_episodes
                            ),
                            tint = if (state.isSaved) MaterialTheme.colorScheme.primary else MusiqueColors.textPrimary,
                        )
                    }
                    IconButton(onClick = viewModel::toggleMarkedPlayed) {
                        Icon(
                            imageVector = if (state.fullyPlayed) Icons.Rounded.TaskAlt else Icons.Outlined.TaskAlt,
                            contentDescription = stringResource(
                                if (state.fullyPlayed) R.string.episode_mark_unplayed else R.string.episode_mark_played
                            ),
                            tint = if (state.fullyPlayed) MaterialTheme.colorScheme.primary else MusiqueColors.textPrimary,
                        )
                    }
                    EpisodeDownloadMenu(episode, artworkUrl) { dismiss ->
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ylib_share)) },
                            leadingIcon = { Icon(Icons.Rounded.Share, contentDescription = null) },
                            onClick = {
                                dismiss()
                                shareSpotifyLink(context, episode.uri, episode.name)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ylib_copy_link)) },
                            leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null) },
                            onClick = {
                                dismiss()
                                copySpotifyLink(context, episode.uri)
                            },
                        )
                    }
                    DownloadButton(DownloadCollection(
                        episode.uri, DownloadKind.EPISODE, episode.name, episode.showName, artworkUrl, listOf(episode.uri),
                    ))
                    Spacer(Modifier.weight(1f))
                    ActionSquircleButton(
                        onClick = viewModel::playOrPause,
                        containerColor = Color.White,
                        contentColor = MusiqueColors.onDarkPlay,
                        modifier = Modifier.height(MusiqueDimens.actionButtonHeight),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp)) {
                            Icon(
                                if (playingThis) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                stringResource(
                                    when {
                                        playingThis -> R.string.episode_pause
                                        state.resumePositionMs > 0 && !state.fullyPlayed -> R.string.episode_resume
                                        else -> R.string.detail_play
                                    }
                                ),
                                style = MusiqueType.button,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (description.isNotBlank()) {
                item(key = "description") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                        Text(
                            stringResource(R.string.episode_description),
                            style = MusiqueType.sectionTitle,
                            color = MusiqueColors.textPrimary,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(description, style = MusiqueType.body, color = MusiqueColors.textSecondary)
                    }
                }
            }
        }

        DetailFloatingTopBar(
            title = episode.name,
            collapseFraction = collapseFraction,
            onBack = onBack,
            tintColor = palette.backgroundTop,
        )
    }
}
