package app.musique.ui.viewmodel.library

import app.musique.core.BlendInvitation
import app.musique.core.BlendInvitationMember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BlendViewModelTest {
    @Test
    fun `join emits OpenBlend exactly once even when post join invitation reload sees ALREADY_JOINED`() = runTest {
        val events = mutableListOf<BlendViewModel.Event>()
        var stored: StoredPendingBlendInvite? = null

        val controller = BlendSessionController(
            scope = backgroundScope,
            fetchInvitation = {
                BlendInvitation(
                    pageType = BlendInvitation.ALREADY_JOINED,
                    playlistUri = "spotify:playlist:blend123",
                )
            },
            createInviteLink = { "https://open.spotify.com/blend/taste-match/inv1" },
            resolveInviteId = { "inv1" },
            joinBlendInvite = { "spotify:playlist:blend123" },
            onBlendAvailable = {},
            loadStoredInvite = { stored },
            saveStoredInvite = { stored = it },
        )
        controller.setForeground(true)
        val collectJob = backgroundScope.launch { controller.events.collect { events += it } }
        runCurrent()

        controller.load("inv1")
        // Initial load returned ALREADY_JOINED -> wait: test fresh READY invite then join!
        collectJob.cancel()

        val freshEvents = mutableListOf<BlendViewModel.Event>()
        var joined = false
        val readyController = BlendSessionController(
            scope = backgroundScope,
            fetchInvitation = {
                if (!joined) {
                    BlendInvitation(pageType = BlendInvitation.READY_TO_JOIN_EMPTY_BLEND)
                } else {
                    BlendInvitation(
                        pageType = BlendInvitation.ALREADY_JOINED,
                        playlistUri = "spotify:playlist:blend999",
                    )
                }
            },
            createInviteLink = { "https://open.spotify.com/blend/taste-match/inv2" },
            resolveInviteId = { "inv2" },
            joinBlendInvite = {
                joined = true
                "spotify:playlist:blend999"
            },
            onBlendAvailable = {},
            loadStoredInvite = { null },
            saveStoredInvite = {},
        )
        readyController.setForeground(true)
        val freshCollect = backgroundScope.launch { readyController.events.collect { freshEvents += it } }
        runCurrent()

        readyController.load("inv2")
        runCurrent()
        assertEquals(emptyList<BlendViewModel.Event>(), freshEvents)

        readyController.joinAndAwait()
        runCurrent()

        assertEquals(listOf(BlendViewModel.Event.OpenBlend("spotify:playlist:blend999")), freshEvents)
        assertFalse(readyController.busy.value)
        freshCollect.cancel()
    }

    @Test
    fun `polling awaits each request sequentially without overlapping requests and reads fresh state`() = runTest {
        var stored: StoredPendingBlendInvite? = null
        var inFlight = 0
        var maxConcurrent = 0
        var now = 1_000L
        val pollGate = CompletableDeferred<Unit>()
        var pollCount = 0

        val controller = BlendSessionController(
            scope = backgroundScope,
            fetchInvitation = {
                inFlight++
                maxConcurrent = maxOf(maxConcurrent, inFlight)
                pollCount++
                try {
                    if (pollCount == 1) pollGate.await()
                    BlendInvitation(
                        pageType = BlendInvitation.PENDING_INVITATION,
                        members = listOf(BlendInvitationMember(username = "u1", name = "Me")),
                    )
                } finally {
                    inFlight--
                }
            },
            createInviteLink = { "https://open.spotify.com/blend/taste-match/abc" },
            resolveInviteId = { "abc" },
            joinBlendInvite = { "spotify:playlist:blend" },
            onBlendAvailable = {},
            loadStoredInvite = { stored },
            saveStoredInvite = { stored = it },
            nowMs = { now },
            pollIntervalMs = 5_000L,
        )
        controller.setForeground(true)
        controller.createInviteAndAwait()
        runCurrent()

        // First poll starts after 5s and suspends at pollGate
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, pollCount)
        assertEquals(1, maxConcurrent)

        // While first request is slow and suspended, advancing 15s MUST NOT overlap another poll request
        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals(1, pollCount)
        assertEquals(1, maxConcurrent)

        // User dismisses pending invite while request is still in flight -> fresh state check discards stale response!
        controller.dismissPendingInvite()
        pollGate.complete(Unit)
        runCurrent()
        assertNull(controller.pendingInvite.value)
        assertNull(stored)
    }

    @Test
    fun `polling stops and marks invite expired after 24 hours using createdAtMs`() = runTest {
        var now = 1_000L
        var stored: StoredPendingBlendInvite? = StoredPendingBlendInvite(
            link = "https://open.spotify.com/blend/taste-match/old",
            invitationId = "old",
            phase = PendingInvitePhase.Pending.name,
            createdAtMs = 1_000L,
        )
        var calls = 0

        val controller = BlendSessionController(
            scope = backgroundScope,
            fetchInvitation = {
                calls++
                BlendInvitation(pageType = BlendInvitation.PENDING_INVITATION)
            },
            createInviteLink = { "" },
            resolveInviteId = { null },
            joinBlendInvite = { "" },
            onBlendAvailable = {},
            loadStoredInvite = { stored },
            saveStoredInvite = { stored = it },
            nowMs = { now },
            pollIntervalMs = 5_000L,
        )
        controller.setForeground(true)

        // Before 24h, one poll runs
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, calls)
        assertEquals(PendingInvitePhase.Pending, controller.pendingInvite.value?.phase)

        // Cross 24h TTL
        now = 1_000L + PENDING_INVITE_TTL_MS + 1L
        advanceTimeBy(5_000L)
        runCurrent()

        assertEquals(PendingInvitePhase.Expired, controller.pendingInvite.value?.phase)
        assertEquals(PendingInvitePhase.Expired.name, stored?.phase)

        // Advancing further time never polls again
        val callsAtExpiry = calls
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(callsAtExpiry, calls)
    }

    @Test
    fun `auto open only fires when Blend screen is foregrounded`() = runTest {
        var now = 1_000L
        var stored: StoredPendingBlendInvite? = StoredPendingBlendInvite(
            link = "https://open.spotify.com/blend/taste-match/fg1",
            invitationId = "fg1",
            phase = PendingInvitePhase.Pending.name,
            createdAtMs = 1_000L,
        )
        var joinedOnServer = false
        val events = mutableListOf<BlendViewModel.Event>()

        val controller = BlendSessionController(
            scope = backgroundScope,
            fetchInvitation = {
                if (joinedOnServer) {
                    BlendInvitation(
                        pageType = BlendInvitation.ALREADY_JOINED,
                        playlistUri = "spotify:playlist:blendFg",
                    )
                } else {
                    BlendInvitation(pageType = BlendInvitation.PENDING_INVITATION)
                }
            },
            createInviteLink = { "" },
            resolveInviteId = { null },
            joinBlendInvite = { "" },
            onBlendAvailable = {},
            loadStoredInvite = { stored },
            saveStoredInvite = { stored = it },
            nowMs = { now },
            pollIntervalMs = 5_000L,
        )
        val collectJob = backgroundScope.launch { controller.events.collect { events += it } }

        // Backgrounded: manual/load check discovers friend joined -> updates state to Joined, does NOT emit OpenBlend
        joinedOnServer = true
        controller.checkPendingInviteOnce(autoOpenOnJoin = true)
        runCurrent()
        assertEquals(PendingInvitePhase.Joined, controller.pendingInvite.value?.phase)
        assertEquals(emptyList<BlendViewModel.Event>(), events)

        // Returning to foreground on Blend screen opens the Blend once
        controller.setForeground(true)
        controller.refreshOnResume()
        runCurrent()
        assertEquals(listOf(BlendViewModel.Event.OpenBlend("spotify:playlist:blendFg")), events)

        collectJob.cancel()
    }

    @Test
    fun `createInvite rethrows CancellationException and clears busy flag`() = runTest {
        val controller = BlendSessionController(
            scope = backgroundScope,
            fetchInvitation = { BlendInvitation() },
            createInviteLink = { throw CancellationException("cancelled") },
            resolveInviteId = { null },
            joinBlendInvite = { "" },
            onBlendAvailable = {},
            loadStoredInvite = { null },
            saveStoredInvite = {},
        )

        var caught: CancellationException? = null
        try {
            controller.createInviteAndAwait()
        } catch (c: CancellationException) {
            caught = c
        }
        assertEquals("cancelled", caught?.message)
        assertFalse(controller.busy.value)
        assertNull(controller.pendingInvite.value)
    }
}
