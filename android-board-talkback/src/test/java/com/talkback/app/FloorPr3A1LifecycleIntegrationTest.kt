package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalType
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorPr3A1LifecycleIntegrationTest {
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
        val peers = TestTalkbackNode.allPeers(m01 to 50211, m02 to 50212, m03 to 50213)
        nodeM01 = TestTalkbackNode(context, m01, 50211, hub, peers, heartbeatIntervalMs = 450L, cleanupIntervalMs = 650L)
        nodeM02 = TestTalkbackNode(context, m02, 50212, hub, peers, heartbeatIntervalMs = 450L, cleanupIntervalMs = 650L)
        nodeM03 = TestTalkbackNode(context, m03, 50213, hub, peers, heartbeatIntervalMs = 450L, cleanupIntervalMs = 650L)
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
    fun delayedRequest_afterCancel_isNotGranted() {
        val sessionId = ready("CANCEL-LATE")
        val delayed = LinkedBlockingQueue<() -> Unit>()
        hub.intercept = { target, msg, from ->
            if (msg.type == SignalType.FLOOR_REQUEST && msg.from.moduleId == m03) {
                delayed.add { hub.deliver(target, msg, from) }
                true
            } else {
                false
            }
        }
        nodeM03.pressPtt(sessionId)
        val held = requireNotNull(delayed.poll(2, TimeUnit.SECONDS))
        nodeM03.releasePtt(sessionId)
        assertTrue(nodeM01.waitForLog { it.contains("FLOOR_REQUEST_CANCEL") && it.contains("M03") })
        hub.intercept = null
        held()
        Thread.sleep(300)
        val owner = nodeM01.runtime.sessionSnapshots().single { it.sessionId == sessionId }.protocolFloorOwnerKey
        assertNull(owner)
        assertTrue(
            nodeM01.hasLog {
                (it.contains("FLOOR_DROP") && it.contains("INTENT_WITHDRAWN")) ||
                    (it.contains("FLOOR_ARBITRATION_DROP") && it.contains("WITHDRAWN"))
            }
        )
    }

    @Test
    fun delayedRequest_afterMemberEvicted_isNotGranted() {
        val channel = "EVICTED-REQ"
        val sessionId = ready(channel)
        val delayed = LinkedBlockingQueue<() -> Unit>()
        hub.intercept = { target, msg, from ->
            if (msg.type == SignalType.FLOOR_REQUEST && msg.from.moduleId == m03) {
                delayed.add { hub.deliver(target, msg, from) }
                true
            } else {
                false
            }
        }
        nodeM03.pressPtt(sessionId)
        val held = requireNotNull(delayed.poll(2, TimeUnit.SECONDS))
        hub.intercept = null
        nodeM03.runtime.testDropLocalGroupSession(sessionId)
        val evicted = nodeM01.runtime.testEvictGroupMemberAtomic(sessionId, "M03")
        assertTrue(evicted.first)
        val probe = synchronized(nodeM01.logs) { nodeM01.logs.size }
        held()
        assertTrue(
            nodeM01.waitForLogSince(probe, timeoutMs = 5_000L) {
                it.contains("FLOOR_DROP") && it.contains("NOT_ADMITTED")
            }
        )
        val owner = nodeM01.runtime.sessionSnapshots().single { it.sessionId == sessionId }.protocolFloorOwnerKey
        assertNull(owner)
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
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            if (node.runtime.testLocalFloorAdmissionState(sessionId) ==
                com.talkback.core.session.LocalFloorAdmissionState.ACTIVE
            ) {
                return true
            }
            node.runtime.reconcileGroupMeshSync(channelId)
            Thread.sleep(80)
        }
        return false
    }

    private fun connectAnchorIce(channelId: String) {
        connectGroupAnchorIce(nodeM01, nodeM02, nodeM03, channelId, ANCHOR_ID)
    }

    companion object {
        private const val ANCHOR_ID = "M01"
    }
}