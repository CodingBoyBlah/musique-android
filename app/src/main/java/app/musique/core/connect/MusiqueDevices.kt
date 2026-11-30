package app.musique.core.connect

import app.musique.core.model.Device
import java.security.MessageDigest

/** One row of the device picker. [device] carries the id a tap transfers to. */
data class DeviceRow(
    val device: Device,
    val isThisDevice: Boolean,
    /** The device's own Connect name, shown under "This phone". */
    val subtitle: String? = null,
)

/**
 * How Musique devices are presented, matching Musique desktop.
 *
 * Desktop registers its built-in player under `sha1(device name)`. When Soloist is
 * the desktop's audio source it shows up as a second device, "Musique Soloist
 * (xxxxxxxx)", but it is the same computer playing: desktop folds it into its own
 * row (src-tauri/src/commands/connect.rs, `fold_soloist`) and so does this.
 */
object MusiqueDevices {
    private val SOLOIST = Regex("""^Musique Soloist \([0-9a-fA-F]{8}\)$""")

    /** Soloist name -> the desktop it belongs to, learned from the last roster. */
    @Volatile
    private var soloistHosts: Map<String, String> = emptyMap()

    fun isSoloist(name: String): Boolean = SOLOIST.matches(name)

    fun isMusiqueDesktop(id: String?, name: String): Boolean =
        id != null && id.length == 40 && id.equals(sha1Hex(name), ignoreCase = true)

    /** The name to show for a Connect device, with Soloist shown as its computer. */
    fun displayName(name: String): String =
        if (isSoloist(name)) soloistHosts[name] ?: DEFAULT_DESKTOP_NAME else name

    fun present(devices: List<Device>, localDeviceId: String?): List<DeviceRow> {
        val soloists = devices.filter { isSoloist(it.name) }
        val desktops = devices.filter { it.id != localDeviceId && isMusiqueDesktop(it.id, it.name) }
        // With one Musique computer every Soloist is its own; with several there is
        // no telling which belongs where, so they stay separate rows.
        val host = desktops.singleOrNull()
        val folded = soloists.isNotEmpty() && desktops.size <= 1
        if (folded) {
            val hostName = host?.name ?: DEFAULT_DESKTOP_NAME
            soloistHosts = soloists.associate { it.name to hostName }
        }

        val rows = mutableListOf<DeviceRow>()
        for (device in devices) {
            if (folded && isSoloist(device.name)) continue
            if (folded && device == host) {
                rows += DeviceRow(merge(device, soloists), isThisDevice = false)
                continue
            }
            if (device.id != null && device.id == localDeviceId) {
                rows += DeviceRow(device.copy(name = THIS_PHONE), isThisDevice = true, subtitle = device.name)
                continue
            }
            rows += DeviceRow(device, isThisDevice = false)
        }
        // Soloist with no built-in desktop device listed stands in for the computer.
        if (folded && host == null) {
            rows += DeviceRow(merge(null, soloists), isThisDevice = false)
        }
        return rows.sortedWith(
            compareByDescending<DeviceRow> { it.device.isActive }
                .thenByDescending { it.isThisDevice }
                .thenBy { it.device.name.lowercase() }
        )
    }

    /**
     * The computer's single row. A tap goes to Soloist when it runs, since that is
     * how the computer has chosen to play, and to its built-in player otherwise.
     */
    private fun merge(desktop: Device?, soloists: List<Device>): Device {
        val soloist = soloists.firstOrNull { it.isActive } ?: soloists.firstOrNull { !it.isRestricted }
        val base = desktop ?: soloist ?: soloists.first()
        val active = soloists.firstOrNull { it.isActive } ?: desktop?.takeIf { it.isActive }
        val target = soloist?.takeIf { !it.isRestricted } ?: desktop ?: base
        return base.copy(
            id = target.id,
            name = desktop?.name ?: DEFAULT_DESKTOP_NAME,
            type = "Computer",
            isActive = active != null,
            isRestricted = target.isRestricted,
            isPrivateSession = (active ?: base).isPrivateSession,
            volumePercentage = (active ?: target).volumePercentage,
            supportsVolume = (active ?: target).supportsVolume,
        )
    }

    private fun sha1Hex(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    const val THIS_PHONE = "This phone"
    private const val DEFAULT_DESKTOP_NAME = "Musique"
}
