package com.talkback.app

import com.talkback.core.discovery.ModulePresence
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupR124B2SuccessorIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val nodes = mutableListOf<TestTalkbackNode>()
    private lateinit var peers: List<ModulePresence>
    private lateinit var sid: String
    private lateinit var ch: String
    private var helloTs = 0L

    @After
    fun tearDown() {
        hub.intercept = null
        nodes.forEach { it.stop() }
    }

    private fun startThree(channel: String) {
        ch = channel
        val ids = listOf(ModuleId("M01"), ModuleId("M02"), ModuleId("M03"))
        peers = TestTalkbackNode.allPeers(*ids.mapIndexed { i, m -> m to (50601 + i) }.toTypedArray())
        nodes.clear()
        ids.mapIndexed { i, m ->
            nodes +=
                TestTalkbackNode(RuntimeEnvironment.getApplication(), m, 50601 + i, hub, peers)
        }
        nodes.forEach { it.start() }
        val host = nodes[0]
        host.runtime.configureChannelMembership(ch, nodes.map { it.moduleId.value })
        sid =
            requireNotNull(
                host.runtime.groupCall(host.localEndpoint, nodes.drop(1).map { it.localEndpoint }, ch),
            )
        helloTs = System.currentTimeMillis()
        assertTrue(waitFor { nodes.all { it.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE } })
        assertTrue(
            waitFor {
                nodes.all { node ->
                    listOf("M01", "M02", "M03").all { member ->
                        node.runtime.testActiveAdmissionId(sid, member) != null
                    }
                }
            },
        )
    }

    private fun waitFor(ms: Long = 10_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < end)
        return false
    }

    private fun leaveModule(moduleId: String) {
        val leaving = nodes.first { it.moduleId.value == moduleId }
        val port = leaving.port
        nodes.remove(leaving)
        leaving.stop()
        peers = peers.filter { it.port != port }
        nodes.forEach {
            it.replaceDiscoveryPeers(peers)
            it.refreshDiscovery()
        }
        nodes.forEach {
            it.runtime.simulateRemoteIceState(moduleId, "FAILED")
            it.runtime.testEvictGroupMember(sid, moduleId)
        }
        Thread.sleep(2_000)
    }

    private fun nextHelloTs(): Long = helloTs++

    private fun deliverHelloRevokeReady(receiver: TestTalkbackNode, sender: TestTalkbackNode, ts: Long) {
        val payloadJson =
            """{"moduleId":"${sender.moduleId.value}","endpoints":[],"channelId":"$ch",""" +
                """"membershipSessionId":"$sid","membershipSessionType":"GROUP",""" +
                """"onlineSinceMs":2000,"senderActiveAdmissionId":null}"""
        val unsigned =
            SignalEnvelope(
                type = SignalType.HELLO,
                from = sender.localEndpoint,
                to = receiver.localEndpoint,
                sessionId = "hello",
                timestampMs = ts,
                payload = payloadJson,
                nonce = UUID.randomUUID().toString(),
                signature = "",
            )
        receiver.runtime.testDeliverHello(
            unsigned.copy(signature = SignalSecurity.sign(unsigned, "test-secret")),
            PeerTarget(TestTalkbackNode.TEST_HOST, sender.port),
        )
    }

    private fun deliverHello(receiver: TestTalkbackNode, sender: TestTalkbackNode, ts: Long) {
        val id = requireNotNull(sender.runtime.testActiveAdmissionId(sid, sender.moduleId.value))
        val payload =
            HelloPayload(
                moduleId = sender.moduleId.value,
                endpoints = emptyList(),
                channelId = ch,
                membershipSessionId = sid,
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = id,
                onlineSinceMs = 2_000L,
            )
        val unsigned =
            SignalEnvelope(
                type = SignalType.HELLO,
                from = sender.localEndpoint,
                to = receiver.localEndpoint,
                sessionId = "hello",
                timestampMs = ts,
                payload = payload.encode(),
                nonce = UUID.randomUUID().toString(),
                signature = "",
            )
        receiver.runtime.testDeliverHello(
            unsigned.copy(signature = SignalSecurity.sign(unsigned, "test-secret")),
            PeerTarget(TestTalkbackNode.TEST_HOST, sender.port),
        )
    }

    @Test fun b02_m01Leaves_m02AcceptSent_m03TakesProductionAuthority() {
        startThree("CH-B02")
        val m02 = nodes.first { it.moduleId.value == "M02" }
        val m03 = nodes.first { it.moduleId.value == "M03" }
        val m02Id = requireNotNull(m02.runtime.testActiveAdmissionId(sid, "M02"))
        assertTrue(m02.runtime.testSimulateAcceptSentAdmission(sid, m02Id))
        assertEquals(LocalFloorAdmissionState.ACCEPT_SENT, m02.runtime.testLocalFloorAdmissionState(sid))
        listOf(m03, nodes.first { it.moduleId.value == "M01" }).forEach {
            deliverHelloRevokeReady(it, m02, nextHelloTs())
        }
        deliverHello(m02, m03, nextHelloTs())
        deliverHello(m03, m02, nextHelloTs())
        assertTrue(m02.runtime.testAdmissionReadyIsReady(sid, "M03"))
        leaveModule("M01")
        deliverHello(m02, m03, nextHelloTs())
        assertTrue(
            waitFor {
                m02.runtime.testResolveFloorAuthoritySuccessor(sid) == "M03" &&
                    m03.runtime.testResolveFloorAuthoritySuccessor(sid) == "M03"
            },
        )
        m03.runtime.testReconcileGroupFloorAuthority(sid, "test_b02")
        m02.runtime.testReconcileGroupFloorAuthority(sid, "test_b02")
        nodes.forEach { it.runtime.testRebroadcastHello() }
        assertTrue(waitFor(15_000) { m03.runtime.testLocalIsFloorAuthority(sid) })
        assertFalse(m02.runtime.testLocalIsFloorAuthority(sid))
        assertEquals("M03", m03.runtime.testAuthorityBeliefModuleId(ch))
        assertTrue(waitFor(12_000) { m02.runtime.testAuthorityBeliefModuleId(ch) == "M03" })
    }

    @Test fun b08_noQualifiedSuccessor_noProductionHandover() {
        startThree("CH-B08")
        val m02 = nodes[1]
        val m03 = nodes[2]
        val m02Id = requireNotNull(m02.runtime.testActiveAdmissionId(sid, "M02"))
        val m03Id = requireNotNull(m03.runtime.testActiveAdmissionId(sid, "M03"))
        assertTrue(m02.runtime.testSimulateAcceptSentAdmission(sid, m02Id))
        assertTrue(m03.runtime.testSimulateAcceptSentAdmission(sid, m03Id))
        leaveModule("M01")
        assertNull(m02.runtime.testResolveFloorAuthoritySuccessor(sid))
        assertNull(m03.runtime.testResolveFloorAuthoritySuccessor(sid))
        assertEquals("M01", m02.runtime.testAuthorityBeliefModuleId(ch))
        assertFalse(m03.runtime.testLocalIsFloorAuthority(sid))
        assertFalse(
            m03.hasLog { it.contains("FLOOR_AUTHORITY_HANDOVER") && it.contains("M03") },
        )
    }
}