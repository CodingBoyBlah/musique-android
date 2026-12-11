package app.musique.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyLinkResolverTest {
    @Test
    fun parsesBlendWebAndDeepLinks() {
        assertTrue(SpotifyLinkResolver.isBlendLink("spotify:blend"))
        assertNull(SpotifyLinkResolver.blendInvitationId("spotify:blend"))

        assertTrue(SpotifyLinkResolver.isBlendLink("spotify:blend:invitation:abc123?si=xyz"))
        assertEquals("abc123", SpotifyLinkResolver.blendInvitationId("spotify:blend:invitation:abc123?si=xyz"))

        assertTrue(SpotifyLinkResolver.isBlendLink("spotify://blend/invitation/inv456"))
        assertEquals("inv456", SpotifyLinkResolver.blendInvitationId("spotify://blend/invitation/inv456"))

        assertTrue(SpotifyLinkResolver.isBlendLink("spotify://blend"))
        assertNull(SpotifyLinkResolver.blendInvitationId("spotify://blend"))

        assertTrue(SpotifyLinkResolver.isBlendLink("https://open.spotify.com/blend/invitation/inv789?si=1"))
        assertEquals("inv789", SpotifyLinkResolver.blendInvitationId("https://open.spotify.com/blend/invitation/inv789?si=1"))

        assertTrue(SpotifyLinkResolver.isBlendLink("https://open.spotify.com/intl-en/blend/taste-match/inv999"))
        assertEquals("inv999", SpotifyLinkResolver.blendInvitationId("https://open.spotify.com/intl-en/blend/taste-match/inv999"))

        assertFalse(SpotifyLinkResolver.isBlendLink("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"))
        assertNull(SpotifyLinkResolver.blendInvitationId("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"))
    }
}
