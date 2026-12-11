package app.musique.core.recents

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsCodecTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Test
    fun decodesRecentsPageWithGroupedChildrenAndFallbackFields() {
        val raw = """
            {
              "session": {"accountId":"listener","sessionId":"s1"},
              "totalCount": 12,
              "offset": 0,
              "nextOffset": 12,
              "source": "recents",
              "items": [
                {
                  "uri": "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M",
                  "kind": "playlist",
                  "title": "Today's Top Hits",
                  "subtitle": "Playlist",
                  "imageUrl": "https://i.scdn.co/image/mid",
                  "dateIso": "2026-12-11",
                  "activity": "played",
                  "contentType": "music",
                  "explicit": false,
                  "children": [
                    {
                      "uri": "spotify:track:11dFghVXANMlKmJXsNCbNl",
                      "kind": "track",
                      "title": "Cut To The Feeling",
                      "subtitle": "Carly Rae Jepsen",
                      "dateIso": "2026-12-11",
                      "contentType": "music",
                      "explicit": true,
                      "durationMs": 207959
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val page = json.decodeFromString<RecentsPage>(raw)
        assertEquals("listener", page.session.accountId)
        assertEquals("recents", page.source)
        assertEquals(12, page.nextOffset)
        val playlist = page.items.single()
        assertEquals("playlist", playlist.kind)
        assertEquals(1, playlist.children.size)
        assertTrue(playlist.children.single().explicit)
        assertEquals(207959L, playlist.children.single().durationMs)
    }
}
