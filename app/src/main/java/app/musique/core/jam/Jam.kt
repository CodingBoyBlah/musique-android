package app.musique.core.jam

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class JamMember(
    val id: String,
    /** Spotify username; queued tracks name their adder by it. */
    val username: String = "",
    val name: String,
    val image: String? = null,
    val host: Boolean = false,
    val you: Boolean = false,
    /** Listening on their own device, not only controlling. */
    val listening: Boolean = false,
)

@Serializable
data class Jam(
    val members: List<JamMember> = emptyList(),
    val owner: Boolean = false,
    /** Shareable invitation URL. Available only to the owner. */
    val link: String? = null,
    /** Guests can only add songs; playing, skipping and pausing stay with the host. */
    @SerialName("queue_only") val queueOnly: Boolean = false,
    /** Guests may change the volume of the host's device. */
    @SerialName("volume_control") val volumeControl: Boolean = false,
    /** The host paused the Jam for everyone. */
    val paused: Boolean = false,
    /** The Connect device the Jam plays on. */
    @SerialName("host_device_id") val hostDeviceId: String? = null,
    /** Track URI to the username of whoever added it to the Jam queue. */
    @SerialName("added_by") val addedBy: Map<String, String> = emptyMap(),
) {
    val host: JamMember? get() = members.firstOrNull { it.host }
    val you: JamMember? get() = members.firstOrNull { it.you }

    /** Guests may play, skip and pause, not just add songs. */
    val guestsCanControl: Boolean get() = !queueOnly

    /** Who added [trackUri] to the queue, when they are still in the Jam. */
    fun adderOf(trackUri: String): JamMember? {
        val username = addedBy[trackUri] ?: return null
        return members.firstOrNull { it.username == username || it.id == username }
    }
}

/** Why a Jam ended for this account, as Spotify reports it. */
enum class JamEndReason {
    /** The host ended the Jam. */
    Ended,

    /** You left (from this or another device). */
    Left,

    /** The host removed you. */
    Kicked;

    companion object {
        fun of(reason: String): JamEndReason? = when (reason) {
            "SESSION_DELETED" -> Ended
            "YOU_LEFT" -> Left
            "YOU_WERE_KICKED" -> Kicked
            else -> null
        }
    }
}

/** Host settings of a Jam. Names match the native layer. */
enum class JamSetting(val nativeName: String) {
    QueueOnly("queue_only"),
    VolumeControl("volume_control"),
}

class JamException(message: String, cause: Throwable? = null) : Exception(message, cause)
