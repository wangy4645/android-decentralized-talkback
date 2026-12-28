package com.talkback.app

import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.FloorPayload
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.ptt.PttState
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.session.TalkbackSession
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorPr4ReviewIntegrationTest {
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

    fun ready() {
        start(3)
        call()
        assertTrue(waitFor(6500) { ns.forEach { it.runtime.reconcileGroupMeshSync(ch) }; ns.indices.all { active(it) } })
        ns.forEach { it.runtime.testForceGroupAnchorTopology(ch) }
        connectGroupAnchorIce(ns[0], ns[1], ns[2], ch)
        ns.forEach { n -> ns.filter { it != n }.forEach { n.runtime.simulateRemoteIceState(it.moduleId.value, "CONNECTED") } }
    }

    fun deliverTo(i: Int, type: SignalType, payload: FloorPayload) {
        val msg =
            TalkbackCoordinator::class.java.getDeclaredMethod(
                "buildSignedEnvelope",
                SignalType::class.java,
                com.talkback.core.model.EndpointAddress::class.java,
                com.talkback.core.model.EndpointAddress::class.java,
                String::class.java,
                String::class.java,
            ).apply { isAccessible = true }
                .invoke(coord(0), type, ns[0].localEndpoint, ns[i].localEndpoint, sid, payload.encode()) as SignalEnvelope
        hub.deliver(TestTalkbackNode.peerTarget(50301 + i), msg, ns[0].channel)
        read(i) { it.ptt.state }
    }

    @Test
    fun denyWithoutRequestVersion_keepsPending() {
        ready()
        ns[0].pressPtt(sid)
        assertTrue(waitFor(2000) { ns[0].runtime.testIsSessionCapturing(sid) })
        ns[2].runtime.upsertLocalEndpoint(
            ns[2].localEndpoint.endpointId,
            "Dispatch",
            true,
            EndpointPriority.DISPATCH,
        )
        Thread.sleep(200)
        hub.intercept = { p, m, _ -> p.port == 50303 && m.type == SignalType.FLOOR_GRANTED }
        ns[2].runtime.pressPtt(sid, EndpointPriority.DISPATCH)
        assertTrue(waitFor(2500) { read(2) { it.ptt.state } == PttState.REQUEST_FLOOR })
        val pending = read(2) { it.floorOwner.pendingRequest() }
        assertNotNull(pending)
        val deny =
            FloorPayload(
                floorVersion = pending!!.requestVersion,
                floorEpoch = pending.requestEpoch,
                priority = EndpointPriority.NORMAL,
                requesterKey = ns[2].localEndpoint.key,
                requestVersion = null,
                admissionId = pending.admissionId,
            )
        deliverTo(2, SignalType.FLOOR_DENY, deny)
        Thread.sleep(120)
        assertEquals(pending.requestVersion, read(2) { it.floorOwner.pendingRequest() }?.requestVersion)
        assertEquals(PttState.REQUEST_FLOOR, read(2) { it.ptt.state })
        hub.intercept = null
    }

    @Test
    fun releaseBeforeLateGrant_doesNotCapture() {
        ready()
        ns[2].runtime.upsertLocalEndpoint(
            ns[2].localEndpoint.endpointId,
            "Dispatch",
            true,
            EndpointPriority.DISPATCH,
        )
        Thread.sleep(200)
        ns[0].pressPtt(sid)
        assertTrue(waitFor(2000) { ns[0].runtime.testIsSessionCapturing(sid) })
        val grants = LinkedBlockingQueue<SignalEnvelope>()
        hub.intercept = { p, m, _ ->
            if (p.port == 50303 && m.type == SignalType.FLOOR_GRANTED) {
                grants.add(m)
                true
            } else {
                false
            }
        }
        ns[2].runtime.pressPtt(sid, EndpointPriority.DISPATCH)
        assertTrue(waitFor(1500) { read(2) { it.ptt.state } == PttState.REQUEST_FLOOR })
        ns[2].releasePtt(sid)
        val grant = requireNotNull(grants.poll(800, java.util.concurrent.TimeUnit.MILLISECONDS))
        ns[2].channel.deliver(grant, TestTalkbackNode.peerTarget(50301))
        Thread.sleep(200)
        assertFalse(ns[2].runtime.testIsSessionCapturing(sid))
    }
}