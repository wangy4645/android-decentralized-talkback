package com.talkback.app

import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.session.TalkbackSession
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorRuntimeRestartIntegrationTest {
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
                    cleanupIntervalMs = 650
                )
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
            Function0::class.java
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

  fun rawReady() {
        start(3)
        call()
        assertTrue(
            "active",
            waitFor(7000) {
                ns.forEach { it.runtime.reconcileGroupMeshSync(ch) }
                ns.indices.all { active(it) }
            }
        )
        ns.forEach { it.runtime.testForceGroupAnchorTopology(ch) }
        connectGroupAnchorIce(ns[0], ns[1], ns[2], ch)
        ice()
    }

    @Test
    fun sameEpochRestart_staleHelloDoesNotBlockPtt() {
        rawReady()
        val before = ns[2].runtime.testActiveAdmissionId(sid, "M03")
        val prevSid = sid
        ns[0].pressPtt(sid)
        assertTrue("initial", waitFor(1500) { ns[0].runtime.testIsSessionCapturing(sid) })
        val saves = LinkedBlockingQueue<SignalEnvelope>()
        hub.intercept = { p, m, _ ->
            p.port == 50303 && m.type == SignalType.HELLO && m.from.moduleId.value == "M01" &&
                m.payload.contains("M01-E01") && saves.add(m)
        }
        ns[0].runtime.testRebroadcastHello()
        val msg = requireNotNull(saves.poll(1200, TimeUnit.MILLISECONDS))
        ns.forEach { it.stop() }
        ns.clear()
        start(3)
        call()
        assertEquals(prevSid, sid)
        assertTrue(
            "restart",
            waitFor(6000) {
                ns.forEach { it.runtime.reconcileGroupMeshSync(ch) }
                ns.indices.all { active(it) }
            }
        )
        val after = ns[2].runtime.testActiveAdmissionId(sid, "M03")
        assertNotEquals(before, after)
        read(2) { it.groupFloorControlObservedAdmissionId }?.let { assertEquals(after, it) }
        assertNull(read(2) { it.floor.owner() })
        ns[2].channel.deliver(msg, TestTalkbackNode.peerTarget(50301))
        Thread.sleep(120)
        read(2) { it.groupFloorControlObservedAdmissionId }?.let { assertEquals(after, it) }
        assertNull(read(2) { it.floor.owner() })
        hub.intercept = null
        ns[0].runtime.testRebroadcastHello()
        Thread.sleep(600)
        assertNull(read(2) { it.floor.owner() })
        ice()
        Thread.sleep(300)
        ns[2].pressPtt(sid)
        Thread.sleep(160)
        val blocked = ns[2].hasLog { it.contains("silent-return-owner") }
        assertFalse("phantom holder blocks new PTT", blocked)
    }
}