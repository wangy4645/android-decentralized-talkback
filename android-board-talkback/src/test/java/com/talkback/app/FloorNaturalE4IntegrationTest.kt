package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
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
class FloorNaturalE4IntegrationTest {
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
        val peers = TestTalkbackNode.allPeers(m01 to 50201, m02 to 50202, m03 to 50203)
        nodeM01 = TestTalkbackNode(context, m01, 50201, hub, peers, heartbeatIntervalMs = 450L, cleanupIntervalMs = 650L)
        nodeM02 = TestTalkbackNode(context, m02, 50202, hub, peers, heartbeatIntervalMs = 450L, cleanupIntervalMs = 650L)
        nodeM03 = TestTalkbackNode(context, m03, 50203, hub, peers, heartbeatIntervalMs = 450L, cleanupIntervalMs = 650L)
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

    
    @Test fun e4Rejoin_secondPttCanCapture() {
        val channel = "REJOIN-PTT"
        nodeM01.runtime.configureChannelMembership(channel, listOf("M01", "M02", "M03"))
        val sessionId = ready(channel)
        assertTrue("actual control",waitForFloorControlObserved(nodeM03,sessionId,4000L));nodeM03.pressPtt(sessionId)
        assertTrue("first PTT", waitForCapturing(nodeM03, sessionId))
        nodeM03.releasePtt(sessionId)
        assertTrue(nodeM01.waitForLog { it.contains("FLOOR_RELEASE_DIAG") })
        val m03AdmissionBeforeDrop = nodeM03.runtime.testActiveAdmissionId(sessionId, "M03")
        nodeM03.runtime.testDropLocalGroupSession(sessionId)
        assertTrue(nodeM03.waitForLog { it.contains("TEST_DROP_LOCAL_GROUP_SESSION") })
        val mark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        nodeM01.runtime.testEvictGroupMemberAtomic(sessionId, "M03")
        nodeM03.refreshDiscovery()
        for (i in 1..25) {
            if (nodeM01.hasLog { it.contains("GROUP_E4_REJOIN_INVITE_ISSUED") }) break
            nodeM01.runtime.reconcileGroupMeshSync(channel)
            nodeM01.runtime.testRunE4RejoinAdmission(sessionId, "M03")
            Thread.sleep(80)
        }
        assertTrue("admission", nodeM01.waitForLog { it.contains("GROUP_E4_REJOIN_ADMISSION_COMMITTED") })
        assertTrue(
            "floor state reset",
            nodeM01.waitForLog { it.contains("FLOOR_REQUESTER_STATE_RESET") && it.contains("M03") }
        )
        assertTrue(
            "accepted",
            nodeM03.waitForLogSince(mark, timeoutMs = 12_000L) { it.contains("invite accepted") },
        )
        listOf(nodeM01, nodeM02, nodeM03).forEach { it.runtime.testForceGroupAnchorTopology(channel) }
        connectAnchorIce(channel)
        assertTrue(
            "mesh converged after E4",
            waitForRejoinMesh(channel, sessionId, m03AdmissionBeforeDrop, 12_000L),
        )
        assertNotNull(nodeM03.runtime.testActiveAdmissionId(sessionId, "M03"))
        assertTrue(
            "authority floor snapshot after E4",
            nodeM03.waitForLogSince(mark, timeoutMs = 12_000L) {
                it.contains("FLOOR_SNAPSHOT_APPLIED") ||
                    it.contains("HELLO_SNAPSHOT_APPLIED") ||
                    it.contains("HELLO_SNAPSHOT_SKIP_LOCAL_ACQUIRE")
            },
        )
        assertTrue("floor control observed", waitForFloorControlObserved(nodeM03, sessionId, 4_000L))
        assertTrue("actual control",waitForFloorControlObserved(nodeM03,sessionId,4000L));nodeM03.pressPtt(sessionId)
        assertTrue("second PTT after E4", waitForCapturing(nodeM03, sessionId, 12_000L))
    }

    
    fun helloBeforeMatchingGrant_stillCaptures() {
        val sessionId = ready("HELLO-EARLY")
        nodeM03.runtime.simulateRemoteIceState("M01", "CONNECTED")
        nodeM03.runtime.simulateRemoteIceState("M02", "CONNECTED")
        val grants = java.util.concurrent.LinkedBlockingQueue<() -> Unit>()
        hub.intercept = { target, msg, from ->
            if (target.port == 50203 && msg.type.name == "FLOOR_GRANTED") {
                grants.add { hub.deliver(target, msg, from) }
                true
            } else {
                false
            }
        }
        assertTrue("actual control",waitForFloorControlObserved(nodeM03,sessionId,4000L));nodeM03.pressPtt(sessionId)
        assertTrue(
            "HELLO pending",
            nodeM03.waitForLog { it.contains("HELLO_SNAPSHOT_SKIP_LOCAL_ACQUIRE") }
        )
        assertFalse(nodeM03.runtime.testIsSessionCapturing(sessionId))
        hub.intercept = null
        val deliverGrant = requireNotNull(
            grants.poll(3, java.util.concurrent.TimeUnit.SECONDS)
        )
        deliverGrant()
        assertTrue("post grant capture", waitForCapturing(nodeM03, sessionId))
    }

    
    fun grantFromNonAuthority_isIgnored() {
        val sessionId = ready("STALE-AUTHORITY")
        hub.intercept = { _, msg, _ -> msg.type.name == "FLOOR_REQUEST" }
        Thread.sleep(100L)
        assertTrue("actual control",waitForFloorControlObserved(nodeM03,sessionId,4000L));nodeM03.pressPtt(sessionId)
        val requestVersion = requireNotNull(nodeM03.runtime.testFloorRequestVersion(sessionId))
        nodeM03.runtime.testInjectFloorGranted(
            sessionId = sessionId,
            authority = nodeM02.localEndpoint,
            grantee = nodeM03.localEndpoint,
            floorVersion = 1L,
            floorEpoch = 0L,
            requestVersion = requestVersion
        )
        Thread.sleep(200L)
        assertFalse("non-authority granted", nodeM03.runtime.testIsSessionCapturing(sessionId))
        assertTrue(nodeM03.hasLog { it.contains("GRANT_DROP") && it.contains("NOT_AUTHORITY") })
    }

