package app.musique.core.catalog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogClientTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw) as JsonObject

    @Test
    fun parsesTheArtistOverviewTheWebPlayerReceives() {
        val artist = obj(
            """
            {"__typename":"Artist","uri":"spotify:artist:a1","saved":true,
             "profile":{"name":"Band","biography":{"text":"Formed in <a href=\"spotify:artist:x\">Leeds</a> &amp; London.<br/><br/><br/>Still going."},
               "externalLinks":{"items":[{"name":"INSTAGRAM","url":"https://instagram.com/band"},{"name":"BAD","url":"javascript:x"}]},
               "pinnedItem":{"comment":"New record out now","type":"ALBUM","itemV2":{"data":{"__typename":"Album","uri":"spotify:album:p1","name":"Pick","coverArt":{"sources":[{"url":"https://i/p","width":300}]}}}},
               "playlistsV2":{"items":[{"data":{"uri":"spotify:playlist:pl1","name":"Band picks","images":{"items":[{"sources":[{"url":"https://i/pl"}]}]},"ownerV2":{"data":{"name":"Band"}}}}]}},
             "onPlatformReputationTrait":{"verification":{"isVerified":true}},
             "headerImage":{"data":{"sources":[{"url":"https://h/small","maxWidth":1494},{"url":"https://h/wide","maxWidth":2660}]}},
             "visuals":{"avatarImage":{"sources":[{"url":"https://a/64","width":64},{"url":"https://a/640","width":640}]},
               "gallery":{"items":[{"sources":[{"url":"https://g/1","width":1000}]}]}},
             "stats":{"monthlyListeners":1234567,"followers":99,"worldRank":0,
               "topCities":{"items":[{"city":"London","country":"GB","numberOfListeners":5000}]}},
             "discography":{
               "latest":{"uri":"spotify:album:l1","name":"Latest","type":"SINGLE","date":{"isoString":"2026-11-01T00:00:00Z","precision":"DAY"},"coverArt":{"sources":[{"url":"https://c/l","width":300}]}},
               "popularReleasesAlbums":{"totalCount":2,"items":[{"uri":"spotify:album:r1","name":"First","type":"ALBUM","date":{"year":2020}}]},
               "albums":{"totalCount":7,"items":[{"releases":{"items":[{"uri":"spotify:album:r2","name":"Second","type":"ALBUM","date":{"year":2022}}]}}]},
               "topTracks":{"items":[{"uid":"u","track":{"uri":"spotify:track:t1","name":"Hit","playcount":"987654321",
                  "duration":{"totalMilliseconds":201000},"contentRating":{"label":"EXPLICIT"},"discNumber":1,
                  "artists":{"items":[{"uri":"spotify:artist:a1","profile":{"name":"Band"}}]},
                  "albumOfTrack":{"uri":"spotify:album:r1","coverArt":{"sources":[{"url":"https://c/t","width":300}]}},
                  "playability":{"playable":true}}}]}},
             "relatedContent":{
               "featuringV2":{"items":[{"data":{"uri":"spotify:playlist:this","name":"This Is Band","images":{"items":[{"sources":[{"url":"https://i/this"}]}]},"ownerV2":{"data":{"name":"Spotify"}}}}]},
               "appearsOn":{"items":[{"releases":{"items":[{"uri":"spotify:album:ao","name":"Comp","artists":{"items":[{"uri":"spotify:artist:o","profile":{"name":"Other"}}]}}]}}]},
               "relatedArtists":{"items":[{"uri":"spotify:artist:r","profile":{"name":"Friend"},"visuals":{"avatarImage":{"sources":[{"url":"https://a/r","width":300}]}}}]}},
             "goods":{"events":{"concerts":{"items":[{"data":{"uri":"spotify:concert:c1","title":"Tour","date":{"isoString":"2027-01-10T20:00:00Z"},"venue":{"name":"Hall","location":{"name":"Paris"}}}}]}}}}
            """
        )
        val o = CatalogClient.parseArtistOverview("spotify:artist:a1", artist)
        assertEquals("Band", o.name)
        assertTrue(o.verified)
        assertEquals(true, o.saved)
        assertEquals(1_234_567L, o.monthlyListeners)
        assertNull("rank 0 means unranked", o.worldRank)
        assertEquals("https://h/wide", o.headerImageUrl)
        assertEquals("https://a/640", o.avatarUrl)
        assertEquals("Formed in Leeds & London.\n\nStill going.", o.biography)
        assertEquals(listOf("https://instagram.com/band"), o.externalLinks.map { it.url })
        assertEquals("spotify:album:p1", o.pick?.item?.uri)
        assertEquals("New record out now", o.pick?.comment)
        assertEquals(987_654_321L, o.topTracks.single().playcount)
        assertTrue(o.topTracks.single().explicit)
        assertEquals("spotify:album:l1", o.latestRelease?.uri)
        assertEquals(11, o.latestRelease?.date?.month)
        assertEquals("spotify:album:r2", o.albums.items.single().uri)
        assertEquals(7, o.albums.totalCount)
        assertEquals("By Spotify", o.featuring.single().subtitle)
        assertEquals("Other", o.appearsOn.single().artists.single().name)
        assertEquals("Friend", o.related.single().name)
        assertEquals("Paris", o.concerts.single().city)
        assertEquals("spotify:playlist:pl1", o.playlists.single().uri)
        assertEquals(5000L, o.topCities.single().listeners)
    }

    @Test
    fun parsesAlbumDiscsPlayCountsCopyrightsAndMoreByTheArtist() {
        val album = obj(
            """
            {"uri":"spotify:album:al","name":"Record","type":"ALBUM","label":"Label",
             "date":{"isoString":"2019-05-00T00:00:00Z","precision":"MONTH"},
             "artists":{"items":[{"uri":"spotify:artist:a","profile":{"name":"Band"},"visuals":{"avatarImage":{"sources":[{"url":"https://a","width":160}]}}}]},
             "copyright":{"items":[{"type":"C","text":"2019 Label"},{"type":"P","text":"2019 Label"}]},
             "discs":{"totalCount":2},
             "tracksV2":{"totalCount":2,"items":[
               {"uid":"1","track":{"uri":"spotify:track:x1","name":"One","trackNumber":1,"discNumber":1,"playcount":"1000","duration":{"totalMilliseconds":1000}}},
               {"uid":"2","track":{"uri":"spotify:track:x2","name":"Two","trackNumber":1,"discNumber":2,"playcount":"0","contentRating":{"label":"NONE"}}}]},
             "moreAlbumsByArtist":{"items":[{"discography":{"popularReleasesAlbums":{"items":[
               {"uri":"spotify:album:al","name":"Record"},{"uri":"spotify:album:other","name":"Other","date":{"year":2015}}]}}}]}}
            """
        )
        val page = CatalogClient.parseAlbum("spotify:album:al", album)
        assertEquals(2, page.discCount)
        assertEquals(listOf(1, 2), page.tracks.map { it.discNumber })
        assertEquals(1000L, page.tracks.first().playcount)
        assertEquals(5, page.date?.month)
        assertNull(page.date?.day)
        assertEquals(listOf("C", "P"), page.copyrights.map { it.type })
        assertEquals(listOf("spotify:album:other"), page.moreByArtist.map { it.uri })
        assertEquals("https://a", page.artists.single().imageUrl)
    }

    @Test
    fun parsesCreditsAndDropsEmptySections() {
        val credits = CatalogClient.parseCredits(
            obj(
                """
                {"trackTitle":"Song","roleCredits":[
                  {"roleTitle":"Performers","artists":[{"uri":"spotify:artist:a1","name":"Singer","imageUri":"spotify:image:ab","subroles":["Vocals"]}]},
                  {"roleTitle":"Writers","artists":[{"uri":"","name":"Writer","subroles":["Composer","Lyricist"]}]},
                  {"roleTitle":"Producers","artists":[]}],
                 "sourceNames":["Label"]}
                """
            )
        )
        assertEquals(2, credits.sections.size)
        assertEquals("spotify:artist:a1", credits.sections[0].people[0].artistUri)
        assertEquals("https://i.scdn.co/image/ab", credits.sections[0].people[0].imageUrl)
        assertNull(credits.sections[1].people[0].artistUri)
        assertEquals(listOf("Composer", "Lyricist"), credits.sections[1].people[0].roles)
        assertEquals(listOf("Label"), credits.sources)
    }
}
