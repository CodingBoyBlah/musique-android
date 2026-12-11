package app.musique.data.repository

import app.musique.core.collection.ContextBanDto
import app.musique.core.connect.ConnectPlayback
import app.musique.core.connect.ConnectTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HiddenTracksRepositoryTest {
    private val playlistA = "spotify:playlist:playlistA"
    private val playlistB = "spotify:playlist:playlistB"
    private val track1 = "spotify:track:111"
    private val track2 = "spotify:track:222"
    private val track3 = "spotify:track:333"

    private fun snap(
        contextUri: String = playlistA,
        uri: String = track1,
        playing: Boolean = true,
        buffering: Boolean = false,
        repeatTrack: Boolean = false,
        trackProvider: String = "context",
        hasNextContextTrack: Boolean? = true,
        trackKey: String = "pb1|$uri",
        local: Boolean = true,
    ) = ConnectPlayback(
        target = ConnectTarget(
            session = CollectionSession("account", "login"),
            runtime = 1L,
            connection = 1L,
            ownership = 1L,
            deviceId = if (local) "local-dev" else "remote-dev",
            trackKey = trackKey,
        ),
        localDeviceId = "local-dev",
        deviceName = "Phone",
        uri = uri,
        durationMs = 180_000L,
        positionMs = 1_000L,
        sampledAtMs = 1_000L,
        speed = 1.0,
        playing = playing,
        buffering = buffering,
        shuffle = false,
        repeatContext = false,
        repeatTrack = repeatTrack,
        contextUri = contextUri,
        trackProvider = trackProvider,
        hasNextContextTrack = hasNextContextTrack,
    )

    @Test
    fun `initial load or context switch onto hidden track is not skipped`() {
        val tracker = HiddenAutoSkipTracker()
        val hidden = setOf(playlistA to track2)

        // Initial playback starts directly on hidden track2
        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track2),
                playByUserAt = 1_000L,
                nowMonotonicMs = 1_000L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )

        // Switching from another context into playlistB on a hidden track must not skip either
        val tracker2 = HiddenAutoSkipTracker()
        assertFalse(
            tracker2.evaluate(
                snap = snap(contextUri = "spotify:album:alb1", uri = track1),
                playByUserAt = 1_000L,
                nowMonotonicMs = 1_000L,
                isHidden = { c, u -> c == playlistB && u == track2 },
                hasNextContextTrack = true,
            )
        )
        assertFalse(
            tracker2.evaluate(
                snap = snap(contextUri = playlistB, uri = track2),
                playByUserAt = 2_000L,
                nowMonotonicMs = 2_100L,
                isHidden = { c, u -> c == playlistB && u == track2 },
                hasNextContextTrack = true,
            )
        )
    }

    @Test
    fun `user tapping hidden track in same playlist is not skipped even across snapshot lag`() {
        val tracker = HiddenAutoSkipTracker(settleWindowMs = 2_000L)
        val hidden = setOf(playlistA to track2)

        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track1),
                playByUserAt = 1_000L,
                nowMonotonicMs = 1_000L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )

        // User taps track2 at t=2_000, while poller briefly still sees track1 at t=2_050
        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track1),
                playByUserAt = 2_000L,
                nowMonotonicMs = 2_050L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )

        // Snapshot transitions to user-selected hidden track2 at t=2_350: must NOT skip
        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track2),
                playByUserAt = 2_000L,
                nowMonotonicMs = 2_350L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
    }

    @Test
    fun `natural advance in same playlist onto hidden track skips once across buffering transition`() {
        val tracker = HiddenAutoSkipTracker(settleWindowMs = 2_000L)
        val hidden = setOf(playlistA to track2)

        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track1),
                playByUserAt = 1_000L,
                nowMonotonicMs = 5_000L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
        // Brief buffering tick for track2 before playing=true
        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track2, playing = false, buffering = true),
                playByUserAt = 1_000L,
                nowMonotonicMs = 5_500L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
        // Starts playing hidden track2 naturally: skips!
        assertTrue(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track2, playing = true, buffering = false),
                playByUserAt = 1_000L,
                nowMonotonicMs = 6_000L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
        // Duplicate poll for track2 while skip takes effect must not skip again
        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track2, trackKey = "pb1-updated|$track2"),
                playByUserAt = 1_000L,
                nowMonotonicMs = 6_500L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
    }

    @Test
    fun `pause resume settles on current track then later natural advance skips hidden track`() {
        val tracker = HiddenAutoSkipTracker(settleWindowMs = 2_000L)
        val hidden = setOf(playlistA to track2)

        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track1, playing = true),
                playByUserAt = 1_000L,
                nowMonotonicMs = 1_000L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track1, playing = false),
                playByUserAt = 1_000L,
                nowMonotonicMs = 10_000L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
        // Resumed at 20_000, settles once past 22_000
        assertFalse(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track1, playing = true),
                playByUserAt = 20_000L,
                nowMonotonicMs = 25_000L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
        // Natural advance from track1 -> hidden track2 skips
        assertTrue(
            tracker.evaluate(
                snap = snap(contextUri = playlistA, uri = track2, playing = true),
                playByUserAt = 20_000L,
                nowMonotonicMs = 90_000L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
    }

    @Test
    fun `queued autoplay repeatOne and lastContextTrack hidden tracks are never skipped`() {
        val hidden = setOf(playlistA to track2)

        // Queue provider
        val queueTracker = HiddenAutoSkipTracker()
        queueTracker.evaluate(snap(playlistA, track1), 1_000L, 1_000L, { c, u -> (c to u) in hidden }, true)
        assertFalse(
            queueTracker.evaluate(
                snap(playlistA, track2, trackProvider = "queue", hasNextContextTrack = true),
                1_000L,
                10_000L,
                { c, u -> (c to u) in hidden },
                true,
            )
        )

        // Autoplay provider
        val autoplayTracker = HiddenAutoSkipTracker()
        autoplayTracker.evaluate(snap(playlistA, track1), 1_000L, 1_000L, { c, u -> (c to u) in hidden }, true)
        assertFalse(
            autoplayTracker.evaluate(
                snap(playlistA, track2, trackProvider = "autoplay", hasNextContextTrack = true),
                1_000L,
                10_000L,
                { c, u -> (c to u) in hidden },
                true,
            )
        )

        // Repeat one
        val repeatOneTracker = HiddenAutoSkipTracker()
        repeatOneTracker.evaluate(snap(playlistA, track1), 1_000L, 1_000L, { c, u -> (c to u) in hidden }, true)
        assertFalse(
            repeatOneTracker.evaluate(
                snap(playlistA, track2, repeatTrack = true, hasNextContextTrack = true),
                1_000L,
                10_000L,
                { c, u -> (c to u) in hidden },
                true,
            )
        )

        // Last track of context (let autoplay handle it)
        val lastTrackTracker = HiddenAutoSkipTracker()
        lastTrackTracker.evaluate(snap(playlistA, track1), 1_000L, 1_000L, { c, u -> (c to u) in hidden }, true)
        assertFalse(
            lastTrackTracker.evaluate(
                snap(playlistA, track2, hasNextContextTrack = false),
                1_000L,
                10_000L,
                { c, u -> (c to u) in hidden },
                false,
            )
        )
    }

    @Test
    fun `manual skip from setTrackHidden prevents observer double skip`() {
        val tracker = HiddenAutoSkipTracker()
        val hidden = setOf(playlistA to track1, playlistA to track3)
        val initial = snap(playlistA, track1, trackKey = "pb|1")

        tracker.evaluate(initial, 1_000L, 1_000L, { _, _ -> false }, true)
        tracker.recordManualSkip(playlistA, initial, 1_000L)

        // Same track arrives again with different trackKey before next track starts -> must NOT skip again
        assertFalse(
            tracker.evaluate(
                snap(playlistA, track1, trackKey = "pb|1b"),
                playByUserAt = 1_000L,
                nowMonotonicMs = 1_200L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )

        // When next track turns out to be hidden track3, observer cleanly skips track3
        assertTrue(
            tracker.evaluate(
                snap(playlistA, track3, trackKey = "pb|3"),
                playByUserAt = 1_000L,
                nowMonotonicMs = 1_800L,
                isHidden = { c, u -> (c to u) in hidden },
                hasNextContextTrack = true,
            )
        )
    }

    @Test
    fun `refresh force true does not overwrite in flight optimistic setTrackHidden`() = runTest {
        val refreshGate = CompletableDeferred<Unit>()
        val writeGate = CompletableDeferred<Unit>()
        var serverBans = emptyList<ContextBanDto>()

        val store = HiddenTracksStateStore(
            fetchContextBans = {
                refreshGate.await()
                serverBans
            },
            fetchIgnoredInRecs = { emptyList() },
            writeContextBan = { trackUri, contextUri, banned ->
                writeGate.await()
                if (banned) {
                    serverBans = listOf(ContextBanDto(uri = trackUri, contextUri = contextUri))
                }
            },
            writeIgnoredInRecs = { _, _ -> },
        )

        val refreshJob = launch { store.refresh(force = true) }
        runCurrent()

        val writeJob = launch { store.setTrackHidden(playlistA, track1, hidden = true) }
        runCurrent()
        assertTrue(store.isHidden(playlistA, track1))

        // Stale refresh returns empty list while write is still in flight -> must NOT overwrite optimistic hide!
        refreshGate.complete(Unit)
        runCurrent()
        assertTrue(store.isHidden(playlistA, track1))

        writeGate.complete(Unit)
        refreshJob.join()
        writeJob.join()
        assertTrue(store.isHidden(playlistA, track1))
    }

    @Test
    fun `cancellation exception in setTrackHidden is rethrown and rolls back optimistic update`() = runTest {
        val writeStarted = CompletableDeferred<Unit>()
        val store = HiddenTracksStateStore(
            fetchContextBans = { emptyList() },
            fetchIgnoredInRecs = { emptyList() },
            writeContextBan = { _, _, _ ->
                writeStarted.complete(Unit)
                CompletableDeferred<Unit>().await()
            },
            writeIgnoredInRecs = { _, _ -> },
        )

        val deferred = async {
            try {
                store.setTrackHidden(playlistA, track1, hidden = true)
                null
            } catch (c: CancellationException) {
                c
            }
        }
        writeStarted.await()
        assertTrue(store.isHidden(playlistA, track1))

        deferred.cancel()
        runCurrent()
        assertFalse(store.isHidden(playlistA, track1))

        // Direct CancellationException thrown inside suspend call must also rethrow (not Result.failure)
        val rethrowingStore = HiddenTracksStateStore(
            fetchContextBans = { emptyList() },
            fetchIgnoredInRecs = { emptyList() },
            writeContextBan = { _, _, _ -> throw CancellationException("cancelled by caller") },
            writeIgnoredInRecs = { _, _ -> },
        )
        var caughtCancellation: CancellationException? = null
        try {
            rethrowingStore.setTrackHidden(playlistA, track1, hidden = true)
        } catch (c: CancellationException) {
            caughtCancellation = c
        }
        assertEquals("cancelled by caller", caughtCancellation?.message)
        assertFalse(rethrowingStore.isHidden(playlistA, track1))
    }
}
