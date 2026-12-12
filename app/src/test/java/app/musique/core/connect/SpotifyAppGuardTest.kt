package app.musique.core.connect

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyAppGuardTest {
    @Test
    fun `screen off alone never blocks pause`() {
        assertFalse(SpotifyAppGuard.isPeerPause(null, null))
        assertFalse(SpotifyAppGuard.isPeerPause(null, -1))
        assertFalse(SpotifyAppGuard.isPeerPause(null, 8_000))
    }

    @Test
    fun `headset buttons override even recent peer activity`() {
        assertTrue(SpotifyAppGuard.isPeerPause(null, 10))
        assertFalse(SpotifyAppGuard.isPeerPause(0, 10))
        assertFalse(SpotifyAppGuard.isPeerPause(1_499, 10))
        assertTrue(SpotifyAppGuard.isPeerPause(1_500, 10))
    }
}
