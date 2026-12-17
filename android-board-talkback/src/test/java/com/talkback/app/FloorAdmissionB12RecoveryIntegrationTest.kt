package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalType
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorAdmissionB12RecoveryIntegrationTest {

    private val hub = InMemorySignalingHub()
    private val nodes = mutableListOf<TestTalkbackNode>()

    @After
    fun stop() {
        hub.intercept = null
        nodes.forEach { it.stop() }
    }

    private fun startTwoNode() {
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
    }

    private fun call(): String {
        val host = nodes[0]
        host.runtime.configureChannelMembership("CH-B12", nodes.map { it.moduleId.value })
        return requireNotNull(
            host.runtime.groupCall(
                host.localEndpoint,
                listOf(nodes[1].localEndpoint),
                "CH-B12",
            )
        )
    }

    private fun ice() {
        nodes.forEach { node ->
            nodes.filter { it != node }.forEach {
                node.runtime.simulateRemoteIceState(it.moduleId.value, "CONNECTED")
            }
        }
    }

    private fun readLocalAdmission(index: Int): LocalFloorAdmissionState? {
        val sessionId = nodes[index].runtime.activeSessionIds().singleOrNull() ?: return null
        val coordinator =
            TalkbackRuntime::class.java.getDeclaredField("coordinator").apply { isAccessible = true }
                .get(nodes[index].runtime) as TalkbackCoordinator
        val block = {
            val sessions =
                TalkbackCoordinator::class.java.getDeclaredField("sessions").apply { isAccessible = true }
                    .get(coordinator) as Map<*, *>
            (sessions[sessionId] as? com.talkback.core.session.TalkbackSession)
                ?.localGroupFloorAdmission
                ?.state
        }
        @Suppress("UNCHECKED_CAST")
        return TalkbackCoordinator::class.java.getDeclaredMethod(
            "runOnCoordinatorSync",
            kotlin.jvm.functions.Function0::class.java,
        ).apply { isAccessible = true }.invoke(coordinator, block) as LocalFloorAdmissionState?
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            nodes.forEach { it.runtime.reconcileGroupMeshSync("CH-B12") }
            Thread.sleep(80)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    @Test
    fun loseFirstAdmissionSnapshot_recoversToActive() {
        startTwoNode()
        val lost = AtomicInteger()
        hub.intercept = { port, msg, _ ->
            port.port == 50302 &&
                msg.type == SignalType.GROUP_INVITE &&
                msg.payload.contains("floorAdmissionFacts") &&
                lost.incrementAndGet() == 1
        }
        call()
        assertTrue(
            "should drop first confirmation snapshot",
            waitFor(8_000) { lost.get() > 0 },
        )
        ice()
        assertTrue(
            "member should reach ACTIVE after snapshot loss",
            waitFor(12_000) { readLocalAdmission(1) == LocalFloorAdmissionState.ACTIVE }
        )
    }

    @Test
    fun loseFirstAccept_recoversToActive() {
        startTwoNode()
        val dropped = AtomicInteger()
        hub.intercept = { port, msg, _ ->
            port.port == 50301 && msg.type == SignalType.GROUP_ACCEPT && dropped.incrementAndGet() == 1
        }
        call()
        ice()
        assertTrue(
            "member should reach ACTIVE after accept loss",
            waitFor(12_000) { readLocalAdmission(1) == LocalFloorAdmissionState.ACTIVE }
        )
    }

    @Test
    fun fiveNode_outOfOrderAccept_allActive() {
        val ids = (1..5).map { ModuleId("M0$it") }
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
        val pending = ConcurrentHashMap<String, () -> Unit>()
        hub.intercept = { port, msg, from ->
            if (msg.type == SignalType.GROUP_ACCEPT && port.port == 50301) {
                pending.putIfAbsent(msg.from.moduleId.value) { hub.deliver(port, msg, from) }
                true
            } else {
                false
            }
        }
        val host = nodes[0]
        host.runtime.configureChannelMembership("CH-5", nodes.map { it.moduleId.value })
        requireNotNull(host.runtime.groupCall(host.localEndpoint, nodes.drop(1).map { it.localEndpoint }, "CH-5"))
        assertTrue(waitFor(5000) { pending.size == 4 })
        hub.intercept = null
        pending.toSortedMap(reverseOrder()).values.forEach { it() }
        ice()
        assertTrue(
            waitFor(8000) { nodes.indices.all { readLocalAdmission(it) == LocalFloorAdmissionState.ACTIVE } }
        )
    }
}