package com.talkback.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Four-person star: UI reads must not renew edge-fact time; ICE/HELLO observations may.
 */
class ConferencePresenceStarReadContractTest {

    private val members4 = listOf("M01", "M02", "M03", "M04")
    private val t0 = 50_000L

    private fun star(meshGeneration: Long = 1L) =
        ConferenceTopologyContract.composeAnchorAdmission(
            AnchorAdmissionInput(
                conferenceId = "c1",
                hostModuleId = "M01",
                anchorId = "M01",
                members = members4,
                meshGeneration = meshGeneration,
                anchorEpoch = 10L,
            ),
        )

    private fun fact(
        spoke: String,
        usable: Boolean,
        producedAtMs: Long,
        producer: String = "M01",
        meshGeneration: Long = 1L,
    ) = PerEdgeMediaUsabilityFact(
        conferenceId = "c1",
        anchorEpoch = 10L,
        meshGeneration = meshGeneration,
        producedAtMs = producedAtMs,
        producerModuleId = producer,
        edge = MediaEdge("M01", spoke),
        usable = usable,
    )

    private fun project(
        store: ConferencePerEdgeMediaFactStore,
        topology: ConferenceTopologySnapshot,
        readNowMs: Long,
        recovering: Set<String> = emptySet(),
    ): ParticipantPresenceProjection {
        val stored = store.facts(topology.conferenceId)
        val observationMs = stored.maxOfOrNull { it.producedAtMs } ?: readNowMs
        val observed =
            ConferencePresenceFactsAdapter.projectFromObservation(
                conferenceId = topology.conferenceId,
                producerModuleId = topology.anchorId!!,
                rosterEpoch = topology.rosterEpoch,
                anchorEpoch = topology.anchorEpoch,
                meshGeneration = topology.meshGeneration,
                producedAtMs = observationMs,
                localModuleId = "M02",
                iceConnectedRemoteIds = setOf("M01"),
                topology = topology,
                perEdgeFacts = stored,
                nowMs = readNowMs,
            )
        return ConferencePresenceProjector.compose(
            conferenceId = topology.conferenceId,
            canonicalRoster = topology.members,
            currentAnchorEpoch = topology.anchorEpoch,
            snapshot = observed.snapshot,
            nowMs = readNowMs,
            recoveringModuleIds = recovering,
        )
    }

    @Test
    fun fourPersonStar_readDoesNotRenew_helloFailureUpdates_oldRecoveringDoesNotCover() {
        val topology = star()
        val store = ConferencePerEdgeMediaFactStore()
        store.upsert(topology, fact("M03", usable = true, producedAtMs = t0), t0)
        store.upsert(topology, fact("M04", usable = true, producedAtMs = t0), t0)
        store.upsertLocalIceObservation(
            topology,
            fact("M02", usable = true, producedAtMs = t0, producer = "M02"),
            t0,
        )

        val first = project(store, topology, readNowMs = t0 + 100)
        val second = project(store, topology, readNowMs = t0 + 400)
        assertEquals(t0, store.facts("c1").maxOf { it.producedAtMs })
        val m04First = first.participants.single { it.moduleId == "M04" }
        val m04Second = second.participants.single { it.moduleId == "M04" }
        assertTrue(m04First.mediaConnected)
        assertEquals(CppMediaRelation.VIA_ANCHOR, m04First.mediaRelation)
        assertEquals(m04First.mediaRelation, m04Second.mediaRelation)
        assertEquals(m04First.evidence, m04Second.evidence)
        assertFalse("M04" in first.recoveringPeers)

        val covered =
            project(store, topology, readNowMs = t0 + 500, recovering = setOf("M04"))
        assertTrue(covered.participants.single { it.moduleId == "M04" }.mediaConnected)
        assertFalse(
            "fresh usable star edge must not be covered by old recovering",
            "M04" in covered.recoveringPeers,
        )

        store.upsert(topology, fact("M04", usable = false, producedAtMs = t0 + 800), t0 + 800)
        val afterFail = project(store, topology, readNowMs = t0 + 900)
        val m04Fail = afterFail.participants.single { it.moduleId == "M04" }
        assertFalse(m04Fail.mediaConnected)
        assertEquals(CppMediaRelation.NONE, m04Fail.mediaRelation)
        assertEquals(t0 + 800, store.facts("c1").single { it.edge == MediaEdge("M01", "M04") }.producedAtMs)
    }

    @Test
    fun expiredStoredIncident_doesNotBlockLiveLocalIce() {
        val topology = star()
        val store = ConferencePerEdgeMediaFactStore()
        val ice =
            fact("M02", usable = true, producedAtMs = t0, producer = "M02").copy(
                edge = MediaEdge("M01", "M02"),
            )
        store.upsertLocalIceObservation(topology, ice, t0)
        val readMs = t0 + ConferencePresenceProjector.DEFAULT_STALE_AFTER_MS + 100
        val observed =
            ConferencePresenceFactsAdapter.projectFromObservation(
                conferenceId = topology.conferenceId,
                producerModuleId = topology.anchorId!!,
                rosterEpoch = topology.rosterEpoch,
                anchorEpoch = topology.anchorEpoch,
                meshGeneration = topology.meshGeneration,
                producedAtMs = readMs,
                localModuleId = "M02",
                iceConnectedRemoteIds = setOf("M01"),
                topology = topology,
                perEdgeFacts = store.facts(topology.conferenceId),
                nowMs = readMs,
            )
        assertEquals(CppMediaRelation.DIRECT, observed.snapshot.mediaByModuleId["M01"])
        val composed =
            ConferencePresenceProjector.compose(
                conferenceId = topology.conferenceId,
                canonicalRoster = topology.members,
                currentAnchorEpoch = topology.anchorEpoch,
                snapshot = observed.snapshot,
                nowMs = readMs,
            )
        val anchor = composed.participants.single { it.moduleId == "M01" }
        assertTrue(anchor.mediaConnected)
        assertEquals(CppEvidence.FRESH, anchor.evidence)
    }

    @Test
    fun localIceDuplicate_doesNotRefreshProducedAtMs() {
        val topology = star()
        val store = ConferencePerEdgeMediaFactStore()
        val ice = fact("M02", usable = true, producedAtMs = t0, producer = "M02")
        store.upsertLocalIceObservation(topology, ice, t0)
        store.upsertLocalIceObservation(
            topology,
            ice.copy(producedAtMs = t0 + 4_000),
            t0 + 4_000,
        )
        assertEquals(t0, store.facts("c1").single().producedAtMs)
    }

    @Test
    fun authoritativeHello_sameUsable_mayRenewFreshness() {
        val topology = star()
        val store = ConferencePerEdgeMediaFactStore()
        store.upsert(topology, fact("M04", usable = true, producedAtMs = t0), t0)
        store.upsert(topology, fact("M04", usable = true, producedAtMs = t0 + 3_000), t0 + 3_000)
        assertEquals(t0 + 3_000, store.facts("c1").single().producedAtMs)
    }

    @Test
    fun generationNSameEndpoints_edgeOnlyMergeBlocksCurrentLiveIce() {
        val genN = star(meshGeneration = 1L)
        val genN1 = star(meshGeneration = 2L)
        val held = fact("M02", usable = true, producedAtMs = t0, producer = "M02", meshGeneration = 1L)
        val live =
            ConferencePresenceFactsAdapter.incidentFactsFromLocalIce(
                topology = genN1,
                localModuleId = "M02",
                iceConnectedRemoteIds = setOf("M01"),
                producedAtMs = t0 + 200,
            ).single { it.edge == MediaEdge("M01", "M02") }
        val blockedByEdgeOnly = listOf(held).none { it.edge == live.edge }
        assertFalse("pre-fix merge compared edge only and blocked gen N+1 fill", blockedByEdgeOnly)
        assertFalse(
            ConferencePresenceFactsAdapter.occupiesCurrentTopologyEdge(held, live, genN1),
        )
        assertTrue(
            ConferencePresenceFactsAdapter.occupiesCurrentTopologyEdge(
                held.copy(meshGeneration = 2L),
                live,
                genN1,
            ),
        )
        assertEquals(1L, genN.meshGeneration)
    }

    @Test
    fun generationAdvance_liveIceFillsUntilCurrentGenFailureArrives() {
        val genN = star(meshGeneration = 1L)
        val genN1 = star(meshGeneration = 2L)
        val store = ConferencePerEdgeMediaFactStore()
        store.upsert(
            genN,
            fact("M02", usable = true, producedAtMs = t0, producer = "M02", meshGeneration = 1L),
            t0,
        )
        val beforeFail = project(store, genN1, readNowMs = t0 + 200)
        val anchorBefore = beforeFail.participants.single { it.moduleId == "M01" }
        assertTrue(anchorBefore.mediaConnected)
        assertEquals(CppMediaRelation.DIRECT, anchorBefore.mediaRelation)

        store.upsert(
            genN1,
            fact("M02", usable = false, producedAtMs = t0 + 400, producer = "M01", meshGeneration = 2L),
            t0 + 400,
        )
        val afterFail = project(store, genN1, readNowMs = t0 + 500)
        val anchorAfter = afterFail.participants.single { it.moduleId == "M01" }
        assertFalse(anchorAfter.mediaConnected)
        assertEquals(CppMediaRelation.NONE, anchorAfter.mediaRelation)
    }

    @Test
    fun recoveringStillShowsWhenStarEdgeNotConnected() {
        val topology = star()
        val store = ConferencePerEdgeMediaFactStore()
        store.upsert(topology, fact("M04", usable = false, producedAtMs = t0), t0)
        val p = project(store, topology, readNowMs = t0, recovering = setOf("M04"))
        assertFalse(p.participants.single { it.moduleId == "M04" }.mediaConnected)
        assertTrue("M04" in p.recoveringPeers)
    }
}
