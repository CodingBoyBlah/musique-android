package app.musique.core.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryPageParserTest {
    private fun parse(raw: String) = parseLibraryPage(Json.parseToJsonElement(raw) as JsonObject)

    @Test
    fun parsesEveryLibraryRowKindChipsAndSort() {
        val page = parse(
            """
            {"__typename":"LibraryPage","totalCount":120,"pagingInfo":{"offset":0,"limit":50},
             "availableFilters":[{"id":"Playlists","name":"Playlists"},{"id":"Writable","name":"Writable"},{"id":"Podcasts & Shows","name":"Podcasts & Shows"}],
             "selectedFilters":[],
             "availableSortOrders":[{"id":"Recents","name":"Recents"},{"id":"Alphabetical","name":"Alphabetical"}],
             "selectedSortOrder":{"id":"Recents","name":"Recents"},
             "items":[
              {"pinned":true,"pinnable":true,"depth":0,"addedAt":null,"item":{"__typename":"LibraryPseudoPlaylistResponseWrapper","_uri":"spotify:collection:tracks",
                "data":{"__typename":"PseudoPlaylist","uri":"spotify:collection:tracks","name":"Liked Songs","count":321,"image":{"sources":[{"url":"https://i/liked","width":300}]}}}},
              {"pinned":false,"pinnable":true,"depth":0,"item":{"__typename":"LibraryFolderResponseWrapper","_uri":"spotify:user:me:folder:ab12",
                "data":{"__typename":"Folder","uri":"spotify:user:me:folder:ab12","name":"Road","playlistCount":3,"folderCount":1}}},
              {"pinned":false,"pinnable":true,"depth":0,"addedAt":{"isoString":"2026-01-01T00:00:00Z"},"item":{"__typename":"PlaylistResponseWrapper","_uri":"spotify:playlist:p1",
                "data":{"__typename":"Playlist","uri":"spotify:playlist:p1","name":"Mine","images":{"items":[{"sources":[{"url":"https://i/small","width":60},{"url":"https://i/big","width":300}]}]},
                "ownerV2":{"data":{"__typename":"User","name":"Me","username":"me","uri":"spotify:user:me"}},"currentUserCapabilities":{"canEditItems":true}}}},
              {"pinned":false,"item":{"__typename":"AlbumResponseWrapper","_uri":"spotify:album:a1",
                "data":{"__typename":"Album","uri":"spotify:album:a1","name":"Record","type":"SINGLE","artists":{"items":[{"profile":{"name":"Band"}}]},"coverArt":{"sources":[{"url":"https://i/a","width":640}]}}}},
              {"pinned":false,"item":{"__typename":"ArtistResponseWrapper","_uri":"spotify:artist:r1",
                "data":{"__typename":"Artist","profile":{"name":"Singer"},"visuals":{"avatarImage":{"sources":[{"url":"https://i/r","width":320}]}}}}},
              {"pinned":false,"item":{"__typename":"PodcastResponseWrapper","_uri":"spotify:show:s1",
                "data":{"__typename":"Podcast","name":"Talk","publisher":{"name":"Studio"},"coverArt":{"sources":[]}}}},
              {"pinned":false,"item":{"__typename":"AlbumResponseWrapper","_uri":"spotify:album:gone","data":{"__typename":"NotFound"}}},
              {"pinned":false,"item":{"__typename":"UnknownType","_uri":"spotify:x:y"}}
             ]}
            """.trimIndent()
        )
        assertEquals(120, page.total)
        assertEquals(8, page.returnedRows)
        assertEquals(listOf("Playlists", "Podcasts & Shows"), page.availableFilters.map { it.id })
        assertEquals("Recents", page.selectedSort?.id)
        assertEquals(
            listOf(LibraryKind.LikedSongs, LibraryKind.Folder, LibraryKind.Playlist, LibraryKind.Album, LibraryKind.Artist, LibraryKind.Show),
            page.items.map { it.kind },
        )
        val liked = page.items[0]
        assertTrue(liked.pinned)
        assertEquals(321, liked.songCount)
        assertEquals(3, page.items[1].folderPlaylists)
        val playlist = page.items[2]
        assertEquals("https://i/big", playlist.imageUrl)
        assertEquals("me", playlist.ownerUsername)
        assertTrue(playlist.canEditItems)
        assertEquals("2026-01-01T00:00:00Z", playlist.addedAt)
        assertEquals("Band", page.items[3].creator)
        assertEquals("SINGLE", page.items[3].albumType)
        assertEquals("Singer", page.items[4].name)
        assertEquals("Studio", page.items[5].creator)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsAnInvalidFilter() {
        parse("""{"__typename":"LibraryInvalidFilterIdError","invalidFilterId":"x"}""")
    }
}
