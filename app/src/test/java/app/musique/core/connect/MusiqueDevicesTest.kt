package app.musique.core.connect

import app.musique.core.model.Device
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusiqueDevicesTest {
    // sha1("Musique"), what desktop registers its built-in player under
    private val desktopId = "fbdc061e6e145fffdaac1e916106ec81f4503c13"
    private val soloistName = "Musique Soloist (8071de28)"

    private fun device(id: String, name: String, type: String, active: Boolean = false, volume: Int? = 50) =
        Device(id, active, false, false, name, type, volume, volume != null)

    @Test
    fun soloist_folds_into_the_desktop_row_and_takes_its_active_state() {
        val rows = MusiqueDevices.present(
            listOf(
                device("phone", "Musique", "Smartphone"),
                device(desktopId, "Musique", "Computer"),
                device("soloist", soloistName, "Speaker", active = true, volume = 80),
                device("spotify", "Anshuman's Redmi 15", "Smartphone"),
            ),
            localDeviceId = "phone",
        )
        assertEquals(3, rows.size)
        val desktop = rows.first()
        assertEquals("Musique", desktop.device.name)
        assertEquals("Computer", desktop.device.type)
        assertTrue(desktop.device.isActive)
        assertEquals(80, desktop.device.volumePercentage)
        // a tap goes where the computer actually plays
        assertEquals("soloist", desktop.device.id)
        assertEquals("Musique", MusiqueDevices.displayName(soloistName))
    }

    @Test
    fun this_phone_is_labelled_and_keeps_its_own_name_underneath() {
        val rows = MusiqueDevices.present(
            listOf(device(desktopId, "Musique", "Computer", active = true), device("phone", "Musique", "Smartphone")),
            localDeviceId = "phone",
        )
        val phone = rows.single { it.isThisDevice }
        assertEquals(MusiqueDevices.THIS_PHONE, phone.device.name)
        assertEquals("Musique", phone.subtitle)
        assertFalse(rows.first().isThisDevice)
    }

    @Test
    fun an_idle_soloist_still_routes_the_computer_row_to_soloist() {
        val rows = MusiqueDevices.present(
            listOf(device(desktopId, "Musique", "Computer"), device("soloist", soloistName, "Speaker")),
            localDeviceId = "phone",
        )
        val desktop = rows.single()
        assertFalse(desktop.device.isActive)
        assertEquals("soloist", desktop.device.id)
    }

    @Test
    fun soloist_without_a_listed_desktop_stands_in_for_it() {
        val rows = MusiqueDevices.present(listOf(device("soloist", soloistName, "Speaker")), localDeviceId = "phone")
        assertEquals("Musique", rows.single().device.name)
        assertEquals("soloist", rows.single().device.id)
    }

    @Test
    fun with_two_computers_soloists_stay_separate() {
        val other = device("4bd0f2f0d4b9b8f9c0e3f6a1e2c3d4b5a6978877", "Studio", "Computer")
        val rows = MusiqueDevices.present(
            listOf(device(desktopId, "Musique", "Computer"), other.copy(id = sha1("Studio")), device("soloist", soloistName, "Speaker")),
            localDeviceId = "phone",
        )
        assertEquals(3, rows.size)
    }

    private fun sha1(s: String) = java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
