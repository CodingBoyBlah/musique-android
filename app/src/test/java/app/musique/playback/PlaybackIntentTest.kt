package app.musique.playback

import app.musique.core.model.PlayableAudio
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class PlaybackIntentTest {
    @Test
    fun `a rapid second tap cancels a buffering play and the next tap resumes`() {
        val holder = PlaybackStateHolder()
        holder.setActiveDevice(true)
        holder.setAudio(PlayableAudio("a", "spotify:track:a", "A", emptyList()))
        holder.setBuffering(true)
        repeat(100) {
            holder.playbackIntent.playByUser()
            assertTrue(holder.shouldPauseOnToggle())
            holder.playbackIntent.pauseByUser()
            assertFalse(holder.shouldPauseOnToggle())
        }
    }

    @Test
    fun `pause freezes the audible position and a late play cannot restart it`() = runBlocking {
        val holder = PlaybackStateHolder()
        holder.setActiveDevice(true)
        holder.setBuffering(false)
        holder.playbackIntent.playByUser()
        holder.setPlaying(true)
        holder.heardPosition = { 4_000L }
        holder.playbackIntent.pauseByUser()
        holder.setPlaying(false)
        holder.heardPosition = { 9_000L }
        holder.setPlaying(true)
        assertEquals(4.seconds, holder.estimatePosition())
        assertFalse(holder.state.value.isPlaying)
    }

    @Test
    fun `a position arriving before metadata cannot inherit the previous track duration`() {
        val holder = PlaybackStateHolder()
        holder.setActiveDevice(true)
        val first = PlayableAudio("a", "spotify:track:a", "A", emptyList(), 30_000)
        val next = PlayableAudio("b", "spotify:track:b", "B", emptyList(), 180_000)
        holder.setAudio(first)
        holder.setLocalPosition(next.uri, 75_000, 500, first)
        assertEquals(next.uri, holder.state.value.currentAudio?.uri)
        assertEquals(0.seconds, holder.state.value.position.duration)
        holder.setAudio(next)
        assertEquals(75.seconds, holder.estimatePosition())
        assertEquals(180.seconds, holder.state.value.position.duration)
        assertEquals(500L, holder.state.value.position.lastSync)
    }

    @Test
    fun `buffering freezes the clock until output resumes`() = runBlocking {
        val holder = PlaybackStateHolder()
        holder.setActiveDevice(true)
        holder.setBuffering(false)
        holder.setPlaying(true)
        holder.heardPosition = { 5_000L }
        holder.setBuffering(true)
        holder.heardPosition = { null }
        assertEquals(5.seconds, holder.estimatePosition())
        holder.setBuffering(false)
        assertEquals(5.seconds, holder.state.value.position.active)
    }

    @Test
    fun `audio focus gain cannot undo a user pause`() {
        val intent = PlaybackIntent()
        intent.pauseByUser()

        assertFalse(intent.resumeAfterAudioFocus())
        assertFalse(intent.canPlay)
        assertTrue(intent.state.value.userPaused)
    }

    @Test
    fun `user pause during a focus interruption cancels automatic resume`() {
        val intent = PlaybackIntent()
        intent.pauseForAudioFocus()
        intent.pauseByUser()

        assertFalse(intent.resumeAfterAudioFocus())
        assertFalse(intent.canPlay)
    }

    @Test
    fun `focus interruption may resume only once`() {
        val intent = PlaybackIntent()
        intent.pauseForAudioFocus()

        assertFalse(intent.canPlay)
        assertTrue(intent.resumeAfterAudioFocus())
        assertTrue(intent.canPlay)
        assertFalse(intent.resumeAfterAudioFocus())
    }

    @Test
    fun `unsolicited focus gain does not start playback`() {
        assertFalse(PlaybackIntent().resumeAfterAudioFocus())
    }

    @Test
    fun `focus gain during rebuild leaves one pending resume`() {
        val intent = PlaybackIntent()
        intent.pauseForAudioFocus()

        assertTrue(intent.resumeAfterAudioFocus(deferResume = true))
        assertTrue(intent.canPlay)
        assertTrue(intent.consumeFocusResume())
        assertFalse(intent.consumeFocusResume())
    }

    @Test
    fun `explicit pause clears a pending focus resume`() {
        val intent = PlaybackIntent()
        intent.pauseForAudioFocus()
        intent.resumeAfterAudioFocus(deferResume = true)
        intent.pauseByUser()

        assertFalse(intent.consumeFocusResume())
        assertFalse(intent.canPlay)
    }

    @Test
    fun `explicit play clears the user pause`() {
        val intent = PlaybackIntent()
        intent.pauseByUser()
        intent.pauseForAudioFocus()
        intent.playByUser()

        assertTrue(intent.canPlay)
        assertFalse(intent.state.value.userPaused)
        assertFalse(intent.state.value.focusPaused)
    }

    @Test
    fun `a pause invalidates an asynchronous playback request even if already paused`() {
        val intent = PlaybackIntent()
        intent.pauseByUser()
        val requestGeneration = intent.state.value.generation
        intent.pauseByUser()

        assertTrue(intent.state.value.generation > requestGeneration)
        assertFalse(intent.canPlay)
    }

    @Test
    fun `play helper also respects explicit pause`() = runBlocking {
        val holder = PlaybackStateHolder()
        holder.playbackIntent.pauseByUser()
        holder.play()

        assertFalse(holder.state.value.isPlaying)
    }

    @Test
    fun `delayed native playing event cannot override pause`() = runBlocking {
        val holder = PlaybackStateHolder()
        holder.playbackIntent.pauseByUser()
        holder.setPlaying(true)

        assertFalse(holder.state.value.isPlaying)
    }

    @Test
    fun `resetting playback state does not forget the user pause`() = runBlocking {
        val holder = PlaybackStateHolder()
        holder.playbackIntent.pauseByUser()
        holder.reset()
        holder.setPlaying(true)

        assertFalse(holder.state.value.isPlaying)
        assertTrue(holder.playbackIntent.state.value.userPaused)
    }

    @Test
    fun `paused position stays frozen until explicit play`() = runBlocking {
        val holder = PlaybackStateHolder()
        holder.setActiveDevice(true)
        holder.seekTo(12.seconds)
        holder.playbackIntent.pauseByUser()
        holder.setPlaying(true)

        assertEquals(12.seconds, holder.estimatePosition())
        holder.playbackIntent.playByUser()
        holder.setPlaying(true)
        assertTrue(holder.state.value.isPlaying)
        holder.playbackIntent.pauseByUser()
        holder.setPlaying(false)
        assertEquals(holder.state.value.position.active, holder.estimatePosition())
    }
}
