package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Leave-signal dedupe is scoped to a local admission instance, not the reusable meeting UUID.
 *
 * Covers:
 * 1) Same meeting UUID: leave → rejoin → leave again; each leave commits outbound GROUP_LEAVE.
 * 2) Same admission double-click: only one commit.
 * 3) Delayed cleanup of an old admission mark must not clear or send for the live admission.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ConferenceLeaveSignalAdmissionDeskTest {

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
        val peers = TestTalkbackNode.allPeers(m01 to 50701, m02 to 50702, m03 to 50703)
        nodeM01 = TestTalkbackNode(context, m01, 50701, hub, peers)
        nodeM02 = TestTalkbackNode(context, m02, 50702, hub, peers)
        nodeM03 = TestTalkbackNode(context, m03, 50703, hub, peers)
        nodeM01.start()
        nodeM02.start()
        nodeM03.start()
        Thread.sleep(300L)
    }

    @After
    fun tearDown() {
        nodeM01.stop()
        nodeM02.stop()
        nodeM03.stop()
    }

    @Test
    fun sameMeetingUuid_leaveRejoinLeave_commitsGroupLeaveTwice() {
        val channelId = "CONF-LEAVE-ADM-1"
        val sessionId = establishJoinedThreeParty(channelId)

        val firstMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        val hostMark1 = synchronized(nodeM02.logs) { nodeM02.logs.size }
        val firstAdmission = nodeM03.runtime.testConferenceLocalAdmissionId(sessionId)
        assertTrue(firstAdmission > 0L)

        nodeM03.runtime.leaveConference(sessionId, reason = "USER_LEAVE_MEETING", caller = "desk")
        assertTrue(
            nodeM03.hasLogSince(firstMark) {
                it.contains("GROUP_LEAVE_COMMITTED") &&
                    it.contains("session=$sessionId") &&
                    it.contains("localAdmissionId=$firstAdmission")
            },
        )
        assertEquals(
            1,
            nodeM03.countLogSince(firstMark) {
                it.contains("GROUP_LEAVE_COMMITTED") && it.contains(sessionId)
            },
        )
        assertTrue(
            nodeM02.waitForLogSince(hostMark1, timeoutMs = 5_000L) {
                it.contains("Conference membership mutation remote=M03") ||
                    it.contains("Conference peer left: M03")
            },
        )
        assertFalse(
            nodeM02.runtime.sessionSnapshots().first { it.sessionId == sessionId }
                .memberKeys.any { it.startsWith("M03") },
        )

        nodeM03.runtime.setAutoAcceptConferenceInvites(true)
        val rejoinMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        nodeM02.runtime.testNotifyRemoteModuleRecovered("M03")
        assertTrue(
            nodeM03.waitForLogSince(rejoinMark, timeoutMs = 8_000L) {
                it.contains("invite accepted") || it.contains("Conference invite accepted")
            },
        )
        connectConferenceHostIce(nodeM02, nodeM03, hostModuleId = "M02")
        nodeM03.runtime.simulateRemoteIceState("M02", "CONNECTED")
        Thread.sleep(400L)
        nodeM03.runtime.testRefreshConferenceControlSnapshot(sessionId)

        val secondAdmission = nodeM03.runtime.testConferenceLocalAdmissionId(sessionId)
        assertTrue(secondAdmission > 0L)
        assertTrue(
            "rejoin must mint a new local admission id",
            secondAdmission != firstAdmission,
        )
        assertFalse(nodeM03.runtime.testIsConferenceLeaveSignaled(sessionId, secondAdmission))

        val secondMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        val hostMark2 = synchronized(nodeM02.logs) { nodeM02.logs.size }
        nodeM03.runtime.leaveConference(sessionId, reason = "USER_LEAVE_MEETING", caller = "desk")
        assertTrue(
            nodeM03.hasLogSince(secondMark) {
                it.contains("GROUP_LEAVE_COMMITTED") &&
                    it.contains("localAdmissionId=$secondAdmission")
            },
        )
        assertEquals(
            1,
            nodeM03.countLogSince(secondMark) {
                it.contains("GROUP_LEAVE_COMMITTED") && it.contains(sessionId)
            },
        )
        assertTrue(
            nodeM02.waitForLogSince(hostMark2, timeoutMs = 5_000L) {
                it.contains("Conference membership mutation remote=M03") ||
                    it.contains("Conference peer left: M03")
            },
        )
        assertFalse(
            nodeM02.runtime.sessionSnapshots().first { it.sessionId == sessionId }
                .memberKeys.any { it.startsWith("M03") },
        )
    }

    @Test
    fun sameAdmission_doubleLeave_commitsOnlyOnce() {
        val channelId = "CONF-LEAVE-ADM-2"
        val sessionId = establishJoinedThreeParty(channelId)
        val admission = nodeM03.runtime.testConferenceLocalAdmissionId(sessionId)
        val mark = synchronized(nodeM03.logs) { nodeM03.logs.size }

        nodeM03.runtime.leaveConference(sessionId, reason = "USER_LEAVE_MEETING", caller = "desk-1")
        nodeM03.runtime.leaveConference(sessionId, reason = "USER_LEAVE_MEETING", caller = "desk-2")

        assertEquals(
            1,
            nodeM03.countLogSince(mark) {
                it.contains("GROUP_LEAVE_COMMITTED") && it.contains("localAdmissionId=$admission")
            },
        )
    }

    @Test
    fun delayedOldAdmissionCleanup_doesNotClearOrSendForNewAdmission() {
        val channelId = "CONF-LEAVE-ADM-3"
        val sessionId = "same-uuid-meeting"
        nodeM03.runtime.testPrepareConferenceMembershipSnapshotAuthorityDesk(
            channelId = channelId,
            groupSessionId = "grp:$channelId",
            conferenceSessionId = sessionId,
            groupAuthorityModuleId = "M01",
            conferenceHostModuleId = "M02",
            groupMemberModuleIds = listOf("M01", "M02", "M03"),
            conferenceMemberModuleIds = listOf("M01", "M02", "M03"),
            conferenceRosterEpoch = 3L,
        )
        nodeM03.runtime.testRefreshConferenceControlSnapshot(sessionId)
        val liveAdmission = nodeM03.runtime.testConferenceLocalAdmissionId(sessionId)
        assertTrue(liveAdmission > 0L)
        val staleAdmission = liveAdmission + 1000L

        // Stale mark from a prior admission instance of the same meeting UUID.
        assertTrue(nodeM03.runtime.testMarkConferenceLeaveSignaled(sessionId, staleAdmission))
        assertTrue(nodeM03.runtime.testMarkConferenceLeaveSignaled(sessionId, liveAdmission))
        assertTrue(nodeM03.runtime.testIsConferenceLeaveSignaled(sessionId, liveAdmission))

        // Delayed cleanup of the old admission only.
        nodeM03.runtime.testClearConferenceLeaveSignal(sessionId, staleAdmission)
        assertFalse(nodeM03.runtime.testIsConferenceLeaveSignaled(sessionId, staleAdmission))
        assertTrue(
            "must not clear the live admission mark",
            nodeM03.runtime.testIsConferenceLeaveSignaled(sessionId, liveAdmission),
        )

        // Live admission already claimed → leave must not submit another datagram for it,
        // and must not emit a committed send under the stale admission id.
        val mark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        nodeM03.runtime.leaveConference(sessionId, reason = "USER_LEAVE_MEETING", caller = "desk")
        assertFalse(
            nodeM03.hasLogSince(mark) {
                it.contains("GROUP_LEAVE_COMMITTED") &&
                    it.contains("localAdmissionId=$staleAdmission")
            },
        )
        assertFalse(
            nodeM03.hasLogSince(mark) {
                it.contains("GROUP_LEAVE_COMMITTED") &&
                    it.contains("localAdmissionId=$liveAdmission")
            },
        )

        // After clearing only the live mark (new independent leave), commit must use live id.
        nodeM03.runtime.testPrepareConferenceMembershipSnapshotAuthorityDesk(
            channelId = channelId,
            groupSessionId = "grp:$channelId",
            conferenceSessionId = sessionId,
            groupAuthorityModuleId = "M01",
            conferenceHostModuleId = "M02",
            groupMemberModuleIds = listOf("M01", "M02", "M03"),
            conferenceMemberModuleIds = listOf("M01", "M02", "M03"),
            conferenceRosterEpoch = 4L,
        )
        nodeM03.runtime.testRefreshConferenceControlSnapshot(sessionId)
        val nextAdmission = nodeM03.runtime.testBeginConferenceLocalAdmission(sessionId)
        nodeM03.runtime.testClearConferenceLeaveSignal(sessionId, staleAdmission)
        val mark2 = synchronized(nodeM03.logs) { nodeM03.logs.size }
        nodeM03.runtime.leaveConference(sessionId, reason = "USER_LEAVE_MEETING", caller = "desk")
        assertTrue(
            nodeM03.hasLogSince(mark2) {
                it.contains("GROUP_LEAVE_COMMITTED") &&
                    it.contains("localAdmissionId=$nextAdmission")
            },
        )
        assertFalse(
            nodeM03.hasLogSince(mark2) {
                it.contains("GROUP_LEAVE_COMMITTED") &&
                    it.contains("localAdmissionId=$staleAdmission")
            },
        )
    }

    private fun establishJoinedThreeParty(channelId: String): String {
        nodeM01.runtime.setAutoAcceptConferenceInvites(true)
        nodeM03.runtime.setAutoAcceptConferenceInvites(true)
        val sessionId = requireNotNull(
            nodeM02.runtime.conferenceCall(
                nodeM02.localEndpoint,
                listOf(
                    EndpointAddress(m01, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            ),
        )
        assertTrue(nodeM01.waitForLog { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog { it.contains("invite accepted") })
        connectConferenceHostIce(nodeM02, nodeM01, nodeM03, hostModuleId = "M02")
        Thread.sleep(400L)
        nodeM03.runtime.testRefreshConferenceControlSnapshot(sessionId)
        return sessionId
    }

    private fun TestTalkbackNode.hasLogSince(mark: Int, predicate: (String) -> Boolean): Boolean =
        synchronized(logs) { logs.drop(mark).any(predicate) }

    private fun TestTalkbackNode.countLogSince(mark: Int, predicate: (String) -> Boolean): Int =
        synchronized(logs) { logs.drop(mark).count(predicate) }
}
