package com.talkback.app

import com.talkback.core.model.ModuleId
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * R1.2.4 admission / membership authority boundary probes (7 cases).
 * Gate: groupWifiRecoveryR1R2DeskOnly
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupR124AdmissionAuthorityBoundaryTest {
    private val m01 = ModuleId("M01")
    private val m02 = ModuleId("M02")
    private val m03 = ModuleId("M03")
    private val hub = InMemorySignalingHub()
    private lateinit var nodeM01: TestTalkbackNode
    private lateinit var nodeM02: TestTalkbackNode
    private lateinit var nodeM03: TestTalkbackNode

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val peers = TestTalkbackNode.allPeers(
            m01 to 50011,
            m02 to 50012,
            m03 to 50013,
        )
        nodeM01 = TestTalkbackNode(context, m01, 50011, hub, peers)
        nodeM02 = TestTalkbackNode(context, m02, 50012, hub, peers)
        nodeM03 = TestTalkbackNode(context, m03, 50013, hub, peers)
        listOf(nodeM01, nodeM02, nodeM03).forEach { it.start() }
    }

    @After
    fun tearDown() {
        listOf(nodeM03, nodeM02, nodeM01).forEach { it.stop() }
    }

    @Test
    fun arch123_restartM01_electedM02() = drift(nodeM01, "M01", true)

    @Test
    fun arch123_restartM03_electedM02() = drift(nodeM03, "M03", true)

    @Test
    fun arch123_M01_healthyControl() = drift(nodeM01, "M01", false)

    @Test
    fun arch123_restartM01_bootstrapUnconfirmedFlags() {
        val ch = "CH-BOOT-FLAGS-M01"
        val sid = "grp:$ch"
        hub.intercept = { _, _, _ -> true }
        val rt = nodeM01.runtime
        val peers = listOf("M01", "M02", "M03")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", peers, rosterEpoch = 1L)
        assertTrue(rt.testEnsureHostSelfActive(sid))
        assertTrue(rt.testSimulateLocalMembershipBootstrapDrift(sid))
        val mark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M02",
                ch,
                sid,
                TestTalkbackNode.peerTarget(50012),
                peers,
                7L,
            ),
        )
        logsSince(nodeM01, mark)
            .filter {
                it.contains("snapshotIgnored") ||
                    it.contains("snapshotApplied") ||
                    it.contains("FLOOR_AUTHORITY")
            }
        assertEquals(7L, rt.testRosterEpoch(sid))
        assertEquals("M02", rt.testAuthorityBeliefModuleId(ch))
    }

    @Test
    fun arch123_W11_nonemptyMembershipFacts() = splitSequence(sendFacts = true)

    @Test
    fun arch123_W11_emptyControl() = splitSequence(sendFacts = false)

    @Test
    fun arch123_W09_sameValuesNewWriter() = writerSwitch(change = false)

    @Test
    fun arch123_W09_changedValuesControl() = writerSwitch(change = true)

    private fun drift(node: TestTalkbackNode, self: String, unconfirmed: Boolean) {
        val ch = "CH-BOOT" + self
        val sid = "grp:$ch"
        hub.intercept = { _, _, _ -> true }
        val rt = node.runtime
        val peers = if (self == "M01") listOf("M01", "M02", "M03") else listOf("M03", "M04")
        val incoming = if (self == "M01") peers else listOf("M02", "M03", "M04")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, self, peers, rosterEpoch = 1L)
        assertTrue(rt.testEnsureHostSelfActive(sid))
        assertEquals(self, rt.testAuthorityBeliefModuleId(ch))
        assertEquals(LocalFloorAdmissionState.ACTIVE, rt.testLocalFloorAdmissionState(sid))
        if (unconfirmed) assertTrue(rt.testSimulateLocalMembershipBootstrapDrift(sid))
        val mark = synchronized(node.logs) { node.logs.size }
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M02",
                ch,
                sid,
                TestTalkbackNode.peerTarget(50012),
                incoming,
                7L,
            ),
        )
        logsSince(node, mark)
            .filter {
                it.contains("snapshotIgnored") ||
                    it.contains("snapshotApplied") ||
                    it.contains("FLOOR_AUTHORITY")
            }
        assertEquals(if (unconfirmed) 7L else 1L, rt.testRosterEpoch(sid))
        assertEquals(if (unconfirmed) "M02" else self, rt.testAuthorityBeliefModuleId(ch))
    }

    private fun splitSequence(sendFacts: Boolean) {
        val ch = "CH-SPLIT"
        val sid = "grp:$ch"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val before = listOf("M01", "M02", "M03", "M04")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", before)
        rt.testConfigureSplitGroupAuthority(ch, "M01", "M03")
        val member = TestTalkbackNode.peerTarget(50011)
        val floor = TestTalkbackNode.peerTarget(50013)
        val id3 = java.util.UUID.randomUUID().toString()
        val old = java.util.UUID.randomUUID().toString()
        val fresh = java.util.UUID.randomUUID().toString()
        val prev = mapOf("M03" to id3, "M04" to old)
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                ch,
                sid,
                member,
                before,
                6L,
                reviewFacts = prev,
            ),
        )
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M03",
                ch,
                sid,
                floor,
                before,
                9L,
                reviewFacts = mapOf("M03" to id3, "M04" to fresh),
            ),
        )
        assertEquals(fresh, rt.testActiveAdmissionId(sid, "M04"))
        assertEquals(9L, rt.testFloorAdmissionFactsEpochWatermark(sid))
        assertEquals("M03", rt.testFloorAdmissionFactsAuthorityModuleId(sid))
        assertEquals("M03", rt.testAuthorityBeliefModuleId(ch))
        val newer = before + "M05"
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                ch,
                sid,
                member,
                newer,
                7L,
                reviewFacts = if (sendFacts) prev else emptyMap(),
            ),
        )
        assertEquals(newer, rt.testGroupMemberModuleIds(sid).sorted())
        assertEquals(7L, rt.testRosterEpoch(sid))
        assertEquals("M03", rt.testAuthorityBeliefModuleId(ch))
        assertEquals(fresh, rt.testActiveAdmissionId(sid, "M04"))
        assertEquals("M03", rt.testFloorAdmissionFactsAuthorityModuleId(sid))
        assertEquals(9L, rt.testFloorAdmissionFactsEpochWatermark(sid))
    }

    private fun writerSwitch(change: Boolean) {
        val ch = "CH-SWITCH"
        val sid = "grp:$ch"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val members = listOf("M01", "M02", "M03")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", members)
        val id = java.util.UUID.randomUUID().toString()
        val next = if (change) java.util.UUID.randomUUID().toString() else id
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                ch,
                sid,
                TestTalkbackNode.peerTarget(50011),
                members,
                6L,
                reviewFacts = mapOf("M03" to id),
            ),
        )
        assertEquals(6L, rt.testFloorAdmissionFactsEpochWatermark(sid))
        rt.testConfigureSplitGroupAuthority(ch, "M03", "M03")
        repeat(2) {
            assertTrue(
                rt.testInjectMembershipSnapshotInvite(
                    "M03",
                    ch,
                    sid,
                    TestTalkbackNode.peerTarget(50013),
                    members,
                    2L,
                    reviewFacts = mapOf("M03" to next),
                ),
            )
        }
        assertEquals(2L, rt.testRosterEpoch(sid))
        assertEquals(next, rt.testActiveAdmissionId(sid, "M03"))
        assertEquals("M03", rt.testFloorAdmissionFactsAuthorityModuleId(sid))
        assertEquals(2L, rt.testFloorAdmissionFactsEpochWatermark(sid))
    }

    private fun logsSince(node: TestTalkbackNode, mark: Int): List<String> =
        synchronized(node.logs) { node.logs.drop(mark) }
}