package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.HelloPayload
import com.talkback.core.model.ModuleId
import com.talkback.core.model.RemoteEndpointInfo
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.ptt.PttState
import com.talkback.core.security.SignalSecurity
import com.talkback.core.session.GroupRoomId
import com.talkback.core.session.UnicastCallPhase
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.signaling.PeerTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class UnicastSuspendedGroupIsolationIntegrationTest {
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
        nodeM01 = TestTalkbackNode(context, m01, 50211, hub, peers)
        nodeM02 = TestTalkbackNode(context, m02, 50212, hub, peers)
        nodeM03 = TestTalkbackNode(context, m03, 50213, hub, peers)
        nodeM01.start()
        nodeM02.start()
        nodeM03.start()
    }

    @After
    fun tearDown() {
        nodeM01.runtime.testHoldGroupInviteEngine(false)
        nodeM01.stop()
        nodeM02.stop()
        nodeM03.stop()
    }

    @Test
    fun u10_suspendedLatePeerHelloDoesNotCreateGroupPc() {
        val channelId = "F12-U10"
        val groupId = prepareTwoNodeGroup(channelId)
        startUnicastToM02(channelId)
        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        val hadM03Engine = nodeM01.runtime.testHasGroupEngine("M03")

        deliverColdHello("M03", channelId, 50213)

        assertTrue(
            nodeM01.waitForLogSince(logMark, timeoutMs = 5_000L) {
                it.contains("GROUP_MEDIA_SUPPRESSED") || it.contains("SESSION_NOT_ACTIVE")
            }
        )
        Thread.sleep(400L)
        assertFalse(nodeM01.hasLogSince(logMark) { it.contains("Group invite sent ->") && it.contains("M03") })
        assertEquals(hadM03Engine, nodeM01.runtime.testHasGroupEngine("M03"))
        assertTrue(nodeM01.runtime.testIsGroupSessionIdentityValid(groupId))
    }

    @Test
    fun u11_suspendedGroupResyncRepliesSnapshotOnly() {
        val channelId = "F12-U11"
        val groupId = prepareGroup(channelId)
        startUnicastToM02(channelId)
        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }

        nodeM01.runtime.testDeliverGroupResyncRequest(
            from = nodeM02.localEndpoint,
            to = nodeM01.localEndpoint,
            sessionId = groupId,
            channelId = channelId,
        )

        assertTrue(
            nodeM01.waitForLogSince(logMark, timeoutMs = 5_000L) {
                it.contains("GROUP_RESYNC -> SNAPSHOT") || it.contains("MEMBERSHIP_SNAPSHOT_SENT")
            }
        )
        Thread.sleep(300L)
        assertFalse(nodeM01.hasLogSince(logMark) { it.contains("Group invite sent ->") })
        assertFalse(nodeM01.hasLogSince(logMark) { it.contains("GROUP_JOIN") && it.contains("createOffer") })
    }

    @Test
    fun u12_asyncGroupPcReadyAfterSuspendDoesNotSendOffer() {
        val channelId = "F12-U12"
        prepareTwoNodeGroup(channelId)
        nodeM01.runtime.testHoldGroupInviteEngine(true)
        deliverColdHello("M03", channelId, 50213)
        val heldDeadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < heldDeadline &&
            nodeM01.runtime.testHeldGroupInviteEngineCount() == 0
        ) {
            Thread.sleep(50L)
        }
        assertTrue(nodeM01.runtime.testHeldGroupInviteEngineCount() >= 1)

        startUnicastToM02(channelId)
        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        assertTrue(nodeM01.runtime.testReleaseNextHeldGroupInviteEngine())
        nodeM01.runtime.testHoldGroupInviteEngine(false)

        assertTrue(
            nodeM01.waitForLogSince(logMark, timeoutMs = 5_000L) {
                it.contains("GROUP_MEDIA_SUPPRESSED") && it.contains("requestGroupEngine.onReady")
            }
        )
        Thread.sleep(300L)
        assertFalse(nodeM01.hasLogSince(logMark) { it.contains("Group invite sent ->") && it.contains("M03") })
    }

    @Test
    fun u13_suspendedGroupIceFailedDoesNotRebuild() {
        val channelId = "F12-U13"
        val groupId = prepareGroup(channelId)
        startUnicastToM02(channelId)
        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }

        nodeM01.runtime.simulateRemoteIceState("M02", "FAILED")
        val sent = nodeM01.runtime.testTriggerGroupMeshReconnect(groupId, "M02")
        assertEquals(0, sent)
        Thread.sleep(500L)
        assertFalse(nodeM01.hasLogSince(logMark) { it.contains("Forcing ICE-restart offer") })
        assertFalse(nodeM01.hasLogSince(logMark) { it.contains("Group invite sent ->") })
    }

    @Test
    fun u14_createGroupPcKeepsUnicastTrackEnabled() {
        val channelId = "F12-U14"
        val groupId = prepareGroup(channelId)
        val unicastId = startUnicastToM02(channelId)
        assertTrue(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))
        val unicastTrackId = nodeM01.runtime.testLocalMicTrackId(unicastId)

        nodeM01.runtime.testReleaseGroupEngine("M02")
        waitUntil { !nodeM01.runtime.testHasGroupEngine("M02") }
        waitUntil { nodeM01.runtime.testCreateGroupEngine(groupId, "M02") }
        waitUntil { nodeM01.runtime.testHasGroupEngine("M02") }
        val groupTrackId = nodeM01.runtime.testGroupMicTrackId("M02")

        assertTrue(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))
        assertFalse(nodeM01.runtime.testGroupMicTrackEnabled("M02"))
        assertNotEquals(unicastTrackId, groupTrackId)
        assertFalse(nodeM01.runtime.testGroupMicTrackEnabled("M03"))
    }

    @Test
    fun u15_releaseGroupPcKeepsUnicastTrackEnabled() {
        val channelId = "F12-U15"
        prepareGroup(channelId)
        val unicastId = startUnicastToM02(channelId)
        assertTrue(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))

        assertTrue(nodeM01.runtime.testReleaseGroupEngine("M02"))
        assertTrue(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))
        assertTrue(nodeM01.runtime.testIsSessionCapturing(unicastId))
    }

    @Test
    fun u16_delayedGroupStopCaptureDoesNotAffectUnicastTrack() {
        val channelId = "F12-U16"
        val groupId = prepareGroup(channelId)
        val unicastId = startUnicastToM02(channelId)
        assertTrue(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))

        assertTrue(nodeM01.runtime.testStopGroupCapture(groupId))
        assertTrue(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))
        assertFalse(nodeM01.runtime.testGroupMicTrackEnabled("M02"))
    }

    @Test
    fun u17_unicastMuteSurvivesGroupLifecycle() {
        val channelId = "F12-U17"
        val groupId = prepareGroup(channelId)
        val unicastId = startUnicastToM02(channelId)
        nodeM01.runtime.setCallMuted(unicastId, true, "u17")
        assertFalse(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))

        nodeM01.runtime.testReleaseGroupEngine("M03")
        waitUntil { !nodeM01.runtime.testHasGroupEngine("M03") }
        waitUntil { nodeM01.runtime.testCreateGroupEngine(groupId, "M03") }
        nodeM01.runtime.testStopGroupCapture(groupId)

        assertFalse(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))
        nodeM01.runtime.setCallMuted(unicastId, false, "u17")
        assertTrue(nodeM01.runtime.testLocalMicTrackEnabled(unicastId))
    }

    @Test
    fun u18_unicastHangupResumesSameRoomAndPtt() {
        val channelId = "F12-U18"
        val roomId = GroupRoomId.forChannel(channelId)
        prepareGroup(channelId)
        val unicastId = startUnicastToM02(channelId)
        nodeM01.runtime.testEmitUnicastMediaStats()
        assertTrue(nodeM01.waitForLog { it.contains("UNICAST_MEDIA_STATS") && it.contains("micTrackEnabled=true") })

        nodeM01.runtime.hangup(unicastId)
        assertTrue(nodeM01.waitForLog(timeoutMs = 8_000L) { it.contains("Resuming GROUP session after unicast") })
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            if (nodeM01.runtime.activeSessionIds() == listOf(roomId)) break
            Thread.sleep(50L)
        }
        assertEquals(listOf(roomId), nodeM01.runtime.activeSessionIds())
        nodeM01.runtime.simulateRemoteIceState("M02", "CONNECTED")
        nodeM01.runtime.simulateRemoteIceState("M03", "CONNECTED")
        val pttState = nodeM01.runtime.pressPtt(roomId)
        assertTrue(
            "pttState=$pttState",
            pttState == PttState.REQUEST_FLOOR || pttState == PttState.TALK,
        )
        nodeM01.releasePtt(roomId)
    }

    private fun prepareGroup(channelId: String): String {
        val sessionId = requireNotNull(
            nodeM01.runtime.groupCall(
                nodeM01.localEndpoint,
                listOf(nodeM02.localEndpoint, nodeM03.localEndpoint),
                channelId,
            )
        )
        assertTrue(nodeM02.waitForLog(timeoutMs = 8_000L) { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog(timeoutMs = 8_000L) { it.contains("invite accepted") })
        connectGroupAnchorIce(nodeM01, nodeM02, nodeM03, channelId)
        Thread.sleep(300L)
        return sessionId
    }

    private fun prepareTwoNodeGroup(channelId: String): String {
        val sessionId = requireNotNull(
            nodeM01.runtime.groupCall(
                nodeM01.localEndpoint,
                listOf(nodeM02.localEndpoint),
                channelId,
            )
        )
        assertTrue(nodeM02.waitForLog(timeoutMs = 8_000L) { it.contains("invite accepted") })
        nodeM01.runtime.simulateRemoteIceState("M02", "CONNECTED")
        nodeM02.runtime.simulateRemoteIceState("M01", "CONNECTED")
        nodeM01.runtime.testSeedAuthorityDigestForChannel(channelId)
        nodeM02.runtime.testSeedAuthorityDigestForChannel(channelId)
        Thread.sleep(300L)
        return sessionId
    }

    private fun startUnicastToM02(channelId: String): String {
        val unicastId = requireNotNull(
            nodeM01.runtime.call(nodeM01.localEndpoint, nodeM02.localEndpoint, channelId)
        )
        assertTrue(nodeM01.waitForLog { it.contains("Suspending GROUP session for unicast") })
        assertTrue(nodeM02.waitForLog(timeoutMs = 8_000L) { it.contains("Call accepted") })
        nodeM01.runtime.simulateUnicastIceState(unicastId, "CONNECTED")
        nodeM02.runtime.simulateUnicastIceState(unicastId, "CONNECTED")
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            val phase = nodeM01.runtime.sessionSnapshots()
                .firstOrNull { it.sessionId == unicastId }
                ?.callPhase
            if (phase == UnicastCallPhase.CONNECTED) break
            Thread.sleep(50L)
        }
        assertEquals(
            UnicastCallPhase.CONNECTED,
            nodeM01.runtime.sessionSnapshots().firstOrNull { it.sessionId == unicastId }?.callPhase,
        )
        assertTrue(nodeM01.runtime.testIsSessionCapturing(unicastId))
        return unicastId
    }

    private fun deliverColdHello(fromModuleId: String, channelId: String, port: Int) {
        val payload = HelloPayload(
            moduleId = fromModuleId,
            endpoints = listOf(
                RemoteEndpointInfo(
                    endpointId = "E01",
                    displayName = "LatePeer",
                    online = true,
                )
            ),
            channelId = channelId,
            rosterEpoch = 0L,
            memberHash = 0,
        )
        val from = EndpointAddress(ModuleId(fromModuleId), EndpointId("E01"))
        val unsigned = SignalEnvelope(
            type = SignalType.HELLO,
            from = from,
            to = null,
            sessionId = "hello",
            timestampMs = System.currentTimeMillis(),
            payload = payload.encode(),
            nonce = UUID.randomUUID().toString(),
            signature = "",
        )
        val envelope = unsigned.copy(signature = SignalSecurity.sign(unsigned, "test-secret"))
        nodeM01.runtime.testDeliverHello(envelope, PeerTarget(TestTalkbackNode.TEST_HOST, port))
    }

    private fun TestTalkbackNode.hasLogSince(mark: Int, predicate: (String) -> Boolean): Boolean =
        synchronized(logs) { logs.drop(mark).any(predicate) }

    private fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(50L)
        }
        assertTrue(predicate())
    }
}
