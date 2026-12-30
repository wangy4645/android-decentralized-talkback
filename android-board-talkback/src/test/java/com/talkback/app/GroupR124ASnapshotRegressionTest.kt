package com.talkback.app

import com.talkback.core.model.ModuleId
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** R1.2.4.2-A desk regressions (A01–A10). Gate: groupWifiRecoveryR1R2DeskOnly */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupR124ASnapshotRegressionTest {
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
        hub.intercept = { _, _, _ -> false }
        listOf(nodeM03, nodeM02, nodeM01).forEach { it.stop() }
    }

    @Test fun a01_bootstrapM01_nonemptyFacts() = bootstrapNonempty(nodeM01, "M01", true)

    @Test fun a02_bootstrapM03_nonemptyFacts() = bootstrapNonempty(nodeM03, "M03", true)

    @Test fun a03_bootstrapM01_healthyControl() = bootstrapNonempty(nodeM01, "M01", false)

    @Test fun a04_w11_rosterBelowFactsWatermark() = w11AtRosterEpoch(7L)

    @Test fun a05_w11_rosterEqualFactsWatermark() = w11AtRosterEpoch(9L)

    @Test fun a06_w11_rosterAboveFactsWatermark() = w11AtRosterEpoch(10L)

    @Test fun a07_oldSnapshotWithLocalStaleId_blocksRoster() {
        val ch = "CH-A07"
        val sid = "grp:$ch"
        hub.intercept = { _, _, _ -> true }
        val rt = nodeM02.runtime
        val members = listOf("M01", "M02", "M03")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", members, rosterEpoch = 1L)
        assertTrue(rt.testEnsureHostSelfActive(sid))
        val current = requireNotNull(rt.testActiveAdmissionId(sid, "M02"))
        val stale = java.util.UUID.randomUUID().toString()
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                ch,
                sid,
                TestTalkbackNode.peerTarget(50011),
                members,
                3L,
                reviewFacts = mapOf("M02" to stale),
            ),
        )
        assertEquals(1L, rt.testRosterEpoch(sid))
        assertEquals(current, rt.testActiveAdmissionId(sid, "M02"))
    }

    @Test fun a09_lowEpochMatchingConfirm_restoresActive() {
        val ch = "CH-A09"
        val sid = "grp:$ch"
        hub.intercept = { _, _, _ -> true }
        val rt = nodeM02.runtime
        val members = listOf("M01", "M02", "M03")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", members, rosterEpoch = 3L)
        rt.testConfigureSplitGroupAuthority(ch, "M01", "M01")
        assertTrue(rt.testEnsureHostSelfActive(sid))
        val localId = requireNotNull(rt.testActiveAdmissionId(sid, "M02"))
        assertTrue(rt.testSimulateAcceptSentAdmission(sid, localId))
        assertEquals(LocalFloorAdmissionState.ACCEPT_SENT, rt.testLocalFloorAdmissionState(sid))
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                ch,
                sid,
                TestTalkbackNode.peerTarget(50011),
                members,
                1L,
                reviewFacts = mapOf("M02" to localId),
            ),
        )
        assertEquals(3L, rt.testRosterEpoch(sid))
        assertEquals(LocalFloorAdmissionState.ACTIVE, rt.testLocalFloorAdmissionState(sid))
    }

    @Test fun a10_lowEpochWrongConfirm_staysAcceptSent() {
        val ch = "CH-A10"
        val sid = "grp:$ch"
        hub.intercept = { _, _, _ -> true }
        val rt = nodeM02.runtime
        val members = listOf("M01", "M02", "M03")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", members, rosterEpoch = 3L)
        rt.testConfigureSplitGroupAuthority(ch, "M01", "M01")
        assertTrue(rt.testEnsureHostSelfActive(sid))
        val localId = requireNotNull(rt.testActiveAdmissionId(sid, "M02"))
        assertTrue(rt.testSimulateAcceptSentAdmission(sid, localId))
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                ch,
                sid,
                TestTalkbackNode.peerTarget(50011),
                members,
                1L,
                reviewFacts = mapOf("M02" to java.util.UUID.randomUUID().toString()),
            ),
        )
        assertEquals(LocalFloorAdmissionState.ACCEPT_SENT, rt.testLocalFloorAdmissionState(sid))
        assertEquals(3L, rt.testRosterEpoch(sid))
    }

    private fun bootstrapNonempty(node: TestTalkbackNode, self: String, unconfirmed: Boolean) {
        val ch = "CH-BOOT-$self"
        val sid = "grp:$ch"
        hub.intercept = { _, _, _ -> true }
        val rt = node.runtime
        val peers = if (self == "M01") listOf("M01", "M02", "M03") else listOf("M03", "M04")
        val incoming = if (self == "M01") peers else listOf("M02", "M03", "M04")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, self, peers, rosterEpoch = 1L)
        assertTrue(rt.testEnsureHostSelfActive(sid))
        if (unconfirmed) assertTrue(rt.testSimulateLocalMembershipBootstrapDrift(sid))
        val m02Adm = java.util.UUID.randomUUID().toString()
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M02",
                ch,
                sid,
                TestTalkbackNode.peerTarget(50012),
                incoming,
                7L,
                reviewFacts = mapOf("M02" to m02Adm),
            ),
        )
        assertEquals(if (unconfirmed) 7L else 1L, rt.testRosterEpoch(sid))
        assertEquals(if (unconfirmed) "M02" else self, rt.testAuthorityBeliefModuleId(ch))
    }

    private fun w11AtRosterEpoch(rosterEpoch: Long) {
        val ch = "CH-W11-$rosterEpoch"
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
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", ch, sid, member, before, 6L, reviewFacts = prev))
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
        val newer = before + "M05"
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                ch,
                sid,
                member,
                newer,
                rosterEpoch,
                reviewFacts = prev,
            ),
        )
        assertEquals(newer, rt.testGroupMemberModuleIds(sid).sorted())
        assertEquals(rosterEpoch, rt.testRosterEpoch(sid))
        assertEquals(fresh, rt.testActiveAdmissionId(sid, "M04"))
        assertEquals("M03", rt.testFloorAdmissionFactsAuthorityModuleId(sid))
        assertEquals(9L, rt.testFloorAdmissionFactsEpochWatermark(sid))
    }
}