package com.talkback.app

import com.talkback.core.discovery.ModulePresence
import com.talkback.core.model.HelloPayload
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.ptt.PttState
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

/** R1.2.4.2-B2.3-A: three-node succession business closure. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupR124B2ClosureIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val nodes = mutableListOf<TestTalkbackNode>()
    private lateinit var peers: List<ModulePresence>
    private lateinit var sid: String
    private lateinit var ch: String
    private var helloTs = 0L

    @After fun stop() {
        hub.intercept = null
        nodes.forEach { it.stop() }
        nodes.clear()
    }

    private fun start(ids: List<String>, basePort: Int) {
        val modules = ids.map { ModuleId(it) }
        peers = TestTalkbackNode.allPeers(*modules.mapIndexed { i, m -> m to (basePort + i) }.toTypedArray())
        modules.forEachIndexed { i, module ->
            nodes +=
                TestTalkbackNode(
                    RuntimeEnvironment.getApplication(),
                    module,
                    basePort + i,
                    hub,
                    peers,
                    heartbeatIntervalMs = 450,
                    cleanupIntervalMs = 650,
                    moduleStaleMs = 1_500L,
                )
        }
        nodes.forEach { it.start() }
        helloTs = System.currentTimeMillis()
    }

    private fun call(channel: String) {
        ch = channel
        val host = nodes[0]
        val ids = nodes.map { it.moduleId.value }
        host.runtime.configureChannelMembership(ch, ids)
        sid =
            requireNotNull(
                host.runtime.groupCall(host.localEndpoint, nodes.drop(1).map { it.localEndpoint }, ch),
            )
        assertTrue(waitFor { nodes.all { it.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE } })
        assertTrue(
            waitFor {
                nodes.all { node ->
                    ids.all { member -> node.runtime.testActiveAdmissionId(sid, member) != null }
                }
            },
        )
        assertTrue(waitFor(12_000) { maintain(); remainingMediaReady() })
    }

    private fun node(id: String) = nodes.first { it.moduleId.value == id }

    private fun waitFor(ms: Long = 12_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < end)
        return false
    }

    private fun nextHelloTs(): Long {
        helloTs = maxOf(helloTs + 1L, System.currentTimeMillis())
        return helloTs
    }

    private fun deliverHelloRevokeReady(receiver: TestTalkbackNode, sender: TestTalkbackNode) {
        val payloadJson =
            """{"moduleId":"${sender.moduleId.value}","endpoints":[],"channelId":"$ch",""" +
                """"membershipSessionId":"$sid","membershipSessionType":"GROUP",""" +
                """"onlineSinceMs":3000,"senderActiveAdmissionId":null}"""
        deliverHelloJson(receiver, sender, nextHelloTs(), payloadJson)
    }

    private fun deliverHelloJson(receiver: TestTalkbackNode, sender: TestTalkbackNode, ts: Long, payloadJson: String) {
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

    private fun leaveModule(moduleId: String) {
        val leaving = node(moduleId)
        nodes.remove(leaving)
        leaving.stop()
        peers = peers.filter { it.moduleId.value != moduleId }
        nodes.forEach {
            it.replaceDiscoveryPeers(peers)
            it.refreshDiscovery()
        }
        nodes.forEach {
            it.runtime.simulateRemoteIceState(moduleId, "FAILED")
            it.runtime.testEvictGroupMember(sid, moduleId)
        }
        Thread.sleep(2_000)
        maintain()
    }

    private fun maintain() {
        nodes.forEach { it.refreshDiscovery() }
        nodes.forEach { it.runtime.reconcileGroupMeshSync(ch) }
        nodes.forEach { node ->
            nodes.filter { it != node }.forEach { peer ->
                if (node.runtime.testHasGroupEngine(peer.moduleId.value)) {
                    node.runtime.simulateRemoteIceState(peer.moduleId.value, "CONNECTED")
                }
            }
        }
        nodes.forEach { it.runtime.testRebroadcastHello() }
        Thread.sleep(150)
    }

    private fun remainingMediaReady(): Boolean =
        nodes.all { node ->
            val remotes = nodes.filter { it != node }
            remotes.all { peer -> node.runtime.testHasGroupEngine(peer.moduleId.value) } &&
                remotes.all { peer -> node.runtime.qosSnapshotForModule(peer.moduleId.value)?.iceState == "CONNECTED" } &&
                node.runtime.isChannelMediaReady(ch)
        }

    private fun assertAuthority(expected: String) {
        nodes.forEach { n ->
            assertTrue(
                "${n.moduleId.value} authority=${n.runtime.testAuthorityBeliefModuleId(ch)}",
                waitFor {
                    maintain()
                    n.runtime.testAuthorityBeliefModuleId(ch) == expected
                },
            )
        }
    }

    private fun startTalking(n: TestTalkbackNode) {
        val ready =
            waitFor(10_000) {
                maintain()
                n.runtime.testGroupFloorControlObserved(sid) && remainingMediaReady()
            }
        if (!ready) throw AssertionError(diag(n, "floor/media not ready"))
        n.pressPtt(sid)
        val talking =
            waitFor(8_000) {
                maintain()
                pttState(n) == PttState.TALK && n.runtime.testIsSessionCapturing(sid)
            }
        if (!talking) throw AssertionError(diag(n, "talk timeout"))
    }

    private fun releaseAndIdle(n: TestTalkbackNode) {
        n.releasePtt(sid)
        assertTrue(
            "${n.moduleId.value} release timeout",
            waitFor(8_000) {
                maintain()
                nodes.all { floorOwner(it) == null }
            },
        )
    }

    private fun pttState(n: TestTalkbackNode): PttState? =
        n.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }?.localPttState

    private fun floorOwner(n: TestTalkbackNode): String? =
        n.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }?.protocolFloorOwnerKey

    private fun diag(n: TestTalkbackNode, why: String): String {
        val peersDiag =
            nodes.filter { it != n }.joinToString { peer ->
                val id = peer.moduleId.value
                "$id engine=${n.runtime.testHasGroupEngine(id)} ice=${n.runtime.qosSnapshotForModule(id)?.iceState}"
            }
        val gates = synchronized(n.logs) { n.logs.filter { it.contains("PTT_GATE") }.takeLast(6) }
        return "$why ${n.moduleId.value} ptt=${pttState(n)} cap=${n.runtime.testIsSessionCapturing(sid)} " +
            "auth=${n.runtime.testAuthorityBeliefModuleId(ch)} localAuth=${n.runtime.testLocalIsFloorAuthority(sid)} " +
            "adm=${n.runtime.testLocalFloorAdmissionState(sid)} floor=${n.runtime.testGroupFloorControlObserved(sid)} " +
            "media=${n.runtime.isChannelMediaReady(ch)} peers=[$peersDiag] gates=$gates"
    }

    private fun m02AcceptSentThenM01Leaves() {
        val m02 = node("M02")
        val m03 = node("M03")
        val m02Id = requireNotNull(m02.runtime.testActiveAdmissionId(sid, "M02"))
        assertTrue(m02.runtime.testSimulateAcceptSentAdmission(sid, m02Id))
        assertEquals(LocalFloorAdmissionState.ACCEPT_SENT, m02.runtime.testLocalFloorAdmissionState(sid))
        assertTrue(
            waitFor(8_000) {
                maintain()
                !m03.runtime.testAdmissionReadyIsReady(sid, "M02")
            },
        )
        leaveModule("M01")
        assertTrue(
            waitFor(15_000) {
                maintain()
                m03.runtime.testLocalIsFloorAuthority(sid) &&
                    m02.runtime.testAuthorityBeliefModuleId(ch) == "M03" &&
                    m03.runtime.testAuthorityBeliefModuleId(ch) == "M03"
            },
        )
        assertFalse(m02.runtime.testLocalIsFloorAuthority(sid))
    }

    @Test fun b04_divergentHistoricalFacts_convergeOnAuthorityWatermark() {
        val ch = "CH-B04"
        val sid = "grp:$ch"
        val peers =
            TestTalkbackNode.allPeers(
                ModuleId("M01") to 51001,
                ModuleId("M02") to 51012,
                ModuleId("M03") to 51013,
            )
        val n02 =
            TestTalkbackNode(RuntimeEnvironment.getApplication(), ModuleId("M02"), 51012, hub, peers)
        n02.start()
        try {
            hub.intercept = { _, _, _ -> true }
            val rt = n02.runtime
            val members = listOf("M01", "M02", "M03", "M04")
            rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", members, rosterEpoch = 3L)
            rt.testConfigureSplitGroupAuthority(ch, "M01", "M03")
            val id3 = UUID.randomUUID().toString()
            val stale = UUID.randomUUID().toString()
            val fresh = UUID.randomUUID().toString()
            assertTrue(
                rt.testInjectMembershipSnapshotInvite(
                    "M01",
                    ch,
                    sid,
                    TestTalkbackNode.peerTarget(51001),
                    members,
                    6L,
                    reviewFacts = mapOf("M03" to id3, "M04" to stale),
                ),
            )
            assertTrue(
                rt.testInjectMembershipSnapshotInvite(
                    "M03",
                    ch,
                    sid,
                    TestTalkbackNode.peerTarget(51013),
                    members,
                    9L,
                    reviewFacts = mapOf("M03" to id3, "M04" to fresh),
                ),
            )
            assertEquals(fresh, rt.testActiveAdmissionId(sid, "M04"))
            assertEquals(9L, rt.testFloorAdmissionFactsEpochWatermark(sid))
        } finally {
            hub.intercept = null
            n02.stop()
        }
    }

    @Test fun b071_healthySuccessor_remainingMembersTalk() {
        start(listOf("M01", "M02", "M03"), 51101)
        call("CH-B071")
        leaveModule("M01")
        assertTrue(
            waitFor(15_000) {
                maintain()
                node("M02").runtime.testLocalIsFloorAuthority(sid)
            },
        )
        assertAuthority("M02")
        assertTrue(waitFor(12_000) { maintain(); remainingMediaReady() })
        startTalking(node("M02"))
        releaseAndIdle(node("M02"))
        startTalking(node("M03"))
        releaseAndIdle(node("M03"))
    }

    @Test fun b072_m02Unconfirmed_m03TakesOverAndTalks() {
        start(listOf("M01", "M02", "M03"), 51111)
        call("CH-B072")
        m02AcceptSentThenM01Leaves()
        assertEquals(LocalFloorAdmissionState.ACTIVE, node("M03").runtime.testLocalFloorAdmissionState(sid))
        assertTrue(node("M03").runtime.testLocalIsFloorAuthority(sid))
        assertTrue(waitFor(12_000) { maintain(); remainingMediaReady() })
        startTalking(node("M03"))
        releaseAndIdle(node("M03"))
    }

    @Test fun b073_m02RecoversActive_stillBelievesM03() {
        start(listOf("M01", "M02", "M03"), 51121)
        call("CH-B073")
        val m02 = node("M02")
        val m02Id = requireNotNull(m02.runtime.testActiveAdmissionId(sid, "M02"))
        m02AcceptSentThenM01Leaves()
        val recovered =
            waitFor(25_000) {
                maintain()
                m02.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE &&
                    m02.runtime.testLocalAdmissionId(sid) == m02Id
            }
        if (!recovered) {
            val resync = synchronized(m02.logs) {
                m02.logs.filter { it.contains("FLOOR_ADMISSION_RESYNC") || it.contains("REUSED_ACCEPT") }.takeLast(8)
            }
            throw AssertionError(
                "M02 recover failed state=${m02.runtime.testLocalFloorAdmissionState(sid)} " +
                    "id=${m02.runtime.testLocalAdmissionId(sid)} expect=$m02Id logs=$resync",
            )
        }
        assertEquals("M03", m02.runtime.testAuthorityBeliefModuleId(ch))
        assertFalse(m02.runtime.testLocalIsFloorAuthority(sid))
        assertTrue(node("M03").runtime.testLocalIsFloorAuthority(sid))
    }

    @Test fun b074_afterRecovery_bidirectionalPtt() {
        start(listOf("M01", "M02", "M03"), 51131)
        call("CH-B074")
        val m02 = node("M02")
        val m03 = node("M03")
        m02AcceptSentThenM01Leaves()
        assertTrue(
            waitFor(25_000) {
                maintain()
                m02.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE
            },
        )
        assertEquals("M03", m02.runtime.testAuthorityBeliefModuleId(ch))
        assertTrue(waitFor(12_000) { maintain(); remainingMediaReady() })
        startTalking(m03)
        releaseAndIdle(m03)
        startTalking(m02)
        releaseAndIdle(m02)
    }

    @Test fun b06_m01RejoinAfterSuccessor_doesNotSeizeFloor() {
        start(listOf("M01", "M02", "M03"), 51021)
        call("CH-B06")
        val fullPeers = peers
        m02AcceptSentThenM01Leaves()
        assertAuthority("M03")
        val m01 =
            TestTalkbackNode(
                RuntimeEnvironment.getApplication(),
                ModuleId("M01"),
                51021,
                hub,
                fullPeers,
                heartbeatIntervalMs = 450,
                cleanupIntervalMs = 650,
                moduleStaleMs = 1_500L,
            )
        nodes.add(0, m01)
        peers = fullPeers
        nodes.forEach { it.replaceDiscoveryPeers(fullPeers) }
        m01.start()
        nodes.forEach { it.runtime.configureChannelMembership(ch, listOf("M01", "M02", "M03")) }
        assertTrue(waitFor(25_000) { maintain(); m01.runtime.testAuthorityBeliefModuleId(ch) == "M03" })
        assertAuthority("M03")
        assertFalse(m01.runtime.testLocalIsFloorAuthority(sid))
    }
}