package app.musique.playback

import app.musique.ALBUM_COVER_URL
import app.musique.core.connect.ConnectPlay
import app.musique.core.connect.ConnectPlayback
import app.musique.core.connect.ConnectTarget
import app.musique.core.connect.PlaybackRoute
import app.musique.core.connect.playbackLoadRoute
import app.musique.core.connect.playbackRoute
import app.musique.core.model.PlayableAudio
import app.musique.core.spirc.QueueTrackDto
import app.musique.data.repository.CollectionSession
import app.musique.playback.model.PlayState
import app.musique.playback.model.PlaybackOwner
import app.musique.playback.model.RepeatMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

class PlaybackPersistenceAndRoutingTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun sampleAudio(uri: String = "spotify:track:4iV5W9uYEdYUVa79Axb7Rh") = PlayableAudio(
        id = uri.substringAfterLast(':'),
        uri = uri,
        name = "Instant Resume Track",
        covers = emptyList(),
        duration = 210_000L,
    )

    @Test
    fun `restorePersisted hydrates exact track and timestamp without overwriting live playback`() = runBlocking {
        val holder = PlaybackStateHolder()
        val saved = sampleAudio()

        holder.restorePersisted(
            audio = saved,
            positionMs = 94_320L,
            shuffle = true,
            repeatMode = RepeatMode.ALL,
            playbackSpeed = 1.25f,
        )

        val state = holder.state.value
        assertEquals(PlaybackOwner.LOCAL, state.owner)
        assertEquals(PlayState.READY, state.state)
        assertEquals(saved.uri, state.currentAudio?.uri)
        assertEquals(94_320L.milliseconds, state.position.active)
        assertEquals(210_000L.milliseconds, state.position.duration)
        assertTrue(state.shuffleEnabled)
        assertEquals(RepeatMode.ALL, state.repeatMode)
        assertEquals(1.25f, state.playbackSpeed, 0.001f)
        assertFalse(state.isPlaying)
        assertFalse(state.isBuffering)
        assertTrue(state.isActiveDevice)

        // Once actively playing, a late restore must not clobber live state.
        holder.playbackIntent.playByUser()
        holder.setPlaying(true)
        holder.restorePersisted(
            audio = sampleAudio("spotify:track:other"),
            positionMs = 1_000L,
            shuffle = false,
            repeatMode = RepeatMode.NONE,
            playbackSpeed = 1.0f,
        )
        assertEquals(saved.uri, holder.state.value.currentAudio?.uri)
        assertTrue(holder.state.value.isPlaying)
    }

    @Test
    fun `seekImmediate updates local position synchronously and clamps to track duration`() {
        val holder = PlaybackStateHolder()
        holder.restorePersisted(
            audio = sampleAudio(),
            positionMs = 10_000L,
            shuffle = false,
            repeatMode = RepeatMode.NONE,
            playbackSpeed = 1.0f,
        )

        holder.seekImmediate(123_456L)
        assertEquals(123_456L.milliseconds, holder.state.value.position.active)

        holder.seekImmediate(999_999L)
        assertEquals(210_000L.milliseconds, holder.state.value.position.active)
    }

    @Test
    fun `inactive Connect snapshot never wipes restored or active local playback`() {
        val holder = PlaybackStateHolder()
        val saved = sampleAudio()
        holder.restorePersisted(
            audio = saved,
            positionMs = 45_000L,
            shuffle = false,
            repeatMode = RepeatMode.NONE,
            playbackSpeed = 1.0f,
        )

        val inactive = ConnectPlayback(
            target = ConnectTarget(CollectionSession("acct", "sess"), 1, 1, 1, "", ""),
            localDeviceId = "local-phone",
            deviceName = "",
            uri = "",
            durationMs = 0,
            positionMs = 0,
            sampledAtMs = System.currentTimeMillis(),
            speed = 1.0,
            playing = false,
            buffering = false,
            shuffle = false,
            repeatContext = false,
            repeatTrack = false,
        )
        holder.applyConnectPlayback(inactive)

        assertEquals(PlaybackOwner.LOCAL, holder.state.value.owner)
        assertEquals(saved.uri, holder.state.value.currentAudio?.uri)
        assertEquals(45_000L.milliseconds, holder.state.value.position.active)
    }

    @Test
    fun `local routing succeeds when Spotify Connect is offline or disabled`() {
        assertEquals(
            PlaybackRoute.Local,
            playbackRoute(localAllowed = true, snapshot = null, action = "seek_to", value = 5_000L),
        )
        assertEquals(
            PlaybackRoute.Local,
            playbackLoadRoute(snapshot = null, play = ConnectPlay("spotify:playlist:123")),
        )

        val remote = ConnectPlayback(
            target = ConnectTarget(CollectionSession("acct", "sess"), 1, 1, 1, "desktop-1", "k"),
            localDeviceId = "phone-1",
            deviceName = "Desktop",
            uri = "spotify:track:abc",
            durationMs = 180_000L,
            positionMs = 10_000L,
            sampledAtMs = 1_000L,
            speed = 1.0,
            playing = true,
            buffering = false,
            shuffle = false,
            repeatContext = false,
            repeatTrack = false,
            allowed = listOf("play", "pause", "skip_next"),
        )
        assertTrue(playbackLoadRoute(remote, ConnectPlay("spotify:playlist:123")) is PlaybackRoute.Remote)
        assertTrue(playbackRoute(localAllowed = false, snapshot = remote, action = "pause") is PlaybackRoute.Remote)
    }

    @Test
    fun `persisted playback state round-trips cleanly through JSON`() {
        val original = PersistedPlaybackState(
            audio = sampleAudio(),
            positionMs = 77_777L,
            contextUri = "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M",
            prevTracks = listOf(QueueTrackDto("spotify:track:prev1", isQueue = false)),
            nextTracks = listOf(
                QueueTrackDto("spotify:track:queued1", isQueue = true),
                QueueTrackDto("spotify:track:next2", isQueue = false),
            ),
            shuffle = true,
            repeatContext = true,
            repeatTrack = false,
            playbackSpeed = 1.5f,
            savedAtMs = 1_700_000_000_000L,
        )

        val encoded = json.encodeToString(original)
        val decoded = json.decodeFromString<PersistedPlaybackState>(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun `resolveArtworkUrl avoids double-prefixing full URLs`() {
        assertEquals(
            "${ALBUM_COVER_URL}ab67616d0000b2731234",
            resolveArtworkUrl("ab67616d0000b2731234"),
        )
        assertEquals(
            "https://i.scdn.co/image/ab67616d0000b2731234",
            resolveArtworkUrl("https://i.scdn.co/image/ab67616d0000b2731234"),
        )
        assertEquals(
            "http://cdn.example.com/art.jpg",
            resolveArtworkUrl("  http://cdn.example.com/art.jpg  "),
        )
    }

    @Test
    fun `ensureLocalEvent promotes UNKNOWN to LOCAL and rejects REMOTE playback`() {
        val holder = PlaybackStateHolder()
        assertEquals(PlaybackOwner.UNKNOWN, holder.state.value.owner)

        val gen = holder.ensureLocalEvent()
        assertTrue(gen != null && gen > 0L)
        assertEquals(PlaybackOwner.LOCAL, holder.state.value.owner)
        assertTrue(holder.acceptsLocalEvent(gen))
        assertEquals(gen, holder.ensureLocalEvent())

        val remote = ConnectPlayback(
            target = ConnectTarget(CollectionSession("acct", "sess"), 1, 1, 1, "desktop-1", "k"),
            localDeviceId = "phone-1",
            deviceName = "Desktop",
            uri = "spotify:track:abc",
            durationMs = 180_000L,
            positionMs = 10_000L,
            sampledAtMs = 1_000L,
            speed = 1.0,
            playing = true,
            buffering = false,
            shuffle = false,
            repeatContext = false,
            repeatTrack = false,
        )
        holder.applyConnectPlayback(remote)
        assertEquals(PlaybackOwner.REMOTE, holder.state.value.owner)
        assertEquals(null, holder.ensureLocalEvent())
    }
}
