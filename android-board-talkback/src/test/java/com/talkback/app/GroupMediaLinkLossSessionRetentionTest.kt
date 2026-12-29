package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.PttState
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.model.SignalType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupMediaLinkLossSessionRetentionTest {
    private val m01 = ModuleId("M01")
    private val m02 = ModuleId("M02")
    private val m03 = ModuleId("M03")
    private val m04 = ModuleId("M04")
    private val hub = InMemorySignalingHub()
    private lateinit var nodeM01: TestTalkbackNode
    private lateinit var nodeM02: TestTalkbackNode
    private lateinit var nodeM03: TestTalkbackNode
    private lateinit var nodeM04: TestTalkbackNode

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val peers = TestTalkbackNode.allPeers(
            m01 to 50001,
            m02 to 50002,
            m03 to 50003,
            m04 to 50004
        )
        nodeM01 = TestTalkbackNode(context, m01, 50001, hub, peers)
        nodeM02 = TestTalkbackNode(context, m02, 50002, hub, peers)
        nodeM03 = TestTalkbackNode(context, m03, 50003, hub, peers)
        nodeM04 = TestTalkbackNode(context, m04, 50004, hub, peers)
        listOf(nodeM01, nodeM02, nodeM03, nodeM04).forEach { it.start() }
    }

    @After
    fun tearDown() {
        listOf(nodeM04, nodeM03, nodeM02, nodeM01).forEach { it.stop() }
    }

    @Test
    fun fourMember_sequentialEdgeLoss_retainsSession() {
        val channelId = "CH-RET-4"
        val sessionId = bootstrapFourMemberGroup(channelId)
        connectGroupIce(nodeM02, listOf("M01", "M03", "M04"))

        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }
        nodeM02.runtime.simulateRemoteIceState("M01", "DISCONNECTED")
        Thread.sleep(200L)
        nodeM02.runtime.simulateRemoteIceState("M04", "DISCONNECTED")
        Thread.sleep(200L)
        nodeM02.runtime.simulateRemoteIceState("M03", "DISCONNECTED")
        Thread.sleep(300L)

        assertSessionRetained(nodeM02, sessionId, logMark)
        assertCanonicalRosterContains(nodeM02, sessionId, "M01", "M02", "M03", "M04")
    }

    /** W05: sequential edge loss must not bump roster epoch while session stays up. */
    @Test
    fun w05_sequentialEdgeLoss_preservesRosterEpoch() {
        val channelId = "CH-RET-EPOCH"
        val sessionId = bootstrapFourMemberGroup(channelId)
        connectGroupIce(nodeM02, listOf("M01", "M03", "M04"))
        val epochBefore = nodeM02.runtime.testRosterEpoch(sessionId)
        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }

        nodeM02.runtime.simulateRemoteIceState("M01", "DISCONNECTED")
        Thread.sleep(200L)
        nodeM02.runtime.simulateRemoteIceState("M04", "DISCONNECTED")
        Thread.sleep(200L)
        nodeM02.runtime.simulateRemoteIceState("M03", "DISCONNECTED")
        Thread.sleep(300L)

        assertSessionRetained(nodeM02, sessionId, logMark)
        assertEquals(epochBefore, nodeM02.runtime.testRosterEpoch(sessionId))
    }

    @Test
    fun twoMember_remoteEdgeLoss_retainsSession() {
        val channelId = "CH-RET-2"
        val sessionId = requireNotNull(
            nodeM01.runtime.groupCall(
                nodeM01.localEndpoint,
                listOf(EndpointAddress(m02, EndpointId("E01"))),
                channelId
            )
        ) { "groupCall blocked" }
        assertTrue(nodeM02.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        Thread.sleep(2_000L)
        connectGroupIce(nodeM01, listOf("M02"))
        connectGroupIce(nodeM02, listOf("M01"))

        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        nodeM01.runtime.simulateRemoteIceState("M02", "DISCONNECTED")
        Thread.sleep(300L)

        assertSessionRetained(nodeM01, sessionId, logMark)
        assertCanonicalRosterContains(nodeM01, sessionId, "M01", "M02")
    }

    @Test
    fun mediaMapShrink_secondEdgeLoss_retainsSession() {
        val channelId = "CH-RET-SHRINK"
        val sessionId = bootstrapFourMemberGroup(channelId)
        connectGroupIce(nodeM02, listOf("M01", "M03", "M04"))

        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }
        nodeM02.runtime.simulateRemoteIceState("M01", "DISCONNECTED")
        Thread.sleep(200L)
        assertTrue(
            nodeM02.waitForLogSince(logMark) {
                it.contains("Group media link lost for M01, marking SUSPECT")
            }
        )
        nodeM02.runtime.simulateRemoteIceState("M04", "DISCONNECTED")
        Thread.sleep(200L)
        nodeM02.runtime.simulateRemoteIceState("M03", "DISCONNECTED")
        Thread.sleep(300L)

        assertSessionRetained(nodeM02, sessionId, logMark)
        assertFalse(
            logsSince(nodeM02, logMark).any { it.contains("Media link lost for M03, tearing down session") }
        )
    }

    @Test
    fun unrelatedHealthyEdgeRemains_afterPeerLoss() {
        val channelId = "CH-RET-HEALTHY"
        listOf(nodeM01, nodeM02, nodeM03).forEach {
            it.runtime.configureChannelMembership(channelId, listOf("M01", "M02", "M03"))
        }
        val sessionId = requireNotNull(
            nodeM01.runtime.groupCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01"))
                ),
                channelId
            )
        ) { "groupCall blocked" }
        assertTrue(nodeM02.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        Thread.sleep(2_000L)
        connectGroupIce(nodeM01, listOf("M02", "M03"))

        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        nodeM01.runtime.simulateRemoteIceState("M02", "DISCONNECTED")
        Thread.sleep(300L)

        assertSessionRetained(nodeM01, sessionId, logMark)
        val logs = logsSince(nodeM01, logMark)
        assertFalse(logs.any { it.contains("Group media link lost for M03") })
        assertFalse(logs.any { it.contains("PC_CLOSE_ENTER module=M03") })
        if (nodeM01.runtime.testHasGroupEngine("M03")) {
            nodeM01.runtime.simulateRemoteIceState("M03", "CONNECTED")
        }
        assertTrue(
            waitFor(5_000L) {
                nodeM01.runtime.testGroupMemberModuleIds(sessionId).containsAll(listOf("M01", "M02", "M03"))
            },
        )
    }

    private fun bootstrapFourMemberGroup(channelId: String): String {
        val sessionId = requireNotNull(
            nodeM01.runtime.groupCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                    EndpointAddress(m04, EndpointId("E01"))
                ),
                channelId
            )
        ) { "groupCall blocked" }
        assertTrue(nodeM02.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        assertTrue(nodeM04.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        Thread.sleep(2_000L)
        stabilizeMesh(channelId)
        return sessionId
    }

    private fun connectGroupIce(node: TestTalkbackNode, remoteModuleIds: List<String>) {
        remoteModuleIds
            .filter { it != node.moduleId.value }
            .forEach { node.runtime.simulateRemoteIceState(it, "CONNECTED") }
        Thread.sleep(200L)
    }

    private fun assertSessionRetained(node: TestTalkbackNode, sessionId: String, logMark: Int) {
        assertEquals(listOf(sessionId), node.runtime.activeSessionIds())
        val logs = logsSince(node, logMark)
        assertFalse(logs.any { it.contains("tearing down session") })
        assertFalse(logs.any { it.contains("] Hangup") })
        assertTrue(logs.any { it.contains("Group media link lost for") && it.contains("marking SUSPECT") })
    }

    private fun assertCanonicalRosterContains(
        node: TestTalkbackNode,
        sessionId: String,
        vararg moduleIds: String
    ) {
        val members = node.runtime.testGroupMemberModuleIds(sessionId).toSet()
        moduleIds.forEach { assertTrue("$sessionId roster missing $it: $members", members.contains(it)) }
    }

    private fun logsSince(node: TestTalkbackNode, mark: Int): List<String> =
        synchronized(node.logs) { node.logs.drop(mark) }

    @Test
    fun w04b_allIceLostDuringTalk_abortsCaptureUntilRepress() {
        val channelId = "CH-W04B"
        configureChannel(channelId)
        val sessionId = bootstrapFourMemberGroup(channelId)
        assertTrue(waitForAdmission(channelId, sessionId))
        assertTrue(
            waitFor(8_000L) { nodeM01.runtime.testGroupFloorControlObserved(sessionId) }
        )
        nodeM01.pressPtt(sessionId)
        assertTrue(
            waitFor(6_000L) {
                nodeM01.runtime.testIsSessionCapturing(sessionId) &&
                    pttState(nodeM01, sessionId) == PttState.TALK
            }
        )
        nodeM01.runtime.simulateRemoteIceState("M02", "DISCONNECTED")
        nodeM01.runtime.simulateRemoteIceState("M03", "DISCONNECTED")
        nodeM01.runtime.simulateRemoteIceState("M04", "DISCONNECTED")
        Thread.sleep(500L)
        assertFalse(nodeM01.runtime.testIsSessionCapturing(sessionId))
        assertTrue(nodeM01.waitForLog { it.contains("GROUP_UPLINK_LOST_ABORT_TALK") })
        assertFalse(nodeM01.runtime.testIsSessionCapturing(sessionId))
        assertTrue(reconnectGroupMedia(channelId, sessionId))
        nodeM01.releasePtt(sessionId)
        Thread.sleep(300L)
        nodeM01.pressPtt(sessionId)
        assertTrue(waitFor(6_000L) { nodeM01.runtime.testIsSessionCapturing(sessionId) })
        nodeM01.releasePtt(sessionId)
    }

    @Test
    fun w04c_allIceLostDuringFloorRequest_clearsPendingRequest() {
        val channelId = "CH-W04C"
        configureChannel(channelId)
        val sessionId = bootstrapFourMemberGroup(channelId)
        assertTrue(waitForAdmission(channelId, sessionId))
        assertTrue(waitForMediaAndFloor(channelId, sessionId))
        assertTrue(waitFor(8_000L) {
            nodeM03.runtime.testGroupFloorControlObserved(sessionId) &&
                floorOwnerKey(nodeM03, sessionId) == null
        })
        val intercepted = java.util.concurrent.atomic.AtomicBoolean(false)
        hub.intercept = { target, msg, _ ->
            val hold = target.port == nodeM01.port &&
                msg.type == SignalType.FLOOR_REQUEST &&
                msg.sessionId == sessionId &&
                msg.from.moduleId.value == "M03"
            if (hold) intercepted.set(true)
            hold
        }
        try {
            nodeM03.pressPtt(sessionId)
            assertTrue(waitFor(6_000L) {
                intercepted.get() &&
                    pttState(nodeM03, sessionId) == PttState.REQUEST_FLOOR &&
                    nodeM03.runtime.testPendingFloorRequestVersion(sessionId) != null
            })
            listOf("M01", "M02", "M04").forEach {
                nodeM03.runtime.simulateRemoteIceState(it, "DISCONNECTED")
            }
            assertTrue(nodeM03.waitForLog { it.contains("GROUP_UPLINK_LOST_ABORT_REQUEST") })
            assertFalse(nodeM03.runtime.testIsSessionCapturing(sessionId))
            assertEquals(null, nodeM03.runtime.testPendingFloorRequestVersion(sessionId))
            assertEquals(PttState.IDLE, pttState(nodeM03, sessionId))
        } finally {
            hub.intercept = null
        }
        nodeM03.releasePtt(sessionId)
    }

    /** W04d: one peer CHECKING and another lost must not abort talk while a healthy uplink remains. */
    @Test
    fun w04d_oneCheckingOneLost_keepsTalkWhileHealthyUplinkRemains() {
        val channelId = "CH-W04D"
        configureChannel(channelId)
        val sessionId = bootstrapFourMemberGroup(channelId)
        assertTrue(waitForAdmission(channelId, sessionId))
        assertTrue(waitForMediaAndFloor(channelId, sessionId))
        nodeM01.pressPtt(sessionId)
        assertTrue(
            waitFor(6_000L) {
                nodeM01.runtime.testIsSessionCapturing(sessionId) &&
                    pttState(nodeM01, sessionId) == PttState.TALK
            },
        )
        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        nodeM01.runtime.simulateRemoteIceState("M04", "CHECKING")
        Thread.sleep(200L)
        nodeM01.runtime.simulateRemoteIceState("M03", "DISCONNECTED")
        Thread.sleep(500L)
        assertTrue(nodeM01.runtime.testIsSessionCapturing(sessionId))
        assertEquals(PttState.TALK, pttState(nodeM01, sessionId))
        val logs = logsSince(nodeM01, logMark)
        assertFalse(logs.any { it.contains("GROUP_UPLINK_LOST_ABORT_TALK") })
        assertTrue(nodeM01.runtime.testHasGroupEngine("M02"))
        assertEquals("CONNECTED", nodeM01.runtime.qosSnapshotForModule("M02")?.iceState)
        nodeM01.releasePtt(sessionId)
    }

    @Test
    fun w05b_afterReconnect_holdPttDoesNotAutoCapture() {
        val channelId = "CH-W05B"
        configureChannel(channelId)
        val sessionId = bootstrapFourMemberGroup(channelId)
        assertTrue(waitForAdmission(channelId, sessionId))
        val admissionBefore = requireNotNull(nodeM01.runtime.testLocalAdmissionId(sessionId))
        val epochBefore = nodeM01.runtime.testRosterEpoch(sessionId)
        assertTrue(
            waitFor(8_000L) { nodeM01.runtime.testGroupFloorControlObserved(sessionId) }
        )
        nodeM01.pressPtt(sessionId)
        assertTrue(waitFor(6_000L) { nodeM01.runtime.testIsSessionCapturing(sessionId) })
        nodeM01.runtime.simulateRemoteIceState("M02", "DISCONNECTED")
        nodeM01.runtime.simulateRemoteIceState("M03", "DISCONNECTED")
        nodeM01.runtime.simulateRemoteIceState("M04", "DISCONNECTED")
        Thread.sleep(500L)
        assertEquals(sessionId, nodeM01.runtime.activeSessionIds().single())
        assertEquals(epochBefore, nodeM01.runtime.testRosterEpoch(sessionId))
        assertEquals(admissionBefore, nodeM01.runtime.testLocalAdmissionId(sessionId))
        assertFalse(nodeM01.runtime.testIsSessionCapturing(sessionId))
        assertTrue(reconnectGroupMedia(channelId, sessionId))
        assertEquals(epochBefore, nodeM01.runtime.testRosterEpoch(sessionId))
        assertEquals(admissionBefore, nodeM01.runtime.testLocalAdmissionId(sessionId))
        assertFalse(nodeM01.runtime.testIsSessionCapturing(sessionId))
        nodeM01.releasePtt(sessionId)
        Thread.sleep(200L)
        nodeM01.pressPtt(sessionId)
        assertTrue(waitFor(6_000L) { nodeM01.runtime.testIsSessionCapturing(sessionId) })
        nodeM01.releasePtt(sessionId)
    }

    private fun configureChannel(channelId: String) {
        listOf(nodeM01, nodeM02, nodeM03, nodeM04).forEach {
            it.runtime.configureChannelMembership(channelId, listOf("M01", "M02", "M03", "M04"))
        }
    }

    private fun pttState(node: TestTalkbackNode, sessionId: String): PttState? =
        node.runtime.sessionSnapshots().firstOrNull { it.sessionId == sessionId }?.localPttState

    private fun reconnectGroupMedia(channelId: String, sessionId: String): Boolean {
        val expected = listOf("M02", "M03", "M04")
        val runtime = nodeM01.runtime
        return waitFor(40_000L) {
            stabilizeMesh(channelId)
            expected.all { peer ->
                runtime.testHasGroupEngine(peer) &&
                    runtime.qosSnapshotForModule(peer)?.iceState == "CONNECTED"
            } && runtime.isChannelMediaReady(channelId) && allAdmissionActive(sessionId)
        }
    }

    private fun waitForMediaAndFloor(channelId: String, sessionId: String): Boolean =
        reconnectGroupMedia(channelId, sessionId) && nodeM01.runtime.testGroupFloorControlObserved(sessionId)

    private fun floorOwnerKey(node: TestTalkbackNode, sessionId: String): String? =
        node.runtime.sessionSnapshots().firstOrNull { it.sessionId == sessionId }?.protocolFloorOwnerKey

    private fun allAdmissionActive(sessionId: String): Boolean =
        listOf(nodeM01, nodeM02, nodeM03, nodeM04).all {
            it.runtime.testLocalFloorAdmissionState(sessionId) == LocalFloorAdmissionState.ACTIVE
        }

    private fun stabilizeMesh(channelId: String) {
        listOf(nodeM01, nodeM02, nodeM03, nodeM04).forEach { node ->
            node.refreshDiscovery()
            node.runtime.reconcileGroupMeshSync(channelId)
            listOf(nodeM01, nodeM02, nodeM03, nodeM04)
                .filter { it != node }
                .filter { peer -> node.runtime.testHasGroupEngine(peer.moduleId.value) }
                .forEach { peer -> node.runtime.simulateRemoteIceState(peer.moduleId.value, "CONNECTED") }
            node.runtime.testRebroadcastHello()
        }
        Thread.sleep(300L)
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50L)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    private fun waitForAdmission(channelId: String, sessionId: String): Boolean =
        waitFor(20_000L) {
            stabilizeMesh(channelId)
            allAdmissionActive(sessionId)
        }
}
