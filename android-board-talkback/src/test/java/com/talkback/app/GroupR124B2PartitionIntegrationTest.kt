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
import com.talkback.core.ptt.PttState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/** R1.2.4.2-B2 partition / HELLO asymmetry (B09). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupR124B2PartitionIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val nodes = mutableListOf<TestTalkbackNode>()
    private lateinit var peers: List<ModulePresence>
    private lateinit var sid: String
    private lateinit var ch: String
    private var partitioned: (TestTalkbackNode, TestTalkbackNode) -> Boolean = { _, _ -> false }
    private val failedEdges = mutableSetOf<String>()
    private var helloTs = 0L

    @After
    fun stop() {
        hub.intercept = null
        partitioned = { _, _ -> false }
        failedEdges.clear()
        nodes.forEach { it.stop() }
        nodes.clear()
    }

    private fun start(modules: List<String>, basePort: Int) {
        peers =
            TestTalkbackNode.allPeers(
                *modules.mapIndexed { i, m -> ModuleId(m) to (basePort + i) }.toTypedArray(),
            )
        modules.forEachIndexed { i, module ->
            nodes +=
                TestTalkbackNode(
                    RuntimeEnvironment.getApplication(),
                    ModuleId(module),
                    basePort + i,
                    hub,
                    peers,
                    heartbeatIntervalMs = 450,
                    cleanupIntervalMs = 650,
                    moduleStaleMs = 1_500L,
                )
        }
        nodes.forEach { it.start() }
    }

    private fun call(channel: String) {
        ch = channel
        helloTs = System.currentTimeMillis()
        val host = nodes[0]
        val ids = nodes.map { it.moduleId.value }
        host.runtime.configureChannelMembership(ch, ids)
        sid =
            requireNotNull(
                host.runtime.groupCall(host.localEndpoint, nodes.drop(1).map { it.localEndpoint }, ch),
            )
        assertTrue(waitFor(10_000) { nodes.all { it.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE } })
        assertTrue(
            waitFor(10_000) {
                nodes.all { node -> ids.all { member -> node.runtime.testActiveAdmissionId(sid, member) != null } }
            },
        )
    }

    private fun node(id: String) = nodes.first { it.moduleId.value == id }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    private fun deliverHelloRevokeReady(receiver: TestTalkbackNode, sender: TestTalkbackNode, ts: Long) {
        val payloadJson =
            """{"moduleId":"${sender.moduleId.value}","endpoints":[],"channelId":"$ch",""" +
                """"membershipSessionId":"$sid","membershipSessionType":"GROUP",""" +
                """"onlineSinceMs":3000,"senderActiveAdmissionId":null}"""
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
                onlineSinceMs = 3_000L,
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

    private fun maintain() {
        nodes.forEach { it.refreshDiscovery() }
        nodes.forEach { it.runtime.reconcileGroupMeshSync(ch) }
        nodes.forEach { node ->
            nodes.filter { it != node }.forEach { peer ->
                val edge = node.moduleId.value + ">" + peer.moduleId.value
                val mutuallyRostered =
                    peer.moduleId.value in node.runtime.testGroupMemberModuleIds(sid) &&
                        node.moduleId.value in peer.runtime.testGroupMemberModuleIds(sid)
                if (!partitioned(node, peer) && mutuallyRostered) {
                    failedEdges.remove(edge)
                    if (node.runtime.testHasGroupEngine(peer.moduleId.value)) {
                        node.runtime.simulateRemoteIceState(peer.moduleId.value, "CONNECTED")
                    }
                } else if (node.runtime.testHasGroupEngine(peer.moduleId.value) && failedEdges.add(edge)) {
                    node.runtime.simulateRemoteIceState(peer.moduleId.value, "FAILED")
                }
            }
        }
        nodes.forEach { it.runtime.testRebroadcastHello() }
        Thread.sleep(150)
    }

    private fun nextHelloTs(): Long {
        helloTs = maxOf(helloTs + 1L, System.currentTimeMillis())
        return helloTs
    }

    @Test fun b09a_asymmetricHelloDrop_thenMerge_convergesM03Authority() {
        start(listOf("M01", "M02", "M03"), 50801)
        call("CH-B09A")
        val m02 = node("M02")
        val m03 = node("M03")
        val m02Id = requireNotNull(m02.runtime.testActiveAdmissionId(sid, "M02"))
        assertTrue(m02.runtime.testSimulateAcceptSentAdmission(sid, m02Id))
        deliverHelloRevokeReady(m03, m02, nextHelloTs())
        deliverHelloRevokeReady(node("M01"), m02, nextHelloTs())
        val m03Port = m03.port
        hub.intercept = { target, msg, from ->
            target.port == m02.port && from.localPort == m03Port && msg.type == SignalType.HELLO
        }
        deliverHello(m02, m03, nextHelloTs())
        deliverHello(m03, m02, nextHelloTs())
        val m01 = node("M01")
        nodes.remove(m01)
        m01.stop()
        peers = peers.filter { it.port != m01.port }
        nodes.forEach {
            it.replaceDiscoveryPeers(peers)
            it.refreshDiscovery()
        }
        nodes.forEach {
            it.runtime.simulateRemoteIceState("M01", "FAILED")
            it.runtime.testEvictGroupMember(sid, "M01")
        }
        Thread.sleep(2_000)
        hub.intercept = null
        deliverHello(m02, m03, nextHelloTs())
        deliverHello(m03, m02, nextHelloTs())
        assertTrue(
            waitFor(12_000) {
                maintain()
                m02.runtime.testAdmissionReadyIsReady(sid, "M03")
            },
        )
        m03.runtime.testReconcileGroupFloorAuthority(sid, "test_b09a")
        m02.runtime.testReconcileGroupFloorAuthority(sid, "test_b09a")
        maintain()
        assertTrue(waitFor(15_000) { maintain(); m03.runtime.testLocalIsFloorAuthority(sid) })
        assertEquals("M03", m03.runtime.testAuthorityBeliefModuleId(ch))
        assertTrue(waitFor(12_000) { maintain(); m02.runtime.testAuthorityBeliefModuleId(ch) == "M03" })
    }

    @Test fun b09b_partitionMinority_withoutEligibleActive_noWrongTakeover() {
        start(listOf("M01", "M02", "M03"), 50811)
        call("CH-B09B")
        val m02 = node("M02")
        val m03 = node("M03")
        val m02Id = requireNotNull(m02.runtime.testActiveAdmissionId(sid, "M02"))
        val m03Id = requireNotNull(m03.runtime.testActiveAdmissionId(sid, "M03"))
        assertTrue(m02.runtime.testSimulateAcceptSentAdmission(sid, m02Id))
        assertTrue(m03.runtime.testSimulateAcceptSentAdmission(sid, m03Id))
        val portsA = setOf(node("M01").port, m02.port)
        hub.intercept = { target, _, fromChannel ->
            (target.port in portsA) != (fromChannel.localPort in portsA)
        }
        partitioned = { a, b -> (a.port in portsA) != (b.port in portsA) }
        nodes.forEach { n ->
            n.replaceDiscoveryPeers(peers.filter { (it.port in portsA) == (n.port in portsA) })
        }
        Thread.sleep(2_000)
        maintain()
        assertEquals("M01", m03.runtime.testAuthorityBeliefModuleId(ch))
        assertNull(m03.runtime.testResolveFloorAuthoritySuccessor(sid))
        hub.intercept = null
        partitioned = { _, _ -> false }
        nodes.forEach { it.replaceDiscoveryPeers(peers) }
        maintain()
        val converged =
            waitFor(15_000) {
                maintain()
                val beliefs = nodes.map { it.runtime.testAuthorityBeliefModuleId(ch) }
                beliefs.distinct().size == 1 && beliefs.all { it == "M01" }
            }
        assertTrue(converged)
        assertFalse(m03.runtime.testLocalIsFloorAuthority(sid))
    }

    @Test fun b09c_partitionMinorMemberAcceptSent_cannotWinAuthorityOnMerge() {
        start(listOf("M01", "M02", "M03"), 50821)
        call("CH-B09C")
        val m02 = node("M02")
        val m03 = node("M03")
        val m02Id = requireNotNull(m02.runtime.testActiveAdmissionId(sid, "M02"))
        assertTrue(m02.runtime.testSimulateAcceptSentAdmission(sid, m02Id))
        val sideA = setOf("M01")
        partitionSide(sideA)
        val split =
            waitFor(50_000) {
                maintain()
                m03.runtime.testGroupMemberModuleIds(sid).none { it == "M01" } &&
                    m03.runtime.testLocalIsFloorAuthority(sid) &&
                    !m02.runtime.testLocalIsFloorAuthority(sid)
            }
        assertTrue(
            "partition split m03members=${m03.runtime.testGroupMemberModuleIds(sid)} " +
                "m03auth=${m03.runtime.testLocalIsFloorAuthority(sid)} " +
                "m02auth=${m02.runtime.testLocalIsFloorAuthority(sid)}",
            split,
        )
        mergePartitions()
        val merged =
            waitFor(50_000) {
                maintain()
                nodes.map { it.runtime.testAuthorityBeliefModuleId(ch) }.distinct().size == 1 &&
                    nodes.none { it.moduleId.value == "M02" && it.runtime.testLocalIsFloorAuthority(sid) }
            }
        if (!merged) dumpAuthorityLogs()
        assertTrue(
            "merge beliefs=" + nodes.map { it.moduleId.value to it.runtime.testAuthorityBeliefModuleId(ch) } +
                " roster=" + nodes.map { it.moduleId.value to it.runtime.testGroupMemberModuleIds(sid).sorted() } +
                " local=" + nodes.map { it.moduleId.value to it.runtime.testLocalIsFloorAuthority(sid) } +
                " adm=" + nodes.map { it.moduleId.value to it.runtime.testLocalFloorAdmissionState(sid) } +
                " ice=" + nodes.map { n ->
                    n.moduleId.value to nodes.filter { it != n }.map { peer ->
                        peer.moduleId.value + ":" + n.runtime.testHasGroupEngine(peer.moduleId.value) +
                            "/" + n.runtime.qosSnapshotForModule(peer.moduleId.value)?.iceState
                    }
                },
            merged,
        )
        assertFalse(m02.runtime.testLocalIsFloorAuthority(sid))
    }

    @Test fun b09d_staleFloorHelloFromRetiredAuthority_doesNotSplitGroup() {
        start(listOf("M01", "M02", "M03"), 50831)
        call("CH-B09D")
        val m01 = node("M01")
        val m02 = node("M02")
        val m03 = node("M03")
        val m02Id = requireNotNull(m02.runtime.testActiveAdmissionId(sid, "M02"))
        assertTrue(m02.runtime.testSimulateAcceptSentAdmission(sid, m02Id))
        deliverHelloRevokeReady(m03, m02, nextHelloTs())
        deliverHello(m02, m03, nextHelloTs())
        deliverHello(m03, m02, nextHelloTs())
        val captured = java.util.concurrent.atomic.AtomicReference<SignalEnvelope?>()
        hub.intercept = { target, msg, _ ->
            if (msg.type == SignalType.HELLO && msg.from.moduleId.value == "M01" && target.port == m03.port) {
                captured.set(msg)
            }
            false
        }
        assertTrue(waitFor(5_000) { maintain(); captured.get() != null })
        hub.intercept = null
        nodes.remove(m01)
        m01.stop()
        peers = peers.filter { it.moduleId.value != "M01" }
        nodes.forEach {
            it.replaceDiscoveryPeers(peers)
            it.runtime.simulateRemoteIceState("M01", "FAILED")
            it.runtime.testEvictGroupMember(sid, "M01")
        }
        node("M03").runtime.testReconcileGroupFloorAuthority(sid, "test_b09d")
        node("M02").runtime.testReconcileGroupFloorAuthority(sid, "test_b09d")
        assertTrue(waitFor(15_000) { maintain(); node("M03").runtime.testLocalIsFloorAuthority(sid) })
        val stale = requireNotNull(captured.get()).copy(
            timestampMs = System.currentTimeMillis(),
            nonce = UUID.randomUUID().toString(),
            signature = "",
        )
        m03.runtime.testDeliverHello(
            stale.copy(signature = SignalSecurity.sign(stale, "test-secret")),
            PeerTarget(TestTalkbackNode.TEST_HOST, m01.port),
        )
        maintain()
        assertEquals("M03", m03.runtime.testAuthorityBeliefModuleId(ch))
        assertTrue(m03.runtime.testLocalIsFloorAuthority(sid))
        assertFalse(m03.runtime.testIsSessionCapturing(sid))
    }

    @Test fun b09e1_dualPartition_formsTwoWorkingAuthorities() {
        prepareDualPartition()
        startTalking(node("M01"))
        startTalking(node("M03"))
    }

    @Test fun b09e2_dualPartition_mergeConvergesUniqueAuthority() {
        prepareDualPartition()
        mergePartitions()
        val merged =
            waitFor(50_000) {
                maintain()
                val beliefs = nodes.map { it.runtime.testAuthorityBeliefModuleId(ch) }.distinct()
                beliefs.size == 1 &&
                    beliefs.firstOrNull()?.isNotBlank() == true &&
                    nodes.count { it.runtime.testLocalIsFloorAuthority(sid) } == 1 &&
                    nodes.all { it.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE }
            }
        if (!merged) dumpAuthorityLogs()
        assertTrue(
            "merge beliefs=" + nodes.map { it.moduleId.value to it.runtime.testAuthorityBeliefModuleId(ch) } +
                " roster=" + nodes.map { it.moduleId.value to it.runtime.testGroupMemberModuleIds(sid).sorted() } +
                " local=" + nodes.map { it.moduleId.value to it.runtime.testLocalIsFloorAuthority(sid) } +
                " ice=" + nodes.map { n ->
                    n.moduleId.value to nodes.filter { it != n }.map { peer ->
                        peer.moduleId.value + ":" + n.runtime.testHasGroupEngine(peer.moduleId.value) +
                            "/" + n.runtime.qosSnapshotForModule(peer.moduleId.value)?.iceState
                    }
                },
            merged,
        )
    }

    @Test fun b09e3_afterMerge_formerMinorityMemberTalks() {
        prepareDualPartition()
        mergePartitions()
        assertTrue(
            waitFor(50_000) {
                maintain()
                nodes.map { it.runtime.testAuthorityBeliefModuleId(ch) }.distinct().size == 1 &&
                    nodes.all { it.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE }
            },
        )
        assertTrue(
            waitFor(12_000) {
                maintain()
                nodes.all { it.runtime.isChannelMediaReady(ch) }
            },
        )
        startTalking(node("M04"))
        startTalking(node("M05"))
    }

    private fun prepareDualPartition() {
        start(listOf("M01", "M02", "M03", "M04", "M05"), 50841)
        call("CH-B09E")
        val sideA = setOf("M01", "M02")
        partitionSide(sideA)
        val dual =
            waitFor(50_000) {
                maintain()
                node("M03").runtime.testGroupMemberModuleIds(sid).none { it == "M01" } &&
                    node("M01").runtime.testLocalIsFloorAuthority(sid) &&
                    node("M03").runtime.testLocalIsFloorAuthority(sid)
            }
        assertTrue(
            "dual authority membersM03=${node("M03").runtime.testGroupMemberModuleIds(sid)} " +
                "local=" + nodes.map { it.moduleId.value to it.runtime.testLocalIsFloorAuthority(sid) },
            dual,
        )
    }

    private fun partitionSide(sideA: Set<String>) {
        val portsA = nodes.filter { it.moduleId.value in sideA }.map { it.port }.toSet()
        hub.intercept = { target, _, from -> (target.port in portsA) != (from.localPort in portsA) }
        partitioned = { a, b -> (a.port in portsA) != (b.port in portsA) }
        nodes.forEach { n ->
            n.replaceDiscoveryPeers(peers.filter { (it.port in portsA) == (n.port in portsA) })
        }
        assertTrue(
            waitFor(20_000) {
                maintain()
                nodes.any { node ->
                    nodes.any { peer -> partitioned(node, peer) }
                }
            },
        )
    }

    private fun mergePartitions() {
        hub.intercept = null
        partitioned = { _, _ -> false }
        failedEdges.clear()
        nodes.forEach { it.replaceDiscoveryPeers(peers) }
        maintain()
    }

    private fun dumpAuthorityLogs() {
        nodes.forEach { n ->
            val lines =
                synchronized(n.logs) {
                    n.logs.filter {
                        it.contains("FLOOR_AUTHORITY") ||
                            it.contains("partition_merge") ||
                            it.contains("MERGE") ||
                            it.contains("RECONNECT") ||
                            it.contains("invite") ||
                            it.contains("INVITE") ||
                            it.contains("retiredAuthority") ||
                            it.contains("ALREADY_GROUP_CONNECTED") ||
                            it.contains("rejoin")
                    }.takeLast(40)
                }
            java.io.File("build/b09e-${n.moduleId.value}.log").writeText(lines.joinToString("\n"))
        }
    }

    private fun startTalking(n: TestTalkbackNode) {
        val floorReady =
            waitFor(8_000) {
                maintain()
                n.runtime.testGroupFloorControlObserved(sid)
            }
        assertTrue(pttDiag(n, "floor"), floorReady)
        n.pressPtt(sid)
        val talking =
            waitFor(6_000) {
                maintain()
                val snap = n.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }
                snap?.localPttState == PttState.TALK && n.runtime.testIsSessionCapturing(sid)
            }
        assertTrue(pttDiag(n, "talk"), talking)
        n.releasePtt(sid)
    }

    private fun pttDiag(n: TestTalkbackNode, why: String): String {
        val snap = n.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }
        val peersDiag =
            nodes.filter { it != n }.joinToString { peer ->
                val id = peer.moduleId.value
                "$id engine=${n.runtime.testHasGroupEngine(id)} ice=${n.runtime.qosSnapshotForModule(id)?.iceState}"
            }
        val gates = synchronized(n.logs) { n.logs.filter { it.contains("PTT_GATE") }.takeLast(6) }
        return "$why ${n.moduleId.value} ptt=${snap?.localPttState} cap=${n.runtime.testIsSessionCapturing(sid)} " +
            "auth=${n.runtime.testAuthorityBeliefModuleId(ch)} localAuth=${n.runtime.testLocalIsFloorAuthority(sid)} " +
            "adm=${n.runtime.testLocalFloorAdmissionState(sid)} floor=${n.runtime.testGroupFloorControlObserved(sid)} " +
            "media=${n.runtime.isChannelMediaReady(ch)} roster=${n.runtime.testGroupMemberModuleIds(sid).sorted()} " +
            "peers=[$peersDiag] gates=$gates"
    }
}