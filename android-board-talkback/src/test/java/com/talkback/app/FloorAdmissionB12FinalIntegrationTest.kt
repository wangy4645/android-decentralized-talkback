package com.talkback.app

import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalType
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorAdmissionB12FinalIntegrationTest {

    private val hub = InMemorySignalingHub()
    private val nodes = mutableListOf<TestTalkbackNode>()
    private val channel = "CH-B12F"

    @After
    fun stop() {
        hub.intercept = null
        nodes.forEach {
            it.runtime.testSetFloorAdmissionResyncDisabled(false)
            it.stop()
        }
        nodes.clear()
    }

    private fun startThreeNode() {
        val ids = listOf(ModuleId("M01"), ModuleId("M02"), ModuleId("M03"))
        val peers = TestTalkbackNode.allPeers(*ids.mapIndexed { i, m -> m to (50301 + i) }.toTypedArray())
        ids.forEachIndexed { i, m ->
            nodes += TestTalkbackNode(
                RuntimeEnvironment.getApplication(),
                m,
                50301 + i,
                hub,
                peers,
                heartbeatIntervalMs = 450,
                cleanupIntervalMs = 650,
            )
        }
        nodes.forEach { it.start() }
    }

    private fun call(): String {
        val host = nodes[0]
        host.runtime.configureChannelMembership(channel, nodes.map { it.moduleId.value })
        return requireNotNull(
            host.runtime.groupCall(
                host.localEndpoint,
                nodes.drop(1).map { it.localEndpoint },
                channel,
            ),
        )
    }

    private fun ice() {
        nodes.forEach { node ->
            nodes.filter { it != node }.forEach {
                node.runtime.simulateRemoteIceState(it.moduleId.value, "CONNECTED")
            }
        }
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            nodes.forEach { it.runtime.reconcileGroupMeshSync(channel) }
            Thread.sleep(80)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    private fun allActive(sid: String): Boolean =
        nodes.indices.all {
            nodes[it].runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE
        }

    @Test
    fun twoDelayedSnapshotsAfterE4_cannotRestoreOldRemoteAdmission() {
        startThreeNode()
        val sid = call()
        assertTrue(waitFor(8_000) { allActive(sid) })
        val firstM03 = nodes[0].runtime.testActiveAdmissionId(sid, "M03")
        assertTrue(firstM03 != null)

        val delayed = LinkedBlockingQueue<() -> Unit>()
        hub.intercept = { port, msg, from ->
            if (port.port == 50302 &&
                msg.type == SignalType.GROUP_INVITE &&
                msg.payload.contains("floorAdmissionFacts")
            ) {
                delayed.add { hub.deliver(port, msg, from) }
                true
            } else {
                false
            }
        }
        assertTrue(nodes[0].runtime.testSendMembershipSnapshotInvite(sid, "M02"))
        assertTrue(nodes[0].runtime.testSendMembershipSnapshotInvite(sid, "M02"))
        val old1 = requireNotNull(delayed.poll(2, TimeUnit.SECONDS))
        val old2 = requireNotNull(delayed.poll(2, TimeUnit.SECONDS))
        hub.intercept = null

        nodes[2].runtime.testDropLocalGroupSession(sid)
        assertTrue(nodes[2].waitForLog { it.contains("TEST_DROP_LOCAL_GROUP_SESSION") })
        nodes[0].runtime.testEvictGroupMemberAtomic(sid, "M03")
        nodes[2].refreshDiscovery()
        assertTrue(
            waitFor(12_000) {
                nodes[0].hasLog { it.contains("GROUP_E4_REJOIN_INVITE_ISSUED") } &&
                    nodes[0].hasLog { it.contains("GROUP_E4_REJOIN_ADMISSION_COMMITTED") }
            },
        )
        assertTrue(waitFor(8_000) { nodes[2].runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE })
        val currentM03 = nodes[0].runtime.testActiveAdmissionId(sid, "M03")
        assertTrue(currentM03 != null)
        assertNotEquals(firstM03, currentM03)

        old1()
        old2()
        Thread.sleep(200)
        nodes.forEach { it.runtime.reconcileGroupMeshSync(channel) }

        assertEquals(currentM03, nodes[1].runtime.testActiveAdmissionId(sid, "M03"))
    }

    @Test
    fun splitAuthority_lostAccept_recoversViaMembershipAuthority() {
        startThreeNode()
        val dropped = AtomicInteger()
        hub.intercept = { port, msg, _ ->
            port.port == 50301 &&
                msg.from.moduleId.value == "M03" &&
                msg.type == SignalType.GROUP_ACCEPT &&
                dropped.incrementAndGet() == 1
        }
        val sid = call()
        assertTrue(waitFor(4_000) { dropped.get() > 0 })
        hub.intercept = null
        nodes.forEach {
            it.runtime.testConfigureSplitGroupAuthority(channel, anchorModuleId = "M01", floorAuthorityModuleId = "M02")
        }
        ice()
        assertTrue(
            "M03 should reach ACTIVE via membership-authority accept resend",
            waitFor(12_000) {
                nodes.forEach { it.runtime.reconcileGroupMeshSync(channel) }
                nodes[2].runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE
            },
        )
        assertTrue(
            nodes[0].runtime.testActiveAdmissionId(sid, "M03") != null &&
                nodes[0].runtime.testActiveAdmissionId(sid, "M03") ==
                nodes[2].runtime.testActiveAdmissionId(sid, "M03"),
        )
    }

    @Test
    fun duplicateAccept_withFreshEnvelope_republishesConfirmation() {
        val m01 = ModuleId("M01")
        val m02 = ModuleId("M02")
        val peers = TestTalkbackNode.allPeers(m01 to 50301, m02 to 50302)
        nodes += TestTalkbackNode(
            RuntimeEnvironment.getApplication(),
            m01,
            50301,
            hub,
            peers,
            heartbeatIntervalMs = 450,
            cleanupIntervalMs = 650,
        )
        nodes += TestTalkbackNode(
            RuntimeEnvironment.getApplication(),
            m02,
            50302,
            hub,
            peers,
            heartbeatIntervalMs = 450,
            cleanupIntervalMs = 650,
        )
        nodes.forEach { it.start() }
        nodes.forEach { it.runtime.testSetFloorAdmissionResyncDisabled(true) }
        val acceptNonces = LinkedHashSet<String>()
        var firstAcceptPayload: String? = null
        val snapshots = AtomicInteger()
        hub.intercept = { port, msg, _ ->
            when {
                msg.type == SignalType.GROUP_RESYNC_REQUEST -> true
                port.port == 50302 &&
                    msg.type == SignalType.GROUP_INVITE &&
                    msg.payload.contains("floorAdmissionFacts") ->
                    snapshots.incrementAndGet() == 1
                port.port == 50301 && msg.type == SignalType.GROUP_ACCEPT -> {
                    if (firstAcceptPayload == null) {
                        firstAcceptPayload = msg.payload
                    } else {
                        assertEquals(firstAcceptPayload, msg.payload)
                    }
                    acceptNonces.add(msg.nonce)
                    false
                }
                else -> false
            }
        }
        val sid = call()
        assertTrue(waitFor(4_000) { snapshots.get() > 0 })
        ice()
        assertTrue(
            waitFor(12_000) {
                nodes[1].runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE
            },
        )
        assertTrue("duplicate accept retries", acceptNonces.size >= 2)
    }
}