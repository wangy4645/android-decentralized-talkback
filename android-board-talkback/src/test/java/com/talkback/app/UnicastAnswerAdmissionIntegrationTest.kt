package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.PttState
import com.talkback.core.session.UnicastCallPhase
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class UnicastAnswerAdmissionIntegrationTest {
    private val m01 = ModuleId("M01")
    private val m02 = ModuleId("M02")
    private val m03 = ModuleId("M03")
    private val hub = InMemorySignalingHub()
    private lateinit var nodeM01: TestTalkbackNode
    private lateinit var nodeM02: TestTalkbackNode
    private lateinit var nodeM03: TestTalkbackNode

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val peers = TestTalkbackNode.allPeers(m01 to 50131, m02 to 50132, m03 to 50133)
        nodeM01 = TestTalkbackNode(context, m01, 50131, hub, peers, autoAcceptIncoming = false)
        nodeM02 = TestTalkbackNode(context, m02, 50132, hub, peers, autoAcceptIncoming = false)
        nodeM03 = TestTalkbackNode(context, m03, 50133, hub, peers, autoAcceptIncoming = true)
        nodeM01.start()
        nodeM02.start()
        nodeM03.start()
    }

    @After
    fun tearDown() {
        nodeM01.stop()
        nodeM02.stop()
        nodeM03.stop()
    }

    @Test
    fun u01_matchingUnicastLineageAdmitsAnswer() {
        val sessionId = nodeM01.runtime.call(nodeM01.localEndpoint, nodeM02.localEndpoint)
        assertNotNull(sessionId)
        assertEquals("UC:$sessionId", nodeM01.runtime.testUnicastOfferLineageId(sessionId))
        assertTrue(nodeM02.waitForLog { it.contains("Incoming call") })
        nodeM02.runtime.acceptCall(sessionId)
        assertTrue(nodeM01.waitForLog { it.contains("Call accepted (remote)") })
        assertTrue(nodeM01.runtime.testSessionAccepted(sessionId))
        assertTrue(nodeM01.runtime.testIsSessionCapturing(sessionId))
    }

    @Test
    fun u04_staleSessionAnswerAfterRedialIsDropped() {
        val firstId = nodeM01.runtime.call(nodeM01.localEndpoint, nodeM02.localEndpoint)
        assertTrue(nodeM02.waitForLog { it.contains("Incoming call") })
        nodeM01.runtime.hangup(firstId)
        waitUntilGone(nodeM01, firstId)

        val secondId = nodeM01.runtime.call(nodeM01.localEndpoint, nodeM02.localEndpoint)
        assertTrue(secondId != firstId)
        nodeM01.runtime.testDeliverCallAccept(
            from = nodeM02.localEndpoint,
            to = nodeM01.localEndpoint,
            sessionId = firstId,
            payload = "v=0",
        )
        assertFalse(nodeM01.runtime.testSessionAccepted(secondId))
        assertTrue(nodeM01.hasLog { it.contains("Drop CALL_ACCEPT: unknown session $firstId") })
    }

    @Test
    fun u05_wrongEndpointAnswerIsDropped() {
        val sessionId = nodeM01.runtime.call(nodeM01.localEndpoint, nodeM02.localEndpoint)
        assertTrue(nodeM02.waitForLog { it.contains("Incoming call") })
        nodeM01.runtime.testDeliverCallAccept(
            from = EndpointAddress(m03, EndpointId("E01")),
            to = nodeM01.localEndpoint,
            sessionId = sessionId,
            payload = "v=0",
        )
        assertFalse(nodeM01.runtime.testSessionAccepted(sessionId))
        assertTrue(nodeM01.hasLog { it.contains("Drop CALL_ACCEPT: from mismatch") })
    }

    @Test
    fun u06_duplicateAcceptIsIdempotent() {
        val sessionId = nodeM01.runtime.call(nodeM01.localEndpoint, nodeM03.localEndpoint)
        assertTrue(nodeM01.waitForLog { it.contains("Call accepted (remote)") })
        assertTrue(nodeM01.runtime.testIsSessionCapturing(sessionId))
        val acceptedLogs = synchronized(nodeM01.logs) {
            nodeM01.logs.count { it.contains("Call accepted (remote)") }
        }
        nodeM01.runtime.testDeliverCallAccept(
            from = nodeM03.localEndpoint,
            to = nodeM01.localEndpoint,
            sessionId = sessionId,
            payload = "v=0",
        )
        assertTrue(nodeM01.runtime.testSessionAccepted(sessionId))
        assertTrue(nodeM01.runtime.testIsSessionCapturing(sessionId))
        val after = synchronized(nodeM01.logs) {
            nodeM01.logs.count { it.contains("Call accepted (remote)") }
        }
        assertEquals(acceptedLogs, after)
        assertTrue(nodeM01.hasLog { it.contains("Ignore duplicate CALL_ACCEPT") })
    }

    @Test
    fun u07_rejectedSrdDoesNotCommitAccepted() {
        val sessionId = nodeM01.runtime.call(nodeM01.localEndpoint, nodeM02.localEndpoint)
        assertTrue(nodeM02.waitForLog { it.contains("Incoming call") })
        assertTrue(nodeM01.runtime.testClearUnicastOutstandingOfferLineage(sessionId))
        nodeM02.runtime.acceptCall(sessionId)
        assertTrue(nodeM01.waitForLog { it.contains("Drop CALL_ACCEPT: answer not applied") || it.contains("CALL_ACCEPT SRD failed") })
        assertFalse(nodeM01.runtime.testSessionAccepted(sessionId))
        assertFalse(nodeM01.runtime.testIsSessionCapturing(sessionId))
        assertEquals(
            UnicastCallPhase.CONNECTING,
            nodeM01.runtime.sessionSnapshots().first { it.sessionId == sessionId }.callPhase,
        )
    }

    @Test
    fun u08_unicastHangupRestoresGroupPtt() {
        nodeM01.stop()
        nodeM02.stop()
        nodeM03.stop()
        val context = RuntimeEnvironment.getApplication()
        val peers = TestTalkbackNode.allPeers(m01 to 50141, m02 to 50142, m03 to 50143)
        nodeM01 = TestTalkbackNode(context, m01, 50141, hub, peers)
        nodeM02 = TestTalkbackNode(context, m02, 50142, hub, peers)
        nodeM03 = TestTalkbackNode(context, m03, 50143, hub, peers)
        nodeM01.start()
        nodeM02.start()
        nodeM03.start()

        val channelId = "UNICAST-ADMIT-CH"
        val roomId = nodeM01.runtime.groupCall(
            nodeM01.localEndpoint,
            listOf(nodeM02.localEndpoint, nodeM03.localEndpoint),
            channelId,
        )
        assertNotNull(roomId)
        assertTrue(nodeM02.waitForLog { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog { it.contains("invite accepted") })
        connectGroupAnchorIce(nodeM01, nodeM02, nodeM03, channelId)
        Thread.sleep(300L)

        val unicastId = nodeM01.runtime.call(nodeM01.localEndpoint, nodeM02.localEndpoint)
        assertTrue(nodeM01.waitForLog { it.contains("Suspending GROUP session for unicast") })
        assertTrue(nodeM02.waitForLog { it.contains("Call accepted") })
        nodeM01.runtime.simulateUnicastIceState(unicastId, "CONNECTED")
        nodeM02.runtime.simulateUnicastIceState(unicastId, "CONNECTED")
        nodeM01.runtime.hangup(unicastId)
        assertTrue(nodeM01.waitForLog(timeoutMs = 8_000L) { it.contains("Resuming GROUP session after unicast") })

        nodeM01.runtime.simulateRemoteIceState("M02", "CONNECTED")
        nodeM01.runtime.simulateRemoteIceState("M03", "CONNECTED")
        val pttState = nodeM01.runtime.pressPtt(roomId!!)
        assertTrue(
            "pttState=$pttState",
            pttState == PttState.REQUEST_FLOOR || pttState == PttState.TALK,
        )
        nodeM01.releasePtt(roomId)
    }

    private fun waitUntilGone(node: TestTalkbackNode, sessionId: String) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (node.runtime.sessionSnapshots().none { it.sessionId == sessionId }) return
            Thread.sleep(50L)
        }
        assertTrue(node.runtime.sessionSnapshots().none { it.sessionId == sessionId })
    }
}
