package com.talkback.app

import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.FloorRequestVersionPersistenceException
import com.talkback.core.ptt.FloorRequestVersionSource
import com.talkback.core.ptt.PttState
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** F1.3.3-B.1 V10-B: persist failure must not strand PTT in REQUEST_FLOOR. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorRequestVersionPersistencePressIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val ch = "CH-F133-V10B"
    private lateinit var nodeM01: TestTalkbackNode
    private lateinit var nodeM02: TestTalkbackNode
    private lateinit var nodeM03: TestTalkbackNode
    private lateinit var sid: String

    @Before
    fun setUp() {
        TestTalkbackNode.resetSharedFloorRequestVersionSourceForTest()
        val context = RuntimeEnvironment.getApplication()
        val peers =
            TestTalkbackNode.allPeers(
                ModuleId("M01") to 50401,
                ModuleId("M02") to 50402,
                ModuleId("M03") to 50403,
            )
        nodeM01 =
            TestTalkbackNode(context, ModuleId("M01"), 50401, hub, peers, heartbeatIntervalMs = 450, cleanupIntervalMs = 650)
        nodeM02 =
            TestTalkbackNode(context, ModuleId("M02"), 50402, hub, peers, heartbeatIntervalMs = 450, cleanupIntervalMs = 650)
        nodeM03 =
            TestTalkbackNode(context, ModuleId("M03"), 50403, hub, peers, heartbeatIntervalMs = 450, cleanupIntervalMs = 650)
        listOf(nodeM01, nodeM02, nodeM03).forEach { it.start() }
    }

    @After
    fun tearDown() {
        hub.intercept = null
        listOf(nodeM01, nodeM02, nodeM03).forEach { it.stop() }
        TestTalkbackNode.resetSharedFloorRequestVersionSourceForTest()
    }

    private fun readyGroup(): String {
        nodeM01.runtime.configureChannelMembership(ch, listOf("M01", "M02", "M03"))
        sid =
            requireNotNull(
                nodeM01.runtime.groupCall(
                    nodeM01.localEndpoint,
                    listOf(nodeM02.localEndpoint, nodeM03.localEndpoint),
                    ch,
                ),
            )
        assertTrue(nodeM02.waitForLog { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog { it.contains("invite accepted") })
        listOf(nodeM01, nodeM02, nodeM03).forEach { it.runtime.testForceGroupAnchorTopology(ch) }
        connectGroupAnchorIce(nodeM01, nodeM02, nodeM03, ch)
        listOf(nodeM01, nodeM02, nodeM03).forEach { it.runtime.testConfigureSplitGroupAuthority(ch, "M01", "M02") }
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            listOf(nodeM01, nodeM02, nodeM03).forEach { it.runtime.reconcileGroupMeshSync(ch) }
            if (nodeM03.runtime.testGroupFloorControlObserved(sid)) return sid
            Thread.sleep(50)
        }
        error("floor control not observed")
    }

    @Test
    fun v10b_persistFailureAtPress_idleNoPending_thenRecoveryOnNextPress() {
        var failCommit = true
        val backing = TestTalkbackNode.sharedFloorRequestVersionSourceForTest()
        val failing =
            FloorRequestVersionSource { channelId, moduleId ->
                if (failCommit && moduleId == "M03") {
                    throw FloorRequestVersionPersistenceException("injected commit failure")
                }
                backing.next(channelId, moduleId)
            }
        val context = RuntimeEnvironment.getApplication()
        val peers =
            TestTalkbackNode.allPeers(
                ModuleId("M01") to 50401,
                ModuleId("M02") to 50402,
                ModuleId("M03") to 50403,
            )
        nodeM03.stop()
        nodeM03 =
            TestTalkbackNode(
                context,
                ModuleId("M03"),
                50403,
                hub,
                peers,
                heartbeatIntervalMs = 450,
                cleanupIntervalMs = 650,
                floorRequestVersionSource = failing,
            )
        nodeM03.start()
        readyGroup()
        val logMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        val pressed = nodeM03.runtime.pressPtt(sid)
        assertEquals(PttState.IDLE, pressed)
        assertNull(nodeM03.runtime.testPendingFloorRequestVersion(sid))
        assertFalse(nodeM03.runtime.testIsSessionCapturing(sid))
        assertTrue(
            nodeM03.waitForLogSince(logMark, timeoutMs = 2_000L) {
                it.contains("FLOOR_VERSION_PERSIST_FAILED")
            },
        )
        failCommit = false
        try {
            nodeM03.pressPtt(sid)
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4)
            while (!nodeM03.runtime.testIsSessionCapturing(sid) && System.nanoTime() < deadline) {
                Thread.sleep(25)
            }
            assertTrue("M03 must capture on the next press", nodeM03.runtime.testIsSessionCapturing(sid))
        } finally {
            nodeM03.releasePtt(sid)
        }
    }
}