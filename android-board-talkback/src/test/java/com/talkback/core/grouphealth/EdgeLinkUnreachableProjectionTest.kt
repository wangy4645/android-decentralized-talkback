package com.talkback.core.grouphealth

import com.talkback.core.model.ModuleId
import com.talkback.core.session.GroupMembershipSupport
import com.talkback.core.session.SessionType
import com.talkback.core.session.TalkbackSession
import com.talkback.core.session.edge.EdgeKey
import com.talkback.core.session.edge.EdgeLinkController
import com.talkback.core.session.edge.EdgeLinkState
import com.talkback.core.session.edge.EdgeFact
import com.talkback.core.session.edge.EdgeRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F1.3.4-A G06: EdgeLink FAILED snapshot → health projector transmit set (coordinator parity). */
class EdgeLinkUnreachableProjectionTest {

    private val m03 = ModuleId("M03")
    private val channel = "CH-01"
    private val m04Key = EdgeKey(channel, "M04")

    private fun unreachablePeers(snapshot: Map<EdgeKey, EdgeLinkState>, channelId: String): Set<String> =
        snapshot
            .filter { it.key.channelId == channelId && it.value == EdgeLinkState.FAILED }
            .map { it.key.peerModuleId }
            .toSet()

    private fun fourMemberSession(): TalkbackSession {
        val s =
            TalkbackSession(
                id = "grp:CH-01",
                type = SessionType.GROUP,
                local = com.talkback.core.model.EndpointAddress(m03, com.talkback.core.model.EndpointId("E03")),
                channelId = channel,
            )
        s.groupMembers =
            listOf("M01", "M02", "M03", "M04").map {
                com.talkback.core.model.EndpointAddress(ModuleId(it), com.talkback.core.model.EndpointId("E01"))
            }
        s.memberModules.addAll(listOf("M01", "M02", "M03", "M04").map { ModuleId(it) })
        GroupMembershipSupport.syncMembershipFromGroupMembers(s)
        s.initiatorModuleId = ModuleId("M01")
        s.accepted = true
        return s
    }

    private fun project(
        session: TalkbackSession,
        connected: Set<String>,
        unreachable: Set<String>,
    ): GroupRuntimeHealth =
        GroupRuntimeHealthProjector.project(
            GroupRuntimeHealthInput(
                localModuleId = m03,
                session = session,
                membershipDigestAlignedWithAuthority = true,
                peerMediaConnected = connected,
                edgeUnreachablePeers = unreachable,
                iceStateForModule = { "CONNECTED" },
            )
        )

    @Test
    fun g06_connectedEdgeLinkSnapshot_peerIncludedInTransmit() {
        val ctrl = EdgeLinkController(clock = { 0L })
        ctrl.onFact(m04Key, EdgeFact.Desired(EdgeRole.OFFERER))
        ctrl.onFact(m04Key, EdgeFact.ReofferRequested(8L))
        ctrl.onFact(m04Key, EdgeFact.OfferSent(1L, "GM1", iceRestart = false))
        ctrl.onFact(m04Key, EdgeFact.AnswerApplied(1L))
        ctrl.onFact(m04Key, EdgeFact.IceState(1L, "CONNECTED"))
        assertEquals(EdgeLinkState.CONNECTED, ctrl.state(m04Key))
        val unreachable = unreachablePeers(ctrl.snapshot(), channel)
        assertTrue(unreachable.isEmpty())

        val health = project(fourMemberSession(), connected = setOf("M01", "M02", "M04"), unreachable)
        assertTrue(health.transmitRequiredPeers.contains("M04"))
        assertTrue(health.transmitReadyPeers.contains("M04"))
        assertTrue(health.transmitMissingPeers.isEmpty())
    }

    @Test
    fun g06_failedEdgeLinkSnapshot_excludesPeerFromTransmit() {
        val unreachable = unreachablePeers(mapOf(m04Key to EdgeLinkState.FAILED), channel)
        assertEquals(setOf("M04"), unreachable)

        val health =
            project(
                fourMemberSession(),
                connected = setOf("M01", "M02", "M04"),
                unreachable,
            )
        assertFalse(health.transmitRequiredPeers.contains("M04"))
        assertFalse(health.meshUnreachablePeers.isEmpty())
    }
}