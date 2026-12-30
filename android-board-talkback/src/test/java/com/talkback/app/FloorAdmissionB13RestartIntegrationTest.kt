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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorAdmissionB13RestartIntegrationTest {

    private val hub = InMemorySignalingHub()
    private val channel = "CH-RESTART"
    private var nodes = mutableListOf<TestTalkbackNode>()

    @After
    fun tearDown() {
        hub.intercept = null
        nodes.forEach { it.stop() }
        nodes.clear()
    }

    private fun start(count: Int) {
        val ids = (1..count).map { ModuleId("M0$it") }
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

    private fun allActive(sid: String): Boolean =
        nodes.indices.all {
            nodes[it].runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE
        }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(80)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    @Test
    fun oldHigherEpochAfterFullRuntimeRestart_cannotPoisonRemoteAdmission() {
        start(4)
        val sid = call()
        assertTrue(waitFor(8_000) { allActive(sid) })
        val firstM03 = nodes[1].runtime.testActiveAdmissionId(sid, "M03")
        assertTrue(firstM03 != null)

        val delayed = LinkedBlockingQueue<() -> Unit>()
        hub.intercept = { port, msg, from ->
            if (port.port == 50302 &&
                msg.type == SignalType.GROUP_INVITE &&
                msg.payload.contains("floorAdmissionFacts") &&
                (GroupSessionPayload.decode(msg.payload)?.membershipSnapshot?.rosterEpoch ?: 0L) > 1L
            ) {
                delayed.add { hub.deliver(port, msg, from) }
                true
            } else {
                false
            }
        }
        nodes[0].runtime.testEvictGroupMemberAtomic(sid, "M04")
        assertTrue(nodes[0].runtime.testSendMembershipSnapshotInvite(sid, "M02"))
        val oldSnapshot = requireNotNull(delayed.poll(2, TimeUnit.SECONDS))

        nodes.forEach { it.stop() }
        nodes.clear()
        hub.intercept = null

        start(3)
        val newSid = call()
        assertEquals(sid, newSid)
        assertTrue(waitFor(8_000) { allActive(newSid) })
        nodes.forEach {
            it.runtime.testConfigureSplitGroupAuthority(channel, "M01", "M02")
        }
        val currentM03 = nodes[1].runtime.testActiveAdmissionId(newSid, "M03")
        assertTrue(currentM03 != null)
        assertNotEquals(firstM03, currentM03)
        val rosterBefore = nodes[1].runtime.testRosterEpoch(newSid)
        val floorBefore = nodes[1].runtime.testAuthorityBeliefModuleId(channel)

        oldSnapshot()
        Thread.sleep(200)
        nodes.forEach { it.runtime.reconcileGroupMeshSync(channel) }

        assertEquals(currentM03, nodes[1].runtime.testActiveAdmissionId(newSid, "M03"))
        assertEquals(rosterBefore, nodes[1].runtime.testRosterEpoch(newSid))
        assertEquals(floorBefore, nodes[1].runtime.testAuthorityBeliefModuleId(channel))
        assertTrue(
            nodes[1].hasLog { line ->
                line.contains("STALE_MEMBERSHIP_SNAPSHOT") ||
                    line.contains("ADMISSION_CYCLE_CONFLICT") ||
                    line.contains("local_admission_cycle_conflict") ||
                    line.contains("admission_facts_cycle_conflict") ||
                    line.contains("roster_ok_suppress_stale_piggyback_facts") ||
                    line.contains("floorAdmissionFactsIgnored")
            },
        )
    }
}