package com.talkback.core.media

import com.talkback.core.webrtc.MediaBearerScope
import com.talkback.core.webrtc.ModuleMediaEngineFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A release transaction owns the engine instance it captured.
 * An accept request owns the ticket it captured.
 * A physical release owns the operation id assigned when it was queued.
 * None of them may act on a later occupant.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ConferenceAcceptReleaseRaceTest {
    @Test
    fun lateOldCloseActionMustKeepSuccessorEngine() {
        val factory = ModuleMediaEngineFactory(RuntimeEnvironment.getApplication(), useStub = true)
        val manager = MediaSessionManager(
            factory,
            releaseWatchdogScheduler = ReleaseWatchdogScheduler { _, _ -> },
        )
        val peer = "M02"
        manager.requestEngine(peer, MediaBearerScope.CONFERENCE, "A", onReady = {})
        val original = requireNotNull(factory.get(peer))
        lateinit var oldClose: () -> Unit
        manager.installAsyncMeshMediaRelease(MeshMediaAsyncRelease { _, session, _, action, done ->
            if (session == "A") {
                oldClose = {
                    action()
                    done(true)
                }
            } else {
                action()
                done(true)
            }
        })
        manager.admitConferenceRelease(peer, "A", "releaseSessionMedia")
        assertTrue(manager.testFireReleaseWatchdog(peer))
        assertNotNull(manager.recoverFailedConferenceOwnership(peer))
        manager.installAcceptContinuationEligibility { session, _, ticket ->
            session == "B" && ticket == 2L
        }
        manager.requestEngine(
            peer,
            MediaBearerScope.CONFERENCE,
            "B",
            onReady = {},
            intent = EngineRequestIntent.ACCEPT_CONTINUATION,
            acceptTicket = 2L,
        )
        val successor = requireNotNull(factory.get(peer))
        assertNotSame(original, successor)
        assertEquals("B", manager.conferenceEntrySessionId(peer))
        oldClose()
        assertSame("Late A removed B from the factory", successor, factory.get(peer))
    }

    @Test
    fun ordinaryProvisionMustRecheckCancelledTicket() {
        val factory = ModuleMediaEngineFactory(RuntimeEnvironment.getApplication(), useStub = true)
        val manager = MediaSessionManager(
            factory,
            releaseWatchdogScheduler = ReleaseWatchdogScheduler { _, _ -> },
        )
        val peer = "M02"
        var active = true
        manager.installAcceptContinuationEligibility { _, _, ticket -> active && ticket == 1L }
        val turns = java.util.ArrayDeque<() -> Unit>()
        manager.installMeshMediaCoordinatorDeferral { action -> turns.addLast(action) }
        manager.installAsyncMeshMediaRelease(MeshMediaAsyncRelease { _, _, origin, action, done ->
            if (origin == "mediaSessionProvision") {
                action()
                done(true)
            }
        })
        manager.requestEngine(
            peer,
            MediaBearerScope.CONFERENCE,
            "A",
            onReady = {},
            intent = EngineRequestIntent.ACCEPT_CONTINUATION,
            acceptTicket = 1L,
        )
        assertEquals(1, turns.size)
        active = false
        manager.admitConferenceRelease(peer, "A", "releaseSessionMedia")
        turns.removeFirst().invoke()
        assertNull("Cancelled attempt installed an engine", manager.conferenceEntrySessionId(peer))
    }

    @Test
    fun sameMeetingRetryWhenCancelPrecedesProvisionCompletion() {
        val factory = ModuleMediaEngineFactory(RuntimeEnvironment.getApplication(), useStub = true)
        val watchdogs = mutableListOf<() -> Unit>()
        val manager = MediaSessionManager(
            factory,
            releaseWatchdogScheduler = ReleaseWatchdogScheduler { _, fire -> watchdogs.add(fire) },
        )
        val peer = "M02"
        var currentTicket = 1L
        manager.installAcceptContinuationEligibility { session, module, ticket ->
            session == "meeting" && module == peer && ticket == currentTicket
        }
        val releases = java.util.ArrayDeque<() -> Unit>()
        val origins = mutableListOf<String>()
        manager.installAsyncMeshMediaRelease(MeshMediaAsyncRelease { _, _, origin, action, done ->
            origins.add(origin)
            releases.addLast {
                action()
                done(true)
            }
        })
        val ready = mutableListOf<Long>()
        val failed = mutableListOf<Long>()
        fun join(ticket: Long) {
            manager.requestEngine(
                peer,
                MediaBearerScope.CONFERENCE,
                "meeting",
                onReady = { ready.add(ticket) },
                onFailed = { failed.add(ticket) },
                intent = EngineRequestIntent.ACCEPT_CONTINUATION,
                acceptTicket = ticket,
            )
        }
        join(1L)
        assertEquals(listOf("mediaSessionProvision"), origins)
        currentTicket = 0L
        manager.admitConferenceRelease(peer, "meeting", "releaseSessionMedia")
        currentTicket = 2L
        join(2L)
        while (releases.isNotEmpty()) {
            releases.removeFirst().invoke()
        }
        val state = manager.engineOwnershipGateForTest().stateSnapshot(peer)
        val evidence = "gate=$state origins=$origins failed=$failed " +
            "inFlight=${manager.releaseInFlightModules()} watchdogs=${watchdogs.size}"
        assertEquals(evidence, listOf(2L), ready)
        assertTrue(evidence, watchdogs.isNotEmpty())
        assertEquals(evidence, EngineOwnershipGate.State.IDLE, state?.second)
    }

    @Test
    fun lateSuccessCannotFinishSuccessorClose() = runAdoptedCloseOverlap(lateSuccess = true)

    @Test
    fun lateFailureCannotFinishSuccessorClose() = runAdoptedCloseOverlap(lateSuccess = false)

    private fun runAdoptedCloseOverlap(lateSuccess: Boolean) {
        val factory = ModuleMediaEngineFactory(RuntimeEnvironment.getApplication(), useStub = true)
        val watchdogs = java.util.ArrayDeque<() -> Unit>()
        val manager = MediaSessionManager(
            factory,
            releaseWatchdogScheduler = ReleaseWatchdogScheduler { _, fire -> watchdogs.addLast(fire) },
        )
        val peer = "M02"
        var liveTicket = 0L
        manager.installAcceptContinuationEligibility { _, _, ticket -> ticket == liveTicket }
        val releases = java.util.ArrayDeque<(Boolean) -> Unit>()
        manager.installAsyncMeshMediaRelease(MeshMediaAsyncRelease { _, _, origin, action, done ->
            assertEquals("mediaSessionProvision", origin)
            releases.addLast { success ->
                if (success) action()
                done(success)
            }
        })
        val ready = mutableListOf<Long>()
        val failed = mutableListOf<Long>()
        fun accept(session: String, ticket: Long) {
            liveTicket = ticket
            manager.requestEngine(
                peer,
                MediaBearerScope.CONFERENCE,
                session,
                onReady = { ready.add(ticket) },
                onFailed = { failed.add(ticket) },
                intent = EngineRequestIntent.ACCEPT_CONTINUATION,
                acceptTicket = ticket,
            )
        }
        fun cancel(session: String) {
            liveTicket = 0
            manager.admitConferenceRelease(peer, session, "releaseSessionMedia")
        }
        accept("A", 1)
        cancel("A")
        watchdogs.removeFirst().invoke()
        assertEquals(listOf(1L), failed)
        assertNotNull(manager.recoverFailedConferenceOwnership(peer))
        accept("B", 2)
        cancel("B")
        accept("B", 3)
        val expectedGeneration = manager.testReleaseWatchdogGeneration(peer)
        assertEquals(2, releases.size)
        assertEquals(1, watchdogs.size)
        releases.removeFirst().invoke(lateSuccess)
        val state = manager.engineOwnershipGateForTest().stateSnapshot(peer)
        val evidence = "late success=$lateSuccess gate=$state ready=$ready failed=$failed " +
            "inFlight=${manager.releaseInFlightModules()}"
        assertEquals(evidence, EngineOwnershipGate.State.RELEASING, state?.second)
        assertEquals(evidence, expectedGeneration, manager.testReleaseWatchdogGeneration(peer))
        assertTrue(evidence, ready.isEmpty() && 3L !in failed)
        releases.removeFirst().invoke(true)
        assertEquals(listOf(3L), ready)
    }
}
