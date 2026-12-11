package app.musique.core.collection

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class CollectionSetsCodecTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Test
    fun decodesContextBansAndCanonicalizesLegacyPlaylistContextUris() {
        val raw = """
            [
              {"uri":"spotify:track:11dFghVXANMlKmJXsNCbNl","context_uri":"spotify:playlist:37i9dQZF1DXcBWIGoYBM5M","added_at":1700000000},
              {"uri":"spotify:track:4uLU6hMCjMI75M1A2tKUQC","context_uri":"spotify:user:spotify:playlist:37i9dQZF1DX0XUsuxWHRQd","added_at":null}
            ]
        """.trimIndent()
        val parsed = json.decodeFromString<List<ContextBanDto>>(raw)
        assertEquals(2, parsed.size)
        assertEquals("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M", parsed[0].contextUri)
        assertEquals(1700000000L, parsed[0].addedAt)
        assertEquals(
            "spotify:playlist:37i9dQZF1DX0XUsuxWHRQd",
            canonicalPlaylistContextUri(parsed[1].contextUri),
        )
    }

    @Test
    fun decodesIgnoredInRecsItems() {
        val raw = """[{"uri":"spotify:playlist:37i9dQZF1DXcBWIGoYBM5M","added_at":1700000100}]"""
        val parsed = json.decodeFromString<List<CollectionSetItemDto>>(raw)
        assertEquals("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M", parsed.single().uri)
        assertEquals(1700000100L, parsed.single().addedAt)
    }
}
