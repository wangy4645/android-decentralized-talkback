package com.talkback.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression: residual PC probe JNI must not block coordinator GROUP_ACCEPT / cancel paths.
 */
class ConferenceResidualPcPurgeIsolationTest {

    @Test
    fun blockedResidualProbe_doesNotBlockSecondAcceptOnCoordinator() {
        val coordinator = Executors.newSingleThreadExecutor { r ->
            Thread(r, "talkback-coordinator")
        }
        val media = PeerMediaExecutors(threadNamePrefix = "test-edge")
        val coalescer = ResidualPcProbeCoalescer()
        val probeHold = CountDownLatch(1)
        val probeEntered = CountDownLatch(1)
        val secondAccept = CountDownLatch(1)
        val edgeKey = ConferenceMediaJniAffinity.edgeKey(SESSION, "M03")
        try {
            coordinator.execute {
                if (coalescer.tryBegin(edgeKey)) {
                    ConferenceMediaJniAffinity.dispatch(
                        media,
                        SESSION,
                        "M03",
                        EdgeMediaTaskType.RESIDUAL_PC_PROBE,
                        origin = "residual_pc_probe_test",
                    ) {
                        probeEntered.countDown()
                        probeHold.await(5, TimeUnit.SECONDS)
                    }
                }
            }
            assertTrue(probeEntered.await(1, TimeUnit.SECONDS))
            coordinator.execute {
                secondAccept.countDown()
            }
            assertTrue(
                "Second ACCEPT must finish on coordinator while probe JNI is blocked",
                secondAccept.await(500, TimeUnit.MILLISECONDS)
            )
        } finally {
            probeHold.countDown()
            coalescer.end(edgeKey)
            media.shutdownAll()
            coordinator.shutdownNow()
        }
    }

    @Test
    fun duplicatePurgeTrigger_coalescesToSingleProbe() {
        val media = PeerMediaExecutors(threadNamePrefix = "test-edge")
        val coalescer = ResidualPcProbeCoalescer()
        val probeStarts = AtomicInteger(0)
        val edgeKey = ConferenceMediaJniAffinity.edgeKey(SESSION, "M04")
        val done = CountDownLatch(1)
        try {
            repeat(2) {
                if (coalescer.tryBegin(edgeKey)) {
                    ConferenceMediaJniAffinity.dispatch(
                        media,
                        SESSION,
                        "M04",
                        EdgeMediaTaskType.RESIDUAL_PC_PROBE,
                        origin = "residual_pc_probe_dup",
                    ) {
                        probeStarts.incrementAndGet()
                        done.countDown()
                    }
                }
            }
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals(1, probeStarts.get())
        } finally {
            coalescer.end(edgeKey)
            media.shutdownAll()
        }
    }

    @Test
    fun staleProbeResult_rejectedWhenGenerationChanges() {
        val release = ConferenceResidualPcPurgeRuntime.shouldReleaseAfterProbe(
            snapshotResult = ConferenceResidualPcPurgeRuntime.ProbeSnapshotResult.STUCK_OFFERER,
            sessionStillHostConference = true,
            engineIdentityMatches = true,
            pcGenerationMatches = false,
            isConferenceConnected = false,
            isPendingSrd = false,
            admissionHandoffActive = false,
            hostOutstandingOfferLineageId = null,
        )
        assertTrue(!release)
    }

    @Test
    fun stuckOffererStillReleasableWhenEvidenceComplete() {
        val facts = CopyOnWriteArrayList<String>()
        if (
            ConferenceResidualPcPurgeRuntime.shouldReleaseAfterProbe(
                snapshotResult = ConferenceResidualPcPurgeRuntime.ProbeSnapshotResult.STUCK_OFFERER,
                sessionStillHostConference = true,
                engineIdentityMatches = true,
                pcGenerationMatches = true,
                isConferenceConnected = false,
                isPendingSrd = false,
                admissionHandoffActive = false,
                hostOutstandingOfferLineageId = null,
            )
        ) {
            facts += "RELEASE"
        }
        assertTrue(facts.contains("RELEASE"))
    }

    companion object {
        private const val SESSION = "274f97c3-1b7d-4c02-a291-02fcf31cdd11"
    }
}