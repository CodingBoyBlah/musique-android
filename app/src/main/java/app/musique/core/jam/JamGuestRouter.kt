package app.musique.core.jam

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import app.musique.R
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends a Jam guest's player commands to the Jam, like the official client does, instead of to a
 * Connect device the guest does not own. Songs a guest queues always go to the Jam so they are
 * credited to them. Skips, pauses and seeks go to the Jam only while the music plays on another
 * device; a guest listening on this phone keeps local control of its own output.
 */
@Singleton
class JamGuestRouter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: JamClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())

    /**
     * Null when [action] is not the Jam's business (no Jam, you host it, or it plays here);
     * otherwise whether the command was accepted for sending. Delivery failures are shown as a toast.
     */
    fun route(action: String, value: Long? = null, uri: String? = null, local: Boolean): Boolean? {
        val jam = client.state.value ?: return null
        if (jam.owner) return null
        if (action == ADD_TO_QUEUE) {
            if (uri.isNullOrBlank()) return false
            send { client.addToQueue(uri) }
            return true
        }
        if (local || action !in CONTROLS) return null
        if (jam.queueOnly) {
            toast(context.getString(R.string.jam_guest_queue_only))
            return false
        }
        when (action) {
            "skip_next" -> send { client.skipNext() }
            "skip_prev" -> send { client.skipPrevious() }
            "pause" -> send { client.pause() }
            "resume", "play" -> send { client.resume() }
            "seek_to" -> {
                val position = value ?: return false
                send { client.seekTo(position) }
            }
        }
        return true
    }

    private fun send(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Jam command failed", error)
                toast(error.message ?: context.getString(R.string.jam_command_failed))
            }
        }
    }

    private fun toast(text: String) {
        main.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        const val TAG = "JamGuestRouter"
        const val ADD_TO_QUEUE = "add_to_queue"
        val CONTROLS = setOf("skip_next", "skip_prev", "pause", "resume", "play", "seek_to")
    }
}
