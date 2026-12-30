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

/** R1.2.4.2-B0: split admission authority low-epoch local confirmation only. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupR124B0SplitLocalConfirmIntegrationTest {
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
        val peers =
            TestTalkbackNode.allPeers(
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

    @Test fun b11_sameAuthorityLowEpochMatching_confirmsLocal() = runCase("M01", "M01", true, 1L, true)

    @Test fun b11_splitAuthorityLowEpochMatching_confirmsLocal() = runCase("M03", "M03", true, 1L, true)

    @Test fun b11_splitAuthorityLowEpochWrong_rejects() = runCase("M03", "M03", false, 1L, false)

    @Test fun b11_splitAuthorityNonWriter_rejects() = runCase("M03", "M01", true, 1L, false)

    @Test fun b11_splitAuthorityEqualEpochMatching_confirmsViaFactsPath() = runCase("M03", "M03", true, 3L, true)

    private fun runCase(
        floor: String,
        sender: String,
        match: Boolean,
        epoch: Long,
        shouldConfirm: Boolean,
    ) {
        val ch = "CH-B0"
        val sid = "grp:$ch"
        hub.intercept = { _, _, _ -> true }
        val rt = nodeM02.runtime
        val members = listOf("M01", "M02", "M03")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", members, rosterEpoch = 3L)
        rt.testConfigureSplitGroupAuthority(ch, "M01", floor)
        assertTrue(rt.testEnsureHostSelfActive(sid))
        val id = requireNotNull(rt.testActiveAdmissionId(sid, "M02"))
        assertTrue(rt.testSimulateAcceptSentAdmission(sid, id))
        assertTrue(rt.testSeedMembershipAuthorityConfirmation(sid, "M01", 3L, members))
        val wm = rt.testFloorAdmissionFactsEpochWatermark(sid)
        val value = if (match) id else java.util.UUID.randomUUID().toString()
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                sender,
                ch,
                sid,
                TestTalkbackNode.peerTarget(if (sender == "M01") 50011 else 50013),
                members,
                epoch,
                reviewFacts = mapOf("M02" to value),
            ),
        )
        assertEquals(3L, rt.testRosterEpoch(sid))
        if (epoch < 3L) {
            assertEquals(wm, rt.testFloorAdmissionFactsEpochWatermark(sid))
        }
        assertEquals(
            if (shouldConfirm) LocalFloorAdmissionState.ACTIVE else LocalFloorAdmissionState.ACCEPT_SENT,
            rt.testLocalFloorAdmissionState(sid),
        )
    }
}