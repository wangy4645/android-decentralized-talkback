package com.talkback.app

import com.talkback.core.model.HelloPayload
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.security.SignalSecurity
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.signaling.PeerTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupR124B1HelloAdmissionReadyIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val ch = "CH-B1"
    private lateinit var nodes: List<TestTalkbackNode>
    private lateinit var sid: String

    @After
    fun tearDown() {
        hub.intercept = null
        nodes.forEach { it.stop() }
    }

    private fun start() {
        val ids = listOf(ModuleId("M01"), ModuleId("M02"), ModuleId("M03"))
        val peers = TestTalkbackNode.allPeers(*ids.mapIndexed { i, m -> m to (50301 + i) }.toTypedArray())
        nodes =
            ids.mapIndexed { i, m ->
                TestTalkbackNode(RuntimeEnvironment.getApplication(), m, 50301 + i, hub, peers)
            }
        nodes.forEach { it.start() }
        val host = nodes[0]
        host.runtime.configureChannelMembership(ch, nodes.map { it.moduleId.value })
        sid =
            requireNotNull(
                host.runtime.groupCall(host.localEndpoint, nodes.drop(1).map { it.localEndpoint }, ch),
            )
        waitFor { nodes.all { it.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE } }
    }

    private fun waitFor(ms: Long = 5_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < end)
        return false
    }

    private fun deliverHello(
        receiver: TestTalkbackNode,
        sender: TestTalkbackNode,
        payload: HelloPayload,
        timestampMs: Long,
    ) {
        val unsigned =
            SignalEnvelope(
                type = SignalType.HELLO,
                from = sender.localEndpoint,
                to = receiver.localEndpoint,
                sessionId = "hello",
                timestampMs = timestampMs,
                payload = payload.encode(),
                nonce = UUID.randomUUID().toString(),
                signature = "",
            )
        receiver.runtime.testDeliverHello(
            unsigned.copy(signature = SignalSecurity.sign(unsigned, "test-secret")),
            PeerTarget(TestTalkbackNode.TEST_HOST, sender.port),
        )
    }

    @Test fun b1_04_memberPublishesReadyObservation() {
        start()
        val m02 = nodes[1]
        val m03 = nodes[2]
        val id = requireNotNull(m03.runtime.testActiveAdmissionId(sid, "M03"))
        deliverHello(
            m02,
            m03,
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = ch,
                membershipSessionId = sid,
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = id,
                onlineSinceMs = 1_000L,
            ),
            100L,
        )
        assertTrue(m02.runtime.testAdmissionReadyIsReady(sid, "M03"))
    }

    @Test fun b1_09_declarationDoesNotMutateAdmissionFacts() {
        start()
        val m02 = nodes[1]
        val m03 = nodes[2]
        val before = m02.runtime.testActiveAdmissionId(sid, "M03")
        deliverHello(
            m02,
            m03,
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = ch,
                membershipSessionId = sid,
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = "fabricated-id",
                onlineSinceMs = 2_000L,
            ),
            200L,
        )
        assertEquals(before, m02.runtime.testActiveAdmissionId(sid, "M03"))
    }

    @Test fun b1_10_declarationDoesNotChangeFloorAuthority() {
        start()
        val m02 = nodes[1]
        val m03 = nodes[2]
        val floorBefore = m02.runtime.testAuthorityBeliefModuleId(ch)
        deliverHello(
            m02,
            m03,
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = ch,
                membershipSessionId = sid,
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = requireNotNull(m03.runtime.testActiveAdmissionId(sid, "M03")),
            ),
            300L,
        )
        assertEquals(floorBefore, m02.runtime.testAuthorityBeliefModuleId(ch))
        assertFalse(m02.hasLog { it.contains("FLOOR_AUTHORITY_HANDOVER") })
    }

    @Test fun b1_11_otherChannelDoesNotPollute() {
        start()
        val m02 = nodes[1]
        val m03 = nodes[2]
        deliverHello(
            m02,
            m03,
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = "CH-OTHER",
                membershipSessionId = "grp:CH-OTHER",
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = "x",
            ),
            400L,
        )
        assertFalse(m02.runtime.testAdmissionReadyIsReady(sid, "M03"))
    }

    @Test fun b1_08_evictionClearsObservation() {
        start()
        val m01 = nodes[0]
        val m02 = nodes[1]
        val m03 = nodes[2]
        val id = requireNotNull(m03.runtime.testActiveAdmissionId(sid, "M03"))
        deliverHello(
            m02,
            m03,
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = ch,
                membershipSessionId = sid,
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = id,
            ),
            700L,
        )
        assertTrue(waitFor { m02.runtime.testAdmissionReadyIsReady(sid, "M03") })
        m01.runtime.testEvictGroupMemberAtomic(sid, "M03")
        assertFalse(m01.runtime.testAdmissionReadyIsReady(sid, "M03"))
    }

    @Test fun b1_05_06_viaCoordinatorPath() {
        start()
        val m02 = nodes[1]
        val m03 = nodes[2]
        val id = requireNotNull(m03.runtime.testActiveAdmissionId(sid, "M03"))
        deliverHello(
            m02,
            m03,
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = ch,
                membershipSessionId = sid,
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = id,
                onlineSinceMs = 5_000L,
            ),
            500L,
        )
        assertTrue(m02.runtime.testAdmissionReadyIsReady(sid, "M03"))
        deliverHello(
            m02,
            m03,
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = ch,
                membershipSessionId = sid,
                membershipSessionType = "GROUP",
                onlineSinceMs = 5_000L,
            ),
            600L,
        )
        assertFalse(m02.runtime.testAdmissionReadyIsReady(sid, "M03"))
        deliverHello(
            m02,
            m03,
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = ch,
                membershipSessionId = sid,
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = id,
                onlineSinceMs = 5_000L,
            ),
            550L,
        )
        assertFalse(m02.runtime.testAdmissionReadyIsReady(sid, "M03"))
    }
}