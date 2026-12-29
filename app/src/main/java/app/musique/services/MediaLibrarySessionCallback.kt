package app.musique.services

import android.content.Context
import android.os.Bundle
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.musique.ALBUM_COVER_URL
import app.musique.MediaSessionConstants
import app.musique.R
import app.musique.core.SpClient
import app.musique.core.model.CoverSize
import app.musique.core.model.Track
import app.musique.core.model.getCover
import app.musique.core.spirc.SpircController
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@UnstableApi
class MediaLibrarySessionCallback @Inject constructor(
    @ApplicationContext private val context: Context,
    private val spClient: SpClient,
    private val spircController: SpircController,
    private val playbackPersistence: app.musique.playback.PlaybackPersistence,
    private val playbackStateHolder: app.musique.playback.PlaybackStateHolder,
) : MediaLibraryService.MediaLibrarySession.Callback {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    lateinit var service: PlaybackService
    var toggleLike: () -> Unit = {}
    var toggleStartRadio: () -> Unit = {}
    var toggleRepeatMode: () -> Unit = {}
    var toggleShuffle: () -> Unit = {}

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): MediaSession.ConnectionResult {
        val connectionResult = super.onConnect(session, controller)
        return MediaSession.ConnectionResult.accept(
            connectionResult.availableSessionCommands
                .buildUpon()
                .add(MediaSessionConstants.CommandToggleLike)
                .add(MediaSessionConstants.CommandToggleStartRadio)
                .add(MediaSessionConstants.CommandToggleShuffle)
                .add(MediaSessionConstants.CommandToggleRepeatMode)
                .build(),
            connectionResult.availablePlayerCommands
        )
    }

    // MIUI may send an automatic pause via the notification controller when Spotify wakes.
    override fun onPlayerCommandRequest(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        playerCommand: Int,
    ): Int {
        if (playerCommand == androidx.media3.common.Player.COMMAND_PLAY_PAUSE &&
            session.player.playWhenReady && session.isMediaNotificationController(controller) &&
            app.musique.core.connect.SpotifyAppGuard.isPeerPause(context)
        ) {
            android.util.Log.i("PlaybackTrace", "screen-off pause during local Spotify activity")
            return SessionResult.RESULT_ERROR_PERMISSION_DENIED
        }
        return super.onPlayerCommandRequest(session, controller, playerCommand)
    }

    /** Headset and Bluetooth buttons always mean it. */
    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: android.content.Intent,
    ): Boolean {
        app.musique.core.connect.SpotifyAppGuard.onMediaButton()
        return super.onMediaButtonEvent(session, controllerInfo, intent)
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val current = playbackStateHolder.state.value.currentAudio
        val restored = if (current == null) {
            playbackPersistence.restoreOnStartup(playbackStateHolder, nativeReady = true)
        } else {
            playbackPersistence.lastRestored
        }
        val audio = playbackStateHolder.state.value.currentAudio ?: restored?.audio
            ?: return Futures.immediateFailedFuture(IllegalStateException("No recent playback to resume"))
        val posMs = (restored?.positionMs ?: playbackStateHolder.estimatePosition().inWholeMilliseconds)
            .coerceAtLeast(0L)

        val subtitle = audio.artists?.joinToString { it.name }
            ?: audio.showName
            ?: context.getString(R.string.player_unknown_source)
        val albumTitle = audio.sourceTrack?.album?.name ?: audio.showName
        val coverUrl = (audio.getCover(CoverSize.LARGE) ?: audio.covers.firstOrNull())
            ?.uri
            ?.takeIf { it.isNotBlank() }
            ?.let { app.musique.playback.resolveArtworkUrl(it) }

        val item = MediaItem.Builder()
            .setMediaId(audio.id)
            .setUri(audio.uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(audio.name)
                    .setDisplayTitle(audio.name)
                    .setArtist(subtitle)
                    .setSubtitle(subtitle)
                    .setAlbumTitle(albumTitle)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(if (audio.isEpisode()) MediaMetadata.MEDIA_TYPE_PODCAST else MEDIA_TYPE_MUSIC)
                    .apply {
                        if (audio.duration > 0L) setDurationMs(audio.duration)
                        if (coverUrl != null) setArtworkUri(coverUrl.toUri())
                    }
                    .build()
            )
            .build()

        return Futures.immediateFuture(
            MediaSession.MediaItemsWithStartPosition(listOf(item), 0, posMs)
        )
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle
    ): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            MediaSessionConstants.ACTION_TOGGLE_LIKE -> toggleLike()
            MediaSessionConstants.ACTION_TOGGLE_START_RADIO -> toggleStartRadio()
            MediaSessionConstants.ACTION_TOGGLE_REPEAT_MODE -> toggleRepeatMode()
            MediaSessionConstants.ACTION_TOGGLE_SHUFFLE -> toggleShuffle()
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    override fun onGetLibraryRoot(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val rootItem = MediaItem.Builder()
            .setMediaId(PlaybackService.ROOT)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setIsPlayable(false)
                    .setIsBrowsable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setTitle("Musique")
                    .build()
            )
            .build()

        val libraryParams = MediaLibraryService.LibraryParams.Builder()
            .setExtras(Bundle().apply {
                putBoolean("androidx.media3.session.LIBRARY_PARAM_KEY_RECENT", true)
                putBoolean("androidx.media3.session.LIBRARY_PARAM_KEY_OFFLINE", false)
            })
            .build()

        return Futures.immediateFuture(LibraryResult.ofItem(rootItem, libraryParams))
    }

    override fun onGetChildren(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val children = when (parentId) {
            PlaybackService.ROOT -> getRootChildren()
            PlaybackService.PLAYLIST -> getPlaylists()
            PlaybackService.LIKED -> getLikedTracks()
            PlaybackService.RECENT -> getRecentTracks()
            else -> emptyList()
        }

        return Futures.immediateFuture(LibraryResult.ofItemList(children, params))
    }

    override fun onGetItem(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val item = service.player.currentMediaItem
        return if (item != null && item.mediaId == mediaId) {
            Futures.immediateFuture(LibraryResult.ofItem(item, null))
        } else {
            Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_UNKNOWN))
        }
    }

    private fun getRootChildren(): List<MediaItem> = listOf(
        MediaItem.Builder()
            .setMediaId(PlaybackService.RECENT)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setIsPlayable(false)
                    .setIsBrowsable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setTitle(context.getString(R.string.media_recently_played))
                    .build()
            )
            .build(),
        MediaItem.Builder()
            .setMediaId(PlaybackService.LIKED)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setIsPlayable(false)
                    .setIsBrowsable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setTitle(context.getString(R.string.common_liked_songs))
                    .build()
            )
            .build(),
        MediaItem.Builder()
            .setMediaId(PlaybackService.PLAYLIST)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setIsPlayable(false)
                    .setIsBrowsable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setTitle(context.getString(R.string.search_section_playlists))
                    .build()
            )
            .build(),
    )

    private fun getLikedTracks(): List<MediaItem> {
        return try {
            val result = spClient.getUserCollection("tracks") ?: return emptyList()
            parseTracksFromSearchResult(result)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun getRecentTracks(): List<MediaItem> {
        return try {
            val result = spClient.getUserCollection("recent") ?: return emptyList()
            parseTracksFromSearchResult(result)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun getPlaylists(): List<MediaItem> {
        return try {
            val rootlist = spClient.getRootlist() ?: return emptyList()
            rootlist.mapIndexed { index, uri ->
                val parts = uri.removePrefix("spotify:playlist:").split(":")
                val playlistId = if (parts.isNotEmpty()) parts[0] else uri

                MediaItem.Builder()
                    .setMediaId("playlist:$playlistId")
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setIsPlayable(false)
                            .setIsBrowsable(true)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .setTitle(context.getString(R.string.playlist_number, index + 1))
                            .build()
                    )
                    .build()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun parseTracksFromSearchResult(json: String): List<MediaItem> {
        return try {
            val trackIds = extractTrackIds(json)
            trackIds.mapNotNull { trackId ->
                try {
                    val trackJson = spClient.getTrackData(trackId) ?: return emptyList()
                    val track = kotlinx.serialization.json.Json.decodeFromString<Track>(trackJson)
                    track.toMediaItem()
                } catch (e: Exception) {
                    null
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun extractTrackIds(json: String): List<String> {
        val regex = Regex("""spotify:track:([a-zA-Z0-9]+)""")
        return regex.findAll(json).map { it.groupValues[1] }.toList()
    }
}

private fun Track.toMediaItem(isPlayable: Boolean = true, isBrowsable: Boolean = false) =
    MediaItem.Builder()
        .setMediaId(id)
        .setUri(uri)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(name)
                .setSubtitle(artists.joinToString { it.name })
                .setArtist(artists.joinToString { it.name })
                .setAlbumTitle(album?.name)
                .setArtworkUri(album?.getCover(CoverSize.LARGE)?.let { app.musique.playback.resolveArtworkUrl(it.uri) }
                    ?.toUri())
                .setIsPlayable(isPlayable)
                .setIsBrowsable(isBrowsable)
                .setMediaType(MEDIA_TYPE_MUSIC)
                .build()
        )
        .build()
