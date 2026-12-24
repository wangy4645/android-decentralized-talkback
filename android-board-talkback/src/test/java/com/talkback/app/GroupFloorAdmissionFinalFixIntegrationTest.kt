package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalType
import com.talkback.core.ptt.PttState
import com.talkback.core.session.GroupRoomId
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.session.TalkbackSession
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupFloorAdmissionFinalFixIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val nodes = mutableListOf<TestTalkbackNode>()
    private var pendingNode: TestTalkbackNode? = null
    private lateinit var sid: String

    @After
    fun stop() {
        hub.intercept = null
        pendingNode?.stop()
        pendingNode = null
        nodes.forEach { it.stop() }
        nodes.clear()
    }

    @Test
    fun a12_factsRecoveryConvergesWithHealthyIce() {
        start(listOf("M01", "M02", "M03"), 50601)
        call(0, "F13-A12")
        readyMesh()
        connectAllIce()
        assertTrue(nodes.all { iceConnected(it, nodes.filter { peer -> peer != it }) })
        nodes.forEach { it.runtime.testConfigureSplitGroupAuthority("F13-A12", "M02", "M02") }
        val delayed = mutableListOf<() -> Unit>()
        hub.intercept = { target, envelope, from ->
            if (envelope.type == SignalType.GROUP_INVITE && envelope.payload.contains("\"sdp\"") &&
                !envelope.payload.contains("\"sdp\":\"\"")
            ) {
                delayed.add { hub.deliver(target, envelope, from) }
                true
            } else {
                false
            }
        }
        nodes[2].runtime.reconcileGroupMeshSync("F13-A12")
        coord(2).let { /* keep session live */ }
        requestResync(2)
        waitFor(2_000) {
            read(2) { it.localGroupFloorAdmission.state } == LocalFloorAdmissionState.PENDING ||
                delayed.isNotEmpty()
        }
        hub.intercept = null
        delayed.forEach { it.invoke() }
        delayed.clear()
        assertTrue(
            waitFor(8_000) {
                nodes.indices.forEach { nodes[it].runtime.reconcileGroupMeshSync("F13-A12") }
                connectAllIce()
                nodes.indices.all { active(it) }
            },
        )
        assertEquals(LocalFloorAdmissionState.ACTIVE, read(2) { it.localGroupFloorAdmission.state })
        assertTrue(iceConnected(nodes[2], listOf(nodes[0], nodes[1])))
        assertFalse(nodes.any { it.hasLog { line -> line.contains("REBUILD_PC") } })
    }

    @Test
    fun a13_ordinaryPeerAcceptDoesNotAdvanceAuthorityAdmission() {
        start(listOf("M01", "M02", "M03"), 50611)
        hub.intercept = { _, envelope, _ ->
            envelope.type == SignalType.GROUP_ACCEPT && envelope.from.moduleId.value == "M03" &&
                envelope.to?.moduleId?.value == "M01"
        }
        call(0, "F13-A13")
        assertTrue(waitFor(5_000) { read(2) { it.localGroupFloorAdmission.state } == LocalFloorAdmissionState.ACCEPT_SENT })
        val beforeId = read(2) { it.localGroupFloorAdmission.admissionId?.value }
        val beforeState = read(2) { it.localGroupFloorAdmission.state }
        nodes.forEach { it.runtime.reconcileGroupMeshSync("F13-A13") }
        Thread.sleep(400)
        assertEquals(beforeId, read(2) { it.localGroupFloorAdmission.admissionId?.value })
        assertEquals(beforeState, read(2) { it.localGroupFloorAdmission.state })
        assertNotEquals(LocalFloorAdmissionState.ACTIVE, read(2) { it.localGroupFloorAdmission.state })
        hub.intercept = null
        nodes.forEach { it.runtime.reconcileGroupMeshSync("F13-A13") }
        assertTrue(waitFor(6_000) { active(2) })
    }

    @Test
    fun a14_staleCallbackAfterSameRoomRebuildDoesNotAffectNewSession() {
        start(listOf("M01", "M02", "M03"), 50621)
        val channel = "F13-A14"
        call(0, channel)
        readyMesh()
        val firstTrace = read(0) { it.traceId }
        val delayed = mutableListOf<() -> Unit>()
        hub.intercept = { target, envelope, from ->
            if (envelope.type == SignalType.GROUP_ACCEPT) {
                delayed.add { hub.deliver(target, envelope, from) }
                true
            } else {
                false
            }
        }
        nodes[0].runtime.hangup(sid)
        nodes.forEach { it.runtime.hangup(sid) }
        waitFor(3_000) { nodes.all { it.runtime.activeSessionIds().isEmpty() } }
        hub.intercept = null
        call(0, channel)
        readyMesh()
        val newTrace = read(0) { it.traceId }
        val newId = read(2) { it.localGroupFloorAdmission.admissionId?.value }
        delayed.forEach { it.invoke() }
        Thread.sleep(300)
        assertEquals(GroupRoomId.forChannel(channel), sid)
        assertNotEquals(firstTrace, newTrace)
        assertEquals(newId, read(2) { it.localGroupFloorAdmission.admissionId?.value })
        assertTrue(waitFor(6_000) { nodes.indices.all { active(it) } })
    }

    @Test
    fun a15_ordinaryPeerBlockedAcceptRetriesAfterRecovery() {
        start(listOf("M01", "M02", "M03"), 50631)
        hub.intercept = { _, envelope, _ ->
            envelope.type == SignalType.GROUP_ACCEPT &&
                envelope.from.moduleId.value == "M03" &&
                envelope.to?.moduleId?.value == "M02"
        }
        call(0, "F13-A15")
        assertTrue(waitFor(6_000) { active(0) && active(1) && active(2) })
        hub.intercept = null
        nodes.forEach { it.runtime.reconcileGroupMeshSync("F13-A15") }
        connectAllIce()
        assertTrue(
            waitFor(8_000) {
                nodes.forEach { it.runtime.reconcileGroupMeshSync("F13-A15") }
                connectAllIce()
                iceConnected(nodes[1], listOf(nodes[2])) && iceConnected(nodes[2], listOf(nodes[1]))
            },
        )
        assertTrue(active(1) && active(2))
        assertTrue(
            nodes[2].hasLog { it.contains("GROUP_ACCEPT") } ||
                nodes[1].hasLog { it.contains("invite accepted") || it.contains("MESH") },
        )
    }

    @Test
    fun a16_m02FirstThenM01JoinsSwitchesAuthorityAndPtt() {
        val channel = "F13-A16"
        val initialPeers = TestTalkbackNode.allPeers(
            ModuleId("M02") to 50641,
            ModuleId("M03") to 50642,
            ModuleId("M04") to 50643,
        )
        val fullPeers = TestTalkbackNode.allPeers(
            ModuleId("M01") to 50640,
            ModuleId("M02") to 50641,
            ModuleId("M03") to 50642,
            ModuleId("M04") to 50643,
        )
        val m01 = TestTalkbackNode(
            RuntimeEnvironment.getApplication(),
            ModuleId("M01"),
            50640,
            hub,
            fullPeers,
            heartbeatIntervalMs = 450,
            cleanupIntervalMs = 650,
        )
        pendingNode = m01
        listOf("M02" to 50641, "M03" to 50642, "M04" to 50643).forEach { (id, port) ->
            nodes += TestTalkbackNode(
                RuntimeEnvironment.getApplication(),
                ModuleId(id),
                port,
                hub,
                initialPeers,
                heartbeatIntervalMs = 450,
                cleanupIntervalMs = 650,
            )
        }
        nodes.forEach { it.start() }
        val host = nodes[0]
        host.runtime.configureChannelMembership(channel, listOf("M02", "M03", "M04"))
        sid = requireNotNull(
            host.runtime.groupCall(
                host.localEndpoint,
                listOf(nodes[1].localEndpoint, nodes[2].localEndpoint),
                channel,
            ),
        )
        assertTrue(waitFor(8_000) { nodes.indices.all { active(it) } })
        connectAllIce()
        assertTrue(nodes.indices.all { read(it) { session -> session.localAdmissionBoundAuthorityModuleId } == "M02" })
        pendingNode = null
        nodes.add(0, m01)
        nodes.forEach { it.replaceDiscoveryPeers(fullPeers) }
        m01.start()
        nodes.forEach { it.refreshDiscovery() }
        nodes.forEach { it.runtime.configureChannelMembership(channel, listOf("M01", "M02", "M03", "M04")) }
        assertTrue(
            waitFor(20_000) {
                nodes.forEach { it.runtime.reconcileGroupMeshSync(channel) }
                connectReadyIce()
                nodes.forEach { it.runtime.testRebroadcastHello() }
                nodes.indices.all { active(it) } &&
                    nodes.indices.all {
                        read(it) { session -> session.localAdmissionBoundAuthorityModuleId } == "M02"
                    } &&
                    nodes.all { it.runtime.testGroupMemberModuleIds(sid).sorted() == listOf("M01", "M02", "M03", "M04") }
            },
        )
        assertTrue(
            waitFor(12_000) {
                nodes.forEach { it.runtime.reconcileGroupMeshSync(channel) }
                nodes.all { node ->
                    nodes.filter { it != node }.all { peer ->
                        node.runtime.testHasGroupEngine(peer.moduleId.value)
                    }
                }
            },
        )
        connectAllIce()
        nodes.forEach { node ->
            nodes.filter { it != node }.forEach { peer ->
                assertTrue(
                    "${node.moduleId.value}->${peer.moduleId.value}",
                    iceConnected(node, listOf(peer)),
                )
                assertTrue(
                    "${node.moduleId.value}->${peer.moduleId.value} engine",
                    node.runtime.testHasGroupEngine(peer.moduleId.value),
                )
            }
        }
        nodes.forEach { it.runtime.testRebroadcastHello() }
        assertTrue(
            waitFor(8_000) {
                nodes.forEach { it.runtime.reconcileGroupMeshSync(channel) }
                connectAllIce()
                nodes.forEach { it.runtime.testRebroadcastHello() }
                nodes.all { it.runtime.testGroupFloorControlObserved(sid) }
            },
        )
        nodes.forEach { node ->
            val pressed =
                waitFor(6_000) {
                    val state = node.runtime.pressPtt(sid)
                    state == PttState.REQUEST_FLOOR || state == PttState.TALK
                }
            assertTrue(
                "${node.moduleId.value} ptt blocked logs=" +
                    node.snapshotLogs().filter { it.contains("PTT_GATE") }.takeLast(8),
                pressed,
            )
            assertTrue(
                "${node.moduleId.value} talk timeout snap=" +
                    node.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid },
                waitFor(6_000) {
                    node.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }?.localPttState ==
                        PttState.TALK
                },
            )
            node.releasePtt(sid)
            assertTrue(
                "${node.moduleId.value} release timeout snaps=" +
                    nodes.joinToString { peer ->
                        val snap = peer.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }
                        "${peer.moduleId.value}:${snap?.localPttState}/${snap?.protocolFloorOwnerKey}"
                    },
                waitFor(6_000) {
                    nodes.all { peer ->
                        peer.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }
                            ?.protocolFloorOwnerKey == null
                    }
                },
            )
        }
        assertTrue(nodes.any { it.hasLog { line -> line.contains("M01") } })
        assertFalse(nodes.any { it.hasLog { line -> line.contains("REJECTED_MISMATCH") } })
        assertFalse(nodes.any { it.hasLog { line -> line.contains("ADMISSION_CYCLE_CONFLICT") } })
    }

    private fun start(ids: List<String>, basePort: Int) {
        val modules = ids.map { ModuleId(it) }
        val peers = TestTalkbackNode.allPeers(*modules.mapIndexed { i, m -> m to (basePort + i) }.toTypedArray())
        modules.forEachIndexed { i, module ->
            nodes += TestTalkbackNode(
                RuntimeEnvironment.getApplication(),
                module,
                basePort + i,
                hub,
                peers,
                heartbeatIntervalMs = 450,
                cleanupIntervalMs = 650,
            )
        }
        nodes.forEach { it.start() }
    }

    private fun call(host: Int, channel: String) {
        val h = nodes[host]
        h.runtime.configureChannelMembership(channel, nodes.map { it.moduleId.value })
        sid = requireNotNull(
            h.runtime.groupCall(h.localEndpoint, nodes.filter { it != h }.map { it.localEndpoint }, channel),
        )
    }

    private fun readyMesh() {
        assertTrue(waitFor(8_000) { nodes.indices.all { active(it) } })
    }

    private fun connectAllIce() {
        nodes.forEach { node ->
            nodes.filter { it != node }.forEach { peer ->
                node.runtime.simulateRemoteIceState(peer.moduleId.value, "CONNECTED")
            }
        }
        Thread.sleep(200)
    }

    private fun connectReadyIce() {
        nodes.forEach { node ->
            nodes.filter { it != node }.forEach { peer ->
                if (node.runtime.testHasGroupEngine(peer.moduleId.value)) {
                    node.runtime.simulateRemoteIceState(peer.moduleId.value, "CONNECTED")
                }
            }
        }
        Thread.sleep(200)
    }

    private fun iceConnected(node: TestTalkbackNode, peers: List<TestTalkbackNode>): Boolean =
        peers.all { node.runtime.qosSnapshotForModule(it.moduleId.value)?.iceState == "CONNECTED" }

    private fun requestResync(index: Int) {
        nodes[index].runtime.reconcileGroupMeshSync(nodes[index].runtime.sessionSnapshots().firstOrNull()?.channelId ?: return)
    }

    private fun coord(i: Int) =
        TalkbackRuntime::class.java.getDeclaredField("coordinator").apply { isAccessible = true }
            .get(nodes[i].runtime) as TalkbackCoordinator

    private fun <T> read(i: Int, f: (TalkbackSession) -> T): T? {
        val c = coord(i)
        val block: () -> T? = {
            val sessions =
                TalkbackCoordinator::class.java.getDeclaredField("sessions").apply { isAccessible = true }
                    .get(c) as Map<*, *>
            (sessions[sid] as? TalkbackSession)?.let(f)
        }
        return TalkbackCoordinator::class.java.getDeclaredMethod(
            "runOnCoordinatorSync",
            Function0::class.java,
        ).apply { isAccessible = true }.invoke(c, block) as T?
    }

    private fun active(i: Int) =
        read(i) { it.localGroupFloorAdmission.state == LocalFloorAdmissionState.ACTIVE } == true

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < deadline)
        return false
    }
}
