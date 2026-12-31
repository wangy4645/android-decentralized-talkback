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
class GroupR124B2ObservationRecoveryIntegrationTest {
    private val hub = InMemorySignalingHub()

    @After
    fun tearDown() {
        hub.intercept = null
    }

    private fun deliverHello(
        receiver: TestTalkbackNode,
        sender: TestTalkbackNode,
        sessionId: String,
        channelId: String,
        admissionId: String?,
        timestampMs: Long,
        onlineSinceMs: Long = 1_000L,
    ) {
        val payload =
            HelloPayload(
                moduleId = sender.moduleId.value,
                endpoints = emptyList(),
                channelId = channelId,
                membershipSessionId = sessionId,
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = admissionId,
                onlineSinceMs = onlineSinceMs,
            )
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

    @Test fun b112_06_nonMemberHelloThenAuthoritySnapshot_restoresReady() {
        val ch = "CH-B206"
        val sid = "grp:$ch"
        val m01 = ModuleId("M01")
        val m02 = ModuleId("M02")
        val m03 = ModuleId("M03")
        val peers =
            TestTalkbackNode.allPeers(
                m01 to 50401,
                m02 to 50402,
                m03 to 50403,
            )
        val ctx = RuntimeEnvironment.getApplication()
        val n01 = TestTalkbackNode(ctx, m01, 50401, hub, peers)
        val n02 = TestTalkbackNode(ctx, m02, 50402, hub, peers)
        val n03 = TestTalkbackNode(ctx, m03, 50403, hub, peers)
        listOf(n01, n02, n03).forEach { it.start() }
        try {
            hub.intercept = { _, _, _ -> true }
            n02.runtime.testPrepareGroupSessionForPairwiseMeshAdmission(
                ch,
                sid,
                "M01",
                listOf("M01", "M02"),
                rosterEpoch = 1L,
            )
            assertTrue(n02.runtime.testEnsureHostSelfActive(sid))
            val m03Id = UUID.randomUUID().toString()
            deliverHello(n02, n03, sid, ch, m03Id, timestampMs = 100L)
            assertFalse(n02.runtime.testAdmissionReadyIsReady(sid, "M03"))
            assertTrue(
                n02.runtime.testInjectMembershipSnapshotInvite(
                    "M01",
                    ch,
                    sid,
                    TestTalkbackNode.peerTarget(50401),
                    listOf("M01", "M02", "M03"),
                    rosterEpoch = 2L,
                    reviewFacts = mapOf("M03" to m03Id),
                ),
            )
            deliverHello(n02, n03, sid, ch, m03Id, timestampMs = 200L)
            assertTrue(n02.runtime.testAdmissionReadyIsReady(sid, "M03"))
        } finally {
            listOf(n03, n02, n01).forEach { it.stop() }
        }
    }

    @Test fun b112_08_sameEpochDuplicateSnapshot_restoresEvictedObservation() {
        val ch = "CH-B208"
        val sid = "grp:$ch"
        hub.intercept = { _, _, _ -> true }
        val m01 = ModuleId("M01")
        val m02 = ModuleId("M02")
        val m03 = ModuleId("M03")
        val peers =
            TestTalkbackNode.allPeers(
                m01 to 50411,
                m02 to 50412,
                m03 to 50413,
            )
        val ctx = RuntimeEnvironment.getApplication()
        val n02 = TestTalkbackNode(ctx, m02, 50412, hub, peers)
        val n03 = TestTalkbackNode(ctx, m03, 50413, hub, peers)
        listOf(n02, n03).forEach { it.start() }
        try {
            n02.runtime.testPrepareGroupSessionForPairwiseMeshAdmission(
                ch,
                sid,
                "M01",
                listOf("M01", "M02"),
                rosterEpoch = 2L,
            )
            assertTrue(n02.runtime.testEnsureHostSelfActive(sid))
            val m03Id = UUID.randomUUID().toString()
            deliverHello(n02, n03, sid, ch, m03Id, timestampMs = 100L)
            assertFalse(n02.runtime.testAdmissionReadyIsReady(sid, "M03"))
            val epoch = 2L
            assertTrue(
                n02.runtime.testInjectMembershipSnapshotInvite(
                    "M01",
                    ch,
                    sid,
                    TestTalkbackNode.peerTarget(50411),
                    listOf("M01", "M02", "M03"),
                    rosterEpoch = epoch,
                    reviewFacts = mapOf("M03" to m03Id),
                ),
            )
            deliverHello(n02, n03, sid, ch, m03Id, timestampMs = 150L)
            assertTrue(n02.runtime.testAdmissionReadyIsReady(sid, "M03"))
            assertTrue(
                n02.runtime.testInjectMembershipSnapshotInvite(
                    "M01",
                    ch,
                    sid,
                    TestTalkbackNode.peerTarget(50411),
                    listOf("M01", "M02", "M03"),
                    rosterEpoch = epoch,
                    reviewFacts = mapOf("M03" to m03Id),
                ),
            )
            assertTrue(n02.runtime.testAdmissionReadyIsReady(sid, "M03"))
        } finally {
            hub.intercept = null
            listOf(n03, n02).forEach { it.stop() }
        }
    }

    @Test fun b112_07_repeatSnapshot_keepsHealthyReady() {
        val hub2 = InMemorySignalingHub()
        val ids = listOf(ModuleId("M01"), ModuleId("M02"), ModuleId("M03"))
        val peers = TestTalkbackNode.allPeers(*ids.mapIndexed { i, m -> m to (50501 + i) }.toTypedArray())
        val nodes =
            ids.mapIndexed { i, m ->
                TestTalkbackNode(RuntimeEnvironment.getApplication(), m, 50501 + i, hub2, peers)
            }
        nodes.forEach { it.start() }
        try {
            val host = nodes[0]
            val ch = "CH-B207"
            host.runtime.configureChannelMembership(ch, nodes.map { it.moduleId.value })
            val sid =
                requireNotNull(
                    host.runtime.groupCall(host.localEndpoint, nodes.drop(1).map { it.localEndpoint }, ch),
                )
            val end = System.currentTimeMillis() + 5_000
            do {
                if (nodes.all { it.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE }) {
                    break
                }
                Thread.sleep(50)
            } while (System.currentTimeMillis() < end)
            val m02 = nodes[1]
            val m03 = nodes[2]
            val id = requireNotNull(m03.runtime.testActiveAdmissionId(sid, "M03"))
            deliverHello(m02, m03, sid, ch, id, timestampMs = 300L)
            assertTrue(m02.runtime.testAdmissionReadyIsReady(sid, "M03"))
            assertTrue(
                m02.runtime.testInjectMembershipSnapshotInvite(
                    "M01",
                    ch,
                    sid,
                    TestTalkbackNode.peerTarget(nodes[0].port),
                    listOf("M01", "M02", "M03"),
                    rosterEpoch = host.runtime.testRosterEpoch(sid),
                    reviewFacts = mapOf("M03" to id),
                ),
            )
            assertTrue(m02.runtime.testAdmissionReadyIsReady(sid, "M03"))
        } finally {
            hub2.intercept = null
            nodes.forEach { it.stop() }
        }
    }
}