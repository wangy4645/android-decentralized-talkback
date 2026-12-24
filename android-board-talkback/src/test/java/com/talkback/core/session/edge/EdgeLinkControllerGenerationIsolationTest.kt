package com.talkback.core.session.edge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F1.3.4-A generation isolation and reoffer deadlines: remote GROUP_REOFFER_REQUEST generation must not pollute local EdgeLink generation.
 */
class EdgeLinkControllerGenerationIsolationTest {
    private var now = 1_000_000L
    private val transitions = mutableListOf<EdgeTransition>()
    private val config = EdgeLinkConfig()
    private val m04 = EdgeKey("CH-01", "M04")

    private fun controller(): EdgeLinkController =
        EdgeLinkController(config, { now }, { transitions += it })

    private fun advance(c: EdgeLinkController, ms: Long): List<EdgeAction> {
        now += ms
        return c.tick(now)
    }

    private fun establishConnectedAfterRemoteReoffer(
        c: EdgeLinkController,
        remoteHint: Long?,
        localOfferGen: Long = 1L,
    ) {
        c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER))
        c.onFact(m04, EdgeFact.ReofferRequested(remoteHint))
        c.onFact(m04, EdgeFact.OfferSent(localOfferGen, "GM1", iceRestart = false))
        c.onFact(m04, EdgeFact.AnswerApplied(localOfferGen))
        c.onFact(m04, EdgeFact.IceState(localOfferGen, "CONNECTED"))
    }

  /** G01: remote gen=8, local gen=1 → CONNECTED, no spurious timeouts. */
    @Test
    fun g01_remoteGen8_localGen1_staysConnectedWithoutFalseEscalation() {
        val c = controller()
        establishConnectedAfterRemoteReoffer(c, remoteHint = 8L, localOfferGen = 1L)
        assertEquals(1L, c.generation(m04))
        assertEquals(EdgeLinkState.CONNECTED, c.state(m04))

        var extraActions = 0
        repeat(35) {
            extraActions += c.onFact(m04, EdgeFact.PeerReachability(reachable = true)).size
            extraActions += c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER)).size
            extraActions += c.onFact(m04, EdgeFact.IceState(1L, "CONNECTED")).size
            extraActions += advance(c, 1_000L).size
        }
        assertEquals(0, extraActions)
        assertEquals(EdgeLinkState.CONNECTED, c.state(m04))
        assertTrue(transitions.none { it.cause.contains("REBUILD_TIMEOUT") || it.to == EdgeLinkState.FAILED })
    }

  /** G02: remote gen=1, local gen=8 → reoffer still handled on local generation. */
    @Test
    fun g02_remoteGen1_localGen8_reofferWhileOfferSent_retransmitsOnLocalGen() {
        val c = controller()
        c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER))
        c.onFact(m04, EdgeFact.RebuildCompleted(8L))
        c.onFact(m04, EdgeFact.OfferSent(8L, "L8", iceRestart = false))
        assertEquals(8L, c.generation(m04))
        val actions = c.onFact(m04, EdgeFact.ReofferRequested(remoteGenerationHint = 1L))
        assertEquals(
            EdgeAction.SendOffer(m04, 8L, iceRestart = false, retransmitOfLineage = "L8"),
            actions.single(),
        )
    }

  /** G03: before any local offer, inbound reoffer with remote gen must not seed local generation. */
    @Test
    fun g03_remoteReofferBeforeLocalPc_generationStillUnknownUntilOfferSent() {
        val c = controller()
        c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER))
        c.onFact(m04, EdgeFact.ReofferRequested(remoteGenerationHint = 8L))
        assertEquals(EdgeLinkController.UNKNOWN_GENERATION, c.generation(m04))
        c.onFact(m04, EdgeFact.OfferSent(1L, "GM1", iceRestart = false))
        assertEquals(1L, c.generation(m04))
    }

  /** G04: stale callbacks on torn-down PC still ignored after local generation advances (regression). */
    @Test
    fun g04_staleIceOnOldGeneration_ignoredAfterRebuild() {
        val c = controller()
        c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER))
        c.onFact(m04, EdgeFact.OfferSent(1L, "L1", iceRestart = false))
        c.onFact(m04, EdgeFact.AnswerApplied(1L))
        c.onFact(m04, EdgeFact.RestartCapability(1L, legal = false))
        advance(c, config.iceCheckingTimeoutMs)
        c.onFact(m04, EdgeFact.RebuildCompleted(2L))
        c.onFact(m04, EdgeFact.OfferSent(2L, "L2", iceRestart = false))
        c.onFact(m04, EdgeFact.IceState(1L, "CONNECTED"))
        assertEquals(EdgeLinkState.OFFER_SENT, c.state(m04))
    }

  /** G05: healthy CONNECTED edge stable for 60s when remote hint was high. */
    @Test
    fun g05_connectedStableSixtySeconds_noFalseRebuild() {
        val c = controller()
        establishConnectedAfterRemoteReoffer(c, remoteHint = 8L)
        repeat(60) { advance(c, 1_000L) }
        assertEquals(EdgeLinkState.CONNECTED, c.state(m04))
        assertTrue(transitions.none { it.to == EdgeLinkState.REBUILDING || it.to == EdgeLinkState.FAILED })
    }

    /** G07: periodic inbound reoffer must not postpone ANSWER escalation budget. */
    @Test
    fun g07_reofferEveryTwoSeconds_stillEscalatesPastOfferSent() {
        val c = controller()
        c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER))
        c.onFact(m04, EdgeFact.RebuildCompleted(8L))
        c.onFact(m04, EdgeFact.OfferSent(8L, "L8", iceRestart = false))
        assertEquals(EdgeLinkState.OFFER_SENT, c.state(m04))
        repeat(8) {
            now += 2_000L
            c.onFact(m04, EdgeFact.ReofferRequested(remoteGenerationHint = 1L))
            advance(c, 0)
        }
        assertTrue(transitions.any { it.cause == "ANSWER_TIMEOUT" && it.to == EdgeLinkState.RESTARTING })
        assertEquals(8L, c.generation(m04))
    }

    @Test
    fun unknownWireGeneration_retransmitsExistingLineageWithoutChangingLocalGeneration() {
        val c = controller()
        c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER))
        c.onFact(m04, EdgeFact.OfferSent(2L, "L2", iceRestart = false))
        val actions = c.onFact(m04, EdgeFact.ReofferRequested(EdgeLinkController.UNKNOWN_GENERATION))
        assertEquals(EdgeAction.SendOffer(m04, 2L, false, "L2"), actions.single())
        assertEquals(2L, c.generation(m04))
    }

    /** G08: Desired + reoffer before OfferSent fact must not double-send the first offer. */
    @Test
    fun g08_desiredThenReofferBeforeOfferSentFact_onlyOneSendOffer() {
        val c = controller()
        val fromDesired = c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER))
        val fromReoffer = c.onFact(m04, EdgeFact.ReofferRequested(remoteGenerationHint = 8L))
        val sends = (fromDesired + fromReoffer).filterIsInstance<EdgeAction.SendOffer>()
        assertEquals(1, sends.size)
    }

    /** G09: null remote hint on OFFER_SENT does not reset ANSWER deadline or generation. */
    @Test
    fun g09_nullHintReoffer_preservesGenerationAndEscalationSchedule() {
        val c = controller()
        c.onFact(m04, EdgeFact.Desired(EdgeRole.OFFERER))
        c.onFact(m04, EdgeFact.OfferSent(8L, "L8", iceRestart = false))
        val genBefore = c.generation(m04)
        now += 2_000L
        assertTrue(c.onFact(m04, EdgeFact.ReofferRequested(remoteGenerationHint = null)).isEmpty())
        now += 1_000L
        val timeout = advance(c, 0)
        assertEquals(genBefore, c.generation(m04))
        assertEquals(EdgeAction.SendOffer(m04, 8L, false, "L8"), timeout.single())
        assertEquals("ANSWER_TIMEOUT_RETRANSMIT", transitions.last().cause)
    }
}