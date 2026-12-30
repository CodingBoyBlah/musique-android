package app.musique.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.musique.R
import app.musique.core.AuthCallbackServerManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class OAuthService : Service() {

    @Inject
    lateinit var serverManager: AuthCallbackServerManager

    companion object {
        private const val TAG = "OAuthService"
        const val CHANNEL_ID = "oauth_service_channel"
        const val NOTIFICATION_ID = 1001

        fun createNotification(context: Context): Notification {
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(context.getString(R.string.notif_logging_in))
                .setContentText(context.getString(R.string.notif_oauth_complete))
                .setSmallIcon(R.drawable.ic_notification)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .build()
        }

        fun start(context: Context) {
            try {
                context.startService(Intent(context, OAuthService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to start OAuthService helper", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, OAuthService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop OAuthService helper", e)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_oauth_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_oauth_channel_desc)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                createNotification(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } catch (e: Exception) {
            Log.w(TAG, "OAuthService foreground promotion skipped", e)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serverManager.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}