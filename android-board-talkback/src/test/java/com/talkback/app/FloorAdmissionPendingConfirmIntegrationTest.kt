package com.talkback.app

import com.talkback.core.model.GroupSessionPayload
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

/** R124-01: same authority — old high-epoch snapshot after restart must not poison recovery. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorAdmissionPendingConfirmIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val ns = mutableListOf<TestTalkbackNode>()
    private val ch = "G-A12"
    private lateinit var sid: String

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
        sid = requireNotNull(
            h.runtime.groupCall(
                h.localEndpoint,
                ns.filter { it != h }.map { it.localEndpoint },
                ch,
            ),
        )
    }

    @After
    fun stop() {
        hub.intercept = null
        ns.forEach { it.stop() }
        ns.clear()
    }

    private fun active(i: Int) =
        ns[i].runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val d = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < d)
        return false
    }

    @Test
    fun r124_01_oldHigherEpochAfterRestart_doesNotBlockActiveRecovery() {
        start(4)
        call()
        assertTrue(waitFor(3_000) { ns.indices.all { active(it) } })
        val first = ns[1].runtime.testActiveAdmissionId(sid, "M03")
        val oldSid = sid
        val q = LinkedBlockingQueue<() -> Unit>()
        hub.intercept = { p, m, c ->
            if (p.port == 50302 &&
                m.type == SignalType.GROUP_INVITE &&
                m.payload.contains("floorAdmissionFacts") &&
                (GroupSessionPayload.decode(m.payload)?.membershipSnapshot?.rosterEpoch ?: 0L) > 1L
            ) {
                q.add { hub.deliver(p, m, c) }
                true
            } else {
                false
            }
        }
        ns[0].runtime.testEvictGroupMemberAtomic(sid, "M04")
        assertTrue(ns[0].runtime.testSendMembershipSnapshotInvite(sid, "M02"))
        val old = requireNotNull(q.poll(1, TimeUnit.SECONDS))
        stop()
        ns.clear()

        val confirmations = LinkedBlockingQueue<() -> Unit>()
        hub.intercept = { p, m, c ->
            if (p.port == 50302 &&
                m.type == SignalType.GROUP_INVITE &&
                m.payload.contains("floorAdmissionFacts")
            ) {
                confirmations.add { hub.deliver(p, m, c) }
                true
            } else {
                false
            }
        }
        start(3)
        call()
        assertTrue(
            waitFor(3_000) {
                active(2) &&
                    ns[1].runtime.testLocalFloorAdmissionState(sid) ==
                    LocalFloorAdmissionState.ACCEPT_SENT &&
                    confirmations.size >= 1 &&
                    ns[0].runtime.testActiveAdmissionId(sid, "M02") != null
            },
        )
        ns.forEach {
            it.runtime.testConfigureSplitGroupAuthority(ch, "M01", "M01")
        }
        val current = ns[0].runtime.testActiveAdmissionId(sid, "M03")
        assertNotEquals(first, current)
        assertEquals(oldSid, sid)
        val rosterBefore = ns[1].runtime.testRosterEpoch(sid)

        hub.intercept = null
        old()
        Thread.sleep(125)
        assertTrue(
            ns[1].hasLog { line ->
                line.contains("STALE_MEMBERSHIP_SNAPSHOT") ||
                    line.contains("ADMISSION_CYCLE_CONFLICT") ||
                    line.contains("local_admission_cycle_conflict") ||
                    line.contains("admission_facts_cycle_conflict") ||
                    line.contains("roster_ok_suppress_stale_piggyback_facts") ||
                    line.contains("floorAdmissionFactsIgnored")
            },
        )
        assertEquals(rosterBefore, ns[1].runtime.testRosterEpoch(sid))

        while (confirmations.isNotEmpty()) {
            confirmations.poll()?.invoke()
        }
        repeat(2) {
            assertTrue(ns[0].runtime.testSendMembershipSnapshotInvite(sid, "M02"))
            Thread.sleep(100)
        }
        assertTrue(waitFor(3_000) { active(1) })
        assertEquals(current, ns[1].runtime.testActiveAdmissionId(sid, "M03"))
    }
}