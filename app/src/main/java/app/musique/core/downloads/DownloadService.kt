package app.musique.core.downloads

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.musique.MainActivity
import app.musique.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Keeps downloads going with the app in the background, like Spotify, with a progress
 * notification. Runs only while [DownloadManager] has songs to fetch and is allowed to.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = current
        if (manager == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        val started = runCatching {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, build(this, 0, 0, 0f),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        }
        if (started.isFailure) {
            Log.w(TAG, "cannot run downloads in the foreground", started.exceptionOrNull())
            stopSelf()
            return START_NOT_STICKY
        }
        if (watcher == null) watcher = scope.launch { watch(manager) }
        return START_NOT_STICKY
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private suspend fun watch(manager: DownloadManager) {
        val nm = getSystemService(NotificationManager::class.java)
        combine(manager.pending, manager.block) { pending, block -> pending to block }
            .sample(400)
            .collect { (pending, block) ->
                val active = pending.values.filter { it !is ItemDownloadState.Failed }
                if (active.isEmpty() || block != DownloadBlock.NONE) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return@collect
                }
                val wanted = manager.collections.value.flatMapTo(HashSet()) { it.wantedItems }.size
                val left = active.size
                val current = active.filterIsInstance<ItemDownloadState.Downloading>().firstOrNull()
                nm?.notify(NOTIFICATION_ID, build(this, (wanted - left).coerceAtLeast(0), wanted, current?.fraction ?: 0f))
            }
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadService"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 7301

        @Volatile
        private var current: DownloadManager? = null

        @Volatile
        private var running = false

        /** Starts the service when there is work to do; it stops itself when done. */
        fun update(context: Context, manager: DownloadManager) {
            current = manager
            val busy = manager.block.value == DownloadBlock.NONE &&
                manager.pending.value.values.any { it !is ItemDownloadState.Failed }
            if (!busy) {
                running = false
                return
            }
            if (running) return
            running = runCatching {
                ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
            }.onFailure {
                // Android refuses foreground starts from the background; downloads still run in process.
                Log.w(TAG, "cannot start the download service", it)
            }.isSuccess
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.downloads_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }

        private fun build(context: Context, done: Int, total: Int, fraction: Float): Notification {
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val text = if (total > 0) context.getString(R.string.downloads_notification_progress, done + 1, total)
            else context.getString(R.string.downloads_notification_preparing)
            val max = 1000
            val progress = if (total > 0) (((done + fraction) / total) * max).toInt().coerceIn(0, max) else 0
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.downloads_notification_title))
                .setContentText(text)
                .setProgress(max, progress, total == 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setContentIntent(open)
                .build()
        }
    }
}