    private fun ready(channel: String): String {
        setupGroup(channel)
        connectAnchorIce(channel)
        return nodeM01.runtime.activeSessionIds().single()
    }

    private fun setupGroup(channelId: String) {
        val sessionId = requireNotNull(
            nodeM01.runtime.groupCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01"))
                ),
                channelId
            )
        )
        assertTrue(nodeM02.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        Thread.sleep(500L)
        assertNotNull(sessionId)
        listOf(nodeM01, nodeM02, nodeM03).forEach {
            it.runtime.testForceGroupAnchorTopology(channelId)
        }
        assertTrue(waitForFloorAdmission(nodeM01, sessionId, channelId))
        assertTrue(waitForFloorAdmission(nodeM02, sessionId, channelId))
        assertTrue(waitForFloorAdmission(nodeM03, sessionId, channelId))
    }

    private fun waitForFloorAdmission(
        node: TestTalkbackNode,
        sessionId: String,
        channelId: String,
    ): Boolean {
        val deadline = System.currentTimeMillis() + 12_000L
        val peers = listOf(nodeM01, nodeM02, nodeM03)
        while (System.currentTimeMillis() < deadline) {
            peers.forEach { it.runtime.reconcileGroupMeshSync(channelId) }
            if (node.runtime.testLocalFloorAdmissionState(sessionId) ==
                com.talkback.core.session.LocalFloorAdmissionState.ACTIVE
            ) {
                return true
            }
            Thread.sleep(80)
        }
        return false
    }

    private fun connectAnchorIce(channelId: String) {
        nodeM02.runtime.simulateRemoteIceState("M01","CONNECTED"); nodeM03.runtime.simulateRemoteIceState("M01","CONNECTED"); nodeM01.runtime.simulateRemoteIceState("M02","CONNECTED"); nodeM01.runtime.simulateRemoteIceState("M03","CONNECTED"); Thread.sleep(200L)
    }

    private fun waitForRejoinMesh(
        channel: String,
        sessionId: String,
        previousAdmissionId: String?,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            listOf(nodeM01, nodeM02, nodeM03).forEach { it.runtime.reconcileGroupMeshSync(channel) }
            val admissionId = nodeM03.runtime.testActiveAdmissionId(sessionId, "M03")
            val admissionReady =
                admissionId != null &&
                    (previousAdmissionId == null || admissionId != previousAdmissionId) &&
                    nodeM03.runtime.testLocalFloorAdmissionState(sessionId) ==
                    com.talkback.core.session.LocalFloorAdmissionState.ACTIVE
            if (admissionReady &&
                nodeM03.runtime.testGroupFloorControlObserved(sessionId)
            ) {
                return true
            }
            Thread.sleep(80)
        }
        return false
    }

    private fun waitForFloorControlObserved(
        node: TestTalkbackNode,
        sessionId: String,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (node.runtime.testGroupFloorControlObserved(sessionId)) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun waitForCapturing(
        node: TestTalkbackNode,
        sessionId: String,
        timeoutMs: Long = 8_000L,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (node.runtime.testIsSessionCapturing(sessionId)) return true
            Thread.sleep(50)
        }
        return false
    }

    companion object {
        private const val ANCHOR_ID = "M01"
    }
}
