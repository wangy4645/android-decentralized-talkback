package com.talkback.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConferenceResidualPcPurgeRuntimeTest {

    @Test
    fun shouldScheduleProbe_respectsPendingAndConnected() {
        assertFalse(
            ConferenceResidualPcPurgeRuntime.shouldScheduleProbe(
                moduleId = "M04",
                activeModuleId = "M01",
                pendingSrdPeers = setOf("M04"),
                isConferenceConnected = false,
                hasEngine = true,
            )
        )
        assertFalse(
            ConferenceResidualPcPurgeRuntime.shouldScheduleProbe(
                moduleId = "M04",
                activeModuleId = "M01",
                pendingSrdPeers = emptySet(),
                isConferenceConnected = true,
                hasEngine = true,
            )
        )
        assertTrue(
            ConferenceResidualPcPurgeRuntime.shouldScheduleProbe(
                moduleId = "M04",
                activeModuleId = "M01",
                pendingSrdPeers = emptySet(),
                isConferenceConnected = false,
                hasEngine = true,
            )
        )
    }

    @Test
    fun shouldReleaseAfterProbe_rejectsStaleEngineAndProtectedHandoff() {
        assertTrue(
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
        )
        assertFalse(
            ConferenceResidualPcPurgeRuntime.shouldReleaseAfterProbe(
                snapshotResult = ConferenceResidualPcPurgeRuntime.ProbeSnapshotResult.STUCK_OFFERER,
                sessionStillHostConference = true,
                engineIdentityMatches = false,
                pcGenerationMatches = true,
                isConferenceConnected = false,
                isPendingSrd = false,
                admissionHandoffActive = false,
                hostOutstandingOfferLineageId = null,
            )
        )
        assertFalse(
            ConferenceResidualPcPurgeRuntime.shouldReleaseAfterProbe(
                snapshotResult = ConferenceResidualPcPurgeRuntime.ProbeSnapshotResult.INCONCLUSIVE,
                sessionStillHostConference = true,
                engineIdentityMatches = true,
                pcGenerationMatches = true,
                isConferenceConnected = false,
                isPendingSrd = false,
                admissionHandoffActive = false,
                hostOutstandingOfferLineageId = null,
            )
        )
        assertFalse(
            ConferenceResidualPcPurgeRuntime.shouldReleaseAfterProbe(
                snapshotResult = ConferenceResidualPcPurgeRuntime.ProbeSnapshotResult.STUCK_OFFERER,
                sessionStillHostConference = true,
                engineIdentityMatches = true,
                pcGenerationMatches = true,
                isConferenceConnected = false,
                isPendingSrd = false,
                admissionHandoffActive = true,
                hostOutstandingOfferLineageId = "CR1",
            )
        )
    }

    @Test
    fun classifyNegotiationSnapshot_detectsStuckOfferer() {
        assertEquals(
            ConferenceResidualPcPurgeRuntime.ProbeSnapshotResult.STUCK_OFFERER,
            ConferenceResidualPcPurgeRuntime.classifyNegotiationSnapshot(
                signalingState = "HAVE_LOCAL_OFFER",
                remoteDescriptionType = null,
            )
        )
        assertEquals(
            ConferenceResidualPcPurgeRuntime.ProbeSnapshotResult.NOT_STUCK_OFFERER,
            ConferenceResidualPcPurgeRuntime.classifyNegotiationSnapshot(
                signalingState = "STABLE",
                remoteDescriptionType = "ANSWER",
            )
        )
    }
}

class ResidualPcProbeCoalescerTest {

    @Test
    fun onlyOneProbePerEdgeUntilEnd() {
        val coalescer = ResidualPcProbeCoalescer()
        val edge = "sess|M04"
        assertTrue(coalescer.tryBegin(edge))
        assertFalse(coalescer.tryBegin(edge))
        coalescer.end(edge)
        assertTrue(coalescer.tryBegin(edge))
    }
}