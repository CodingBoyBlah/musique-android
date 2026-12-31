package app.musique.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Binder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player.REPEAT_MODE_OFF
import androidx.media3.common.Player.STATE_IDLE
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import app.musique.MainActivity
import app.musique.R
import app.musique.core.SpClient
import app.musique.core.model.SpotifyUri
import app.musique.core.spirc.SpircWrapper
import app.musique.data.dao.LikedDao
import app.musique.data.metadata.TrackMetadataHelper
import app.musique.data.repository.LikedRepository
import app.musique.data.repository.SettingsRepository
import app.musique.playback.PlaybackStateHolder
import app.musique.playback.Player
import app.musique.playback.model.RepeatMode
import app.musique.utils.CoilBitmapLoader
import dagger.hilt.android.AndroidEntryPoint
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Singleton


@UnstableApi
@Singleton
@AndroidEntryPoint
class PlaybackService : MediaLibraryService(),
    androidx.media3.common.Player.Listener {
    companion object {
        const val ROOT = "root"
        const val TRACK = "track"
        const val ALBUM = "album"
        const val PLAYLIST = "playlist"
        const val SEARCH = "search"
        const val LIKED = "liked"
        const val RECENT = "recent"

        const val NOTIFICATION_ID = 4894
        const val CHANNEL_ID = "outify_channel_01"

        const val EXTRA_REQUIRE_FOREGROUND = "app.musique.REQUIRE_FOREGROUND"

        val TAG = PlaybackService::class.simpleName.toString()

        val AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder().apply {
            setUsage(C.USAGE_MEDIA)
            setContentType(AUDIO_CONTENT_TYPE_MUSIC)
        }.build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.media_playback_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.media_playback_channel_desc)
            setShowBadge(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val offloadScope = CoroutineScope(Dispatchers.IO)

    @Inject
    lateinit var player: Player

    @Inject
    lateinit var trackDatabase: TrackMetadataHelper

    @Inject
    lateinit var settings: SettingsRepository

    @Inject
    lateinit var mediaLibrarySessionCallback: MediaLibrarySessionCallback

    @Inject
    lateinit var playbackStateHolder: PlaybackStateHolder

    @Inject
    lateinit var playbackPersistence: app.musique.playback.PlaybackPersistence

    @Inject
    lateinit var spirc: SpircWrapper

    @Inject
    lateinit var audioEffects: app.musique.playback.AudioEffects

    @Inject
    lateinit var spClient: SpClient

    @Inject
    lateinit var likedDao: LikedDao

    @Inject
    lateinit var likedRepository: LikedRepository

    private var mediaLibrarySession: MediaLibrarySession? = null
    private val binder = MusicBinder()
    private val shuffleMutex = Mutex()
    private var shuffleEnabled = false
    private var notificationUpdateJob: Job? = null
    private val playbackLocks by lazy { app.musique.playback.PlaybackLocks(this) }

    private val becomingNoisyListener = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            if (playbackStateHolder.localPlaybackAllowed && player.playWhenReady) player.pause()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        if (intent?.getBooleanExtra(EXTRA_REQUIRE_FOREGROUND, false) == true) {
            satisfyForegroundStart()
        } else if (mediaLibrarySession != null && playbackStateHolder.state.value.currentAudio != null) {
            triggerNotificationUpdate()
        }
        return result
    }

    /**
     * Immediately satisfies Android's 5-second startForegroundService() contract when started
     * from background, then lets Media3's DefaultMediaNotificationProvider take over right away
     * without ever suppressing onUpdateNotification().
     */
    private fun satisfyForegroundStart() {
        if (isPlaybackOngoing) return
        try {
            val audio = playbackStateHolder.state.value.currentAudio
            val subtitle = audio?.artists?.joinToString { it.name } ?: audio?.showName
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(audio?.name ?: getString(R.string.app_name))
                .setContentText(subtitle)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setSilent(true)
                .setOngoing(true)
                .apply {
                    mediaLibrarySession?.let { session ->
                        setStyle(MediaStyleNotificationHelper.MediaStyle(session))
                        setContentIntent(session.sessionActivity)
                    }
                }
                .build()
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
            triggerNotificationUpdate()
        } catch (e: Exception) {
            Log.w("PlaybackTrace", "reason=foreground_start_failed origin=service", e)
        }
    }

    override fun onGetSession(controller: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onCreate() {
        androidx.media3.common.util.Log.setLogLevel(
            if (app.musique.BuildConfig.DEBUG) androidx.media3.common.util.Log.LOG_LEVEL_ALL
            else androidx.media3.common.util.Log.LOG_LEVEL_WARNING
        )
        Log.i(TAG, "Starting PlaybackService")
        super.onCreate()

        createNotificationChannel()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_ID)
                .setChannelName(R.string.media_playback_channel)
                .setNotificationId(NOTIFICATION_ID)
                .build()
                .apply {
                    setSmallIcon(R.drawable.ic_notification)
                }
        )

        audioEffects.start()
        player.addListener(this)

        mediaLibrarySessionCallback.apply {
            service = this@PlaybackService
            toggleLike = ::toggleLike
            toggleStartRadio = ::toggleStartRadio
            toggleRepeatMode = ::toggleRepeatMode
            toggleShuffle = ::toggleShuffle
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val session = MediaLibrarySession.Builder(this, player, mediaLibrarySessionCallback)
            .setSessionActivity(
                PendingIntent.getActivity(
                    this,
                    0,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setShowPlayButtonIfPlaybackIsSuppressed(true)
            .setBitmapLoader(CacheBitmapLoader(CoilBitmapLoader(scope, context = this)))
            .build()
        mediaLibrarySession = session
        // CRITICAL: MediaLibrarySession.Builder.build() does NOT register the session with
        // MediaSessionService; addSession() is required so DefaultMediaNotificationProvider
        // publishes the standard MediaStyle notification and Xiaomi HyperIsland picks it up.
        addSession(session)

        scope.launch {
            playbackLocks.follow(playbackStateHolder, spirc.rebuildingPlayback)
        }

        scope.launch {
            combine(
                playbackStateHolder.state.map {
                    listOf(
                        it.owner,
                        it.currentAudio?.uri,
                        it.currentAudio?.name,
                        it.isPlaying,
                        it.repeatMode,
                        it.shuffleEnabled,
                    )
                }.distinctUntilChanged(),
                settings.shuffleEnabled.distinctUntilChanged(),
            ) { _, shuffle -> shuffle }
                .collect { shuffle ->
                    val playback = playbackStateHolder.state.value
                    shuffleEnabled = if (playbackStateHolder.localPlaybackAllowed) shuffle else playback.shuffleEnabled
                    updateNotification()
                }
        }

        registerReceiver(
            becomingNoisyListener,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        )
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        playbackPersistence.flushBlocking(playbackStateHolder)
        val p = mediaLibrarySession?.player
        if (p == null || !p.playWhenReady || p.playbackState == STATE_IDLE) {
            stopSelf()
        }
    }

    private fun toggleLike() {
        val item = player.currentMediaItem ?: return
        val id = item.mediaId
        val audio = playbackStateHolder.state.value.currentAudio ?: return
        Log.i(TAG, "Toggling like for $id")

        scope.launch {
            val isTrack = audio.isTrack()
            val uri = if (isTrack) "spotify:track:$id" else "spotify:episode:$id"

            val wasLiked = if (isTrack) {
                likedRepository.isLiked(id)
            } else {
                likedRepository.isLikedEpisode(id)
            }

            if (isTrack) {
                if (wasLiked) likedRepository.removeLiked(id) else likedRepository.addLiked(id)
            } else {
                if (wasLiked) likedRepository.removeLikedEpisode(id) else likedRepository.addLikedEpisode(
                    id
                )
            }
            updateNotification()

            val success = try {
                withContext(Dispatchers.IO) {
                    if (wasLiked) spClient.deleteItems(arrayOf(uri)) else spClient.saveItems(arrayOf(uri))
                }
            } catch (e: Exception) {
                Log.w(TAG, "spClient failed to ${if (wasLiked) "delete" else "save"} $uri", e)
                false
            }

            if (!success) {
                Log.w(TAG, "Rolling back like state for $uri")
                if (isTrack) {
                    if (wasLiked) likedRepository.addLiked(id) else likedRepository.removeLiked(id)
                } else {
                    if (wasLiked) likedRepository.addLikedEpisode(id) else likedRepository.removeLikedEpisode(
                        id
                    )
                }
                updateNotification()
            }
        }
    }

    private fun toggleStartRadio() {
        if (!playbackStateHolder.localPlaybackAllowed) return
        val item = player.currentMediaItem ?: return
        val id = item.mediaId
        Log.i(TAG, "Starting radio for $id")

        scope.launch {
            spirc.startRadio(SpotifyUri.Track(id), false)
        }
    }

    private fun toggleRepeatMode() {
        if (!playbackStateHolder.localPlaybackAllowed) return
        player.repeatMode = playbackStateHolder.state.value.repeatMode.next().toMediaRepeatMode()
    }

    private fun toggleShuffle() {
        if (!playbackStateHolder.localPlaybackAllowed) return
        scope.launch {
            // Read after the preceding toggle was saved, so rapid taps alternate
            // instead of both applying the same stale notification snapshot.
            shuffleMutex.withLock {
                val enabled = !settings.shuffleEnabled.first()
                if (playbackStateHolder.localPlaybackAllowed) {
                    settings.setShuffle(enabled)
                    player.shuffleModeEnabled = enabled
                }
            }
        }
    }

    fun updateNotification() {
        val session = mediaLibrarySession ?: return
        val state = playbackStateHolder.state.value
        val audio = state.currentAudio
        val hasAudio = audio != null

        val repeatMode = state.repeatMode
        val shuffle = shuffleEnabled
        val localReady = hasAudio && playbackStateHolder.localPlaybackAllowed

        notificationUpdateJob?.cancel()
        notificationUpdateJob = scope.launch {
            val isLiked = hasAudio && if (audio.isTrack()) {
                likedDao.containsTrack(audio.id)
            } else {
                likedDao.containsEpisode(audio.id)
            }
            val repeatIcon = when (repeatMode) {
                RepeatMode.NONE -> CommandButton.ICON_REPEAT_OFF
                RepeatMode.ONE -> CommandButton.ICON_REPEAT_ONE
                RepeatMode.ALL -> CommandButton.ICON_REPEAT_ALL
            }
            val repeatLabel = getString(
                when (repeatMode) {
                    RepeatMode.NONE -> R.string.repeat_mode_off
                    RepeatMode.ONE -> R.string.repeat_mode_one
                    RepeatMode.ALL -> R.string.repeat_mode_all
                }
            )
            // Assign explicit Media3 slots so Android SystemUI & Xiaomi HyperIsland
            // preserve standard [Prev] [Play/Pause] [Next] transport buttons cleanly.
            val buttons = listOf(
                likeNotificationButton(
                    isLiked = isLiked,
                    enabled = localReady && audio.isTrack(),
                    displayName = getString(R.string.like),
                ),
                shuffleNotificationButton(
                    enabled = shuffle,
                    hasAudio = localReady,
                    displayName = getString(if (shuffle) R.string.shuffle_turn_off else R.string.shuffle_turn_on),
                ),
                repeatNotificationButton(
                    icon = repeatIcon,
                    enabled = localReady,
                    displayName = repeatLabel,
                ),
                radioNotificationButton(
                    enabled = localReady && audio.isTrack(),
                    displayName = getString(R.string.start_radio),
                ),
            )
            session.setMediaButtonPreferences(buttons)
            triggerNotificationUpdate()
            Log.i(TAG, "Updated notification with ${buttons.size} buttons, isLiked=$isLiked")
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        super.onPlayerError(error)

        Toast.makeText(
            this@PlaybackService,
            getString(R.string.player_playback_error, error.message, error.errorCode, error.cause?.message ?: ""),
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onPlaybackStateChanged(@androidx.media3.common.Player.State playbackState: Int) {
        if (playbackState == STATE_IDLE) {
            Log.i(TAG, "Playback idling")
        }
        triggerNotificationUpdate()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        triggerNotificationUpdate()
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        updateNotification()
        if (!playbackStateHolder.localPlaybackAllowed) return
        offloadScope.launch {
            settings.setRepeat(repeatMode != REPEAT_MODE_OFF)
        }
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        shuffleEnabled = shuffleModeEnabled
        updateNotification()
    }

    override fun onDestroy() {
        Log.i(TAG, "Terminating PlaybackService")
        playbackPersistence.flushBlocking(playbackStateHolder)
        player.removeListener(this)

        mediaLibrarySession?.run {
            removeSession(this)
            if (playbackStateHolder.localPlaybackAllowed) player.stop()
            // Hilt shares the player with offline playback for the lifetime of the process.
            // Releasing it here permanently cancels its collectors and JNI callbacks.
            release()
            mediaLibrarySession = null
        }
        playbackLocks.hold(false)
        scope.cancel()
        offloadScope.cancel()
        unregisterReceiver(becomingNoisyListener)

        super.onDestroy()

        Log.i(TAG, "Terminated PlaybackService")
    }

    override fun onBind(intent: Intent?) = super.onBind(intent) ?: binder
    inner class MusicBinder : Binder() {
        val service: PlaybackService
            get() = this@PlaybackService
    }
}
