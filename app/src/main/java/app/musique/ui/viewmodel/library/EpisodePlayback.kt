package app.musique.ui.viewmodel.library

import app.musique.core.EpisodeDetails
import app.musique.core.SpClient
import app.musique.core.model.Episode
import app.musique.core.model.OutifyUri
import app.musique.core.model.toPlayableAudio
import app.musique.core.model.toSpotifyUri
import app.musique.core.spirc.SpircWrapper
import app.musique.playback.PlaybackStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Spotify's resume point for an episode (fresh from the server), or null when it can't be read. */
suspend fun fetchEpisodeDetails(spClient: SpClient, episodeId: String): EpisodeDetails? =
    withContext(Dispatchers.IO) {
        runCatching {
            val raw = spClient.getEpisodeDetails(episodeId)
            EpisodeDetails.fromJson(spClient.checkAndHandleError(raw, "getEpisodeDetails:$episodeId"))
        }.getOrNull()
    }

/**
 * Plays an episode in its show's context and continues where you left off, like Spotify: the
 * server resume point is read first, and the seek waits until the episode is actually loaded.
 * Finished episodes start from the beginning.
 */
fun playEpisodeFromResumePoint(
    scope: CoroutineScope,
    spirc: SpircWrapper,
    spClient: SpClient,
    playbackStateHolder: PlaybackStateHolder,
    episode: Episode,
    showUri: String?,
) {
    scope.launch {
        val details = if (spirc.usesOfflinePlayback) null else fetchEpisodeDetails(spClient, episode.id)
        val context = (showUri ?: details?.showUri)?.takeIf { it.isNotBlank() }
            ?.let { runCatching { OutifyUri.fromUriString(it) }.getOrNull() }
        if (!spirc.load(context, episode.toSpotifyUri())) return@launch
        playbackStateHolder.setAudio(episode.toPlayableAudio())
        val played = details?.fullyPlayed ?: episode.fullyPlayed
        val resume = details?.resumePositionMs ?: episode.resumePositionMs
        if (played || resume <= 0 || resume >= episode.duration - 5_000) return@launch
        // Wait for the player to report this episode before seeking, so the seek isn't lost.
        withTimeoutOrNull(8_000) {
            playbackStateHolder.state.first { it.currentAudio?.uri == episode.uri && it.isPlaying && !it.isBuffering }
        } ?: return@launch
        spirc.seekTo(resume)
    }
}
