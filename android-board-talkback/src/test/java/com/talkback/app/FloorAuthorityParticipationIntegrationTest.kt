package com.talkback.app

import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.PttState
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.session.TalkbackSession
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorAuthorityParticipationIntegrationTest {
    val hub = InMemorySignalingHub()
    val ns = mutableListOf<TestTalkbackNode>()
    lateinit var sid: String
    val ch = "G-A12"

    fun start(n: Int) {
        val ids = (1..n).map { ModuleId("M0$it") }
        val peers = TestTalkbackNode.allPeers(*ids.mapIndexed { i, m -> m to (50301 + i) }.toTypedArray())
        ids.forEachIndexed { i, m ->
            ns.add(
                TestTalkbackNode(
                    RuntimeEnvironment.getApplication(),
                    m,
                    50301 + i,
                    hub,
                    peers,
                    heartbeatIntervalMs = 450,
                    cleanupIntervalMs = 650,
                ),
            )
        }
        ns.forEach { it.start() }
    }

    fun call(host: Int = 0) {
        val h = ns[host]
        h.runtime.configureChannelMembership(ch, ns.map { it.moduleId.value })
        sid = requireNotNull(h.runtime.groupCall(h.localEndpoint, ns.filter { it != h }.map { it.localEndpoint }, ch))
    }

    @After
    fun stop() {
        hub.intercept = null
        ns.forEach { it.stop() }
    }

    fun coord(i: Int) =
        TalkbackRuntime::class.java.getDeclaredField("coordinator").apply { isAccessible = true }
            .get(ns[i].runtime) as TalkbackCoordinator

    fun <T> read(i: Int, f: (TalkbackSession) -> T): T? {
        val c = coord(i)
        val block: () -> T? = {
            val m =
                TalkbackCoordinator::class.java.getDeclaredField("sessions").apply { isAccessible = true }
                    .get(c) as Map<*, *>
            (m[sid] as? TalkbackSession)?.let(f)
        }
        return TalkbackCoordinator::class.java.getDeclaredMethod(
            "runOnCoordinatorSync",
            Function0::class.java,
        ).apply { isAccessible = true }.invoke(c, block) as T?
    }

    fun active(i: Int) = read(i) { it.localGroupFloorAdmission.state == LocalFloorAdmissionState.ACTIVE } == true

    fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val d = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < d)
        return false
    }

    fun ice() {
        ns.forEach { n -> ns.filter { it != n }.forEach { n.runtime.simulateRemoteIceState(it.moduleId.value, "CONNECTED") } }
    }

    fun ready() {
        start(3)
        call()
        assertTrue(waitFor(6500) { ns.forEach { it.runtime.reconcileGroupMeshSync(ch) }; ns.indices.all { active(it) } })
        ns.forEach { it.runtime.testForceGroupAnchorTopology(ch) }
        connectGroupAnchorIce(ns[0], ns[1], ns[2], ch)
        ice()
    }

    fun registerDispatch(i: Int) {
        ns[i].runtime.upsertLocalEndpoint(ns[i].localEndpoint.endpointId, "Dispatch", true, EndpointPriority.DISPATCH)
        Thread.sleep(200)
    }

    @Test
    fun authorityLocalDeny_clearsPendingAndToken() {
        ready()
        registerDispatch(0)
        registerDispatch(2)
        coord(2).onPttPressed(sid, EndpointPriority.DISPATCH)
        assertTrue(waitFor(2000) { ns[2].runtime.testIsSessionCapturing(sid) })
        coord(0).onPttPressed(sid, EndpointPriority.DISPATCH)
        assertTrue(waitFor(2500) { read(0) { it.ptt.state } == PttState.IDLE })
        assertNull(read(0) { it.floorOwner.pendingRequest() })
    }

    @Test
    fun authorityLocalVictim_receivesPreemptionNotice() {
        ready()
        registerDispatch(2)
        ns[0].pressPtt(sid)
        assertTrue(waitFor(2000) { ns[0].runtime.testIsSessionCapturing(sid) })
        coord(2).onPttPressed(sid, EndpointPriority.DISPATCH)
        assertTrue(waitFor(2500) { ns[2].runtime.testIsSessionCapturing(sid) })
        Thread.sleep(180)
        assertTrue(ns[0].runtime.consumeFloorPreempted(sid))
    }
}