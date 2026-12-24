package com.talkback.app

import com.talkback.core.media.MediaSessionManager
import com.talkback.core.media.MeshMediaCoordinatorDeferral
import com.talkback.core.model.GroupSessionPayload
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.security.SignalSecurity
import com.talkback.core.session.SessionDisposition
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.webrtc.MediaBearerScope
import com.talkback.core.webrtc.ModuleMediaEngineFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupEngineReleaseIntegrationTest {
    @Test
    fun staleNativeCallbacksBeforeAndAfterReplacement_doNotTouchNewEngine() {
        val delivered = mutableListOf<String>()
        val turns = ArrayDeque<() -> Unit>()
        val manager = MediaSessionManager(
            ModuleMediaEngineFactory(RuntimeEnvironment.getApplication(), useStub = true),
            onScopedMeshIce = { _, _, state -> delivered.add(state) },
        )
        manager.installMeshMediaCoordinatorDeferral(MeshMediaCoordinatorDeferral { turns.addLast(it) })
        val old = manager.create("M02", MediaBearerScope.GROUP)
        val gen = manager.getState("M02")!!.generation
        manager.onEngineIceStateChanged("M02", "CONNECTED", old)
        assertEquals(1, turns.size)
        manager.close("M02")
        val current = manager.create("M02", MediaBearerScope.GROUP)
        assertNotSame(old, current)
        val initial = manager.getState("M02")!!
        assertTrue(initial.generation > gen)
        manager.onEngineIceStateChanged("M02", "CLOSED", old)
        while (turns.isNotEmpty()) turns.removeFirst().invoke()
        assertTrue(delivered.isEmpty())
        assertEquals(initial.iceState, manager.getState("M02")!!.iceState)
        manager.onEngineIceStateChanged("M02", "CONNECTED", current)
        turns.removeFirst().invoke()
        assertEquals(listOf("CONNECTED"), delivered)
        manager.closeAll()
    }

    @Test
    fun joinDuringRelease_resumesAfterRelease() = withDeferredJoin(suspendBeforeReady = false)

    @Test
    fun suspendedWhileWaiting_dropsContinuation() = withDeferredJoin(suspendBeforeReady = true)

    private fun withDeferredJoin(suspendBeforeReady: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val hub = InMemorySignalingHub()
        val peers = TestTalkbackNode.allPeers(ModuleId("M01") to 50541, ModuleId("M02") to 50542)
        val host = TestTalkbackNode(context, ModuleId("M01"), 50541, hub, peers)
        val remote = TestTalkbackNode(context, ModuleId("M02"), 50542, hub, peers)
        val ch = "CH-RELEASE"
        val runtime = host.runtime
        host.start()
        remote.start()
        try {
            runtime.configureChannelMembership(ch, listOf("M01", "M02"))
            val sid = requireNotNull(runtime.groupCall(host.localEndpoint, listOf(remote.localEndpoint), ch))
            assertTrue("bootstrap", host.waitForLog { "Group accept from M02" in it })
            runtime.testHoldConferenceMediaRelease(true)
            assertTrue(runtime.testReleaseGroupEngine("M02"))
            assertTrue(runtime.testConferenceReleaseInFlight("M02"))
            val mark = host.snapshotLogs().size
            val offer = GroupSessionPayload(
                sdp = "v=0",
                channelId = ch,
                members = listOf(host.localEndpoint.key, remote.localEndpoint.key),
                initiatorModuleId = "M01",
                floorAuthorityModuleId = "M01",
                offerLineageId = "GM42",
            )
            val msg = SignalEnvelope(
                type = SignalType.GROUP_JOIN,
                from = remote.localEndpoint,
                to = host.localEndpoint,
                sessionId = sid,
                timestampMs = System.currentTimeMillis(),
                payload = offer.encode(),
                nonce = java.util.UUID.randomUUID().toString(),
                signature = "",
            )
            remote.channel.send(
                TestTalkbackNode.peerTarget(host.port),
                msg.copy(signature = SignalSecurity.sign(msg, "test-secret")),
            )
            assertTrue("waiting on previous PC", host.waitForLogSince(mark, 3000) { "GROUP_JOIN_ENGINE_DEFERRED" in it })
            assertFalse(runtime.testHasGroupEngine("M02"))
            if (suspendBeforeReady) runtime.testSetSessionDisposition(sid, SessionDisposition.SUSPENDED)
            runtime.testHoldConferenceMediaRelease(false)
            assertTrue(runtime.testReleaseNextHeldConferenceMediaRelease())
            val expected = if (suspendBeforeReady) "GROUP_JOIN_ENGINE_STALE" else "Group mesh ICE restart accepted M02"
            assertTrue(expected, host.waitForLogSince(mark, 4000) { expected in it })
            val events = host.snapshotLogs().drop(mark)
            assertEquals(if (suspendBeforeReady) 0 else 1, events.count { "Group mesh ICE restart accepted M02" in it })
            assertFalse(events.any { "Coordinator error:" in it })
            if (suspendBeforeReady) assertFalse(runtime.testHasGroupEngine("M02"))
        } catch (e: AssertionError) {
            host.snapshotLogs().filter { "JOIN" in it || "M02" in it || "Exception" in it }.takeLast(45).forEach(::println)
            throw e
        } finally {
            runtime.testHoldConferenceMediaRelease(false)
            runtime.testReleaseNextHeldConferenceMediaRelease()
            remote.stop()
            host.stop()
        }
    }
}

