package app.musique.core.jam

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.musique.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tells you what happens in your Jam, like Spotify does: who joined or left, that the host
 * ended it, or that you were removed. In the app it is a toast; in the background a notification.
 * Your own actions (starting, leaving, ending) are not announced.
 */
@Singleton
class JamNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) : JamObserver {
    private val main = Handler(Looper.getMainLooper())
    private val manager = NotificationManagerCompat.from(context)
    private var channelReady = false

    override fun onChanged(previous: Jam?, next: Jam?) {
        if (previous == null || next == null) return
        val before = previous.members.associateBy { it.id }
        val after = next.members.associateBy { it.id }
        val joined = next.members.filter { !it.you && it.id !in before }
        val left = previous.members.filter { !it.you && it.id !in after }
        joined.forEach { member ->
            announce(context.getString(R.string.jam_event_joined, member.name), MEMBER_ID)
        }
        left.forEach { member ->
            announce(context.getString(R.string.jam_event_left, member.name), MEMBER_ID)
        }
        if (!previous.owner && next.owner) {
            announce(context.getString(R.string.jam_event_now_host), STATE_ID)
        }
    }

    override fun onEnded(reason: JamEndReason) {
        when (reason) {
            JamEndReason.Ended -> announce(context.getString(R.string.jam_event_ended), STATE_ID)
            JamEndReason.Kicked -> announce(context.getString(R.string.jam_event_kicked), STATE_ID)
            // You did that yourself, maybe from another device: nothing to tell.
            JamEndReason.Left -> Unit
        }
    }

    private fun announce(text: String, id: Int) {
        if (inForeground()) {
            main.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
            return
        }
        if (!manager.areNotificationsEnabled()) return
        ensureChannel()
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, id, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.jam_title))
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            // Notification permission was revoked between the check and the post.
        }
    }

    private fun ensureChannel() {
        if (channelReady || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.jam_notification_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.jam_notification_channel_desc)
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        channelReady = true
    }

    private fun inForeground(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private companion object {
        const val CHANNEL_ID = "jam_channel"
        const val MEMBER_ID = 2101
        const val STATE_ID = 2102
    }
}
