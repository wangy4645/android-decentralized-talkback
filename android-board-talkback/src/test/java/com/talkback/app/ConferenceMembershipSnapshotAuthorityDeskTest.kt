package com.talkback.app

import com.talkback.core.model.MeshSessionMode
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
 * Field de7c2ce4 membership-authority isolation.
 *
 * Paths covered:
 * 1) Exact conference snapshot from meeting host restores readmitted member.
 * 2) Unknown/ended conference pure snapshot is consumed without GROUP fallthrough,
 *    session create, or host counter-invite into the current meeting.
 * 3) Legitimate GROUP updates must not rewrite an independent conference roster,
 *    including when the same module hosts both planes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ConferenceMembershipSnapshotAuthorityDeskTest {

    private val m01 = ModuleId("M01")
    private val m02 = ModuleId("M02")
    private val m03 = ModuleId("M03")
    private val m04 = ModuleId("M04")
    private val m05 = ModuleId("M05")
    private val hub = InMemorySignalingHub()

    private val channelId = "CH-SNAP-AUTH"
    private val groupSessionId = "grp:$channelId"
    private val conferenceSessionId = "de7c2ce4-a77f-4bf9-9b06-d0ba7515aeb7"
    private val allFive = listOf("M01", "M02", "M03", "M04", "M05")
    private val fourWithoutM03 = listOf("M01", "M02", "M04", "M05")

    private lateinit var nodeM05: TestTalkbackNode
    private lateinit var nodeM02: TestTalkbackNode

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val peers =
            TestTalkbackNode.allPeers(
                m01 to 50601,
                m02 to 50602,
                m03 to 50603,
                m04 to 50604,
                m05 to 50605,
            )
        nodeM05 = TestTalkbackNode(context, m05, 50605, hub, peers)
        nodeM02 = TestTalkbackNode(context, m02, 50602, hub, peers)
        nodeM05.start()
        nodeM02.start()
    }

    @After
    fun tearDown() {
        nodeM05.stop()
        nodeM02.stop()
    }

    @Test
    fun conferenceSnapshot_usesMeetingHostNotGroupAuthority_andRejectsStaleOrSpoofed() {
        seedStayPeer(
            conferenceMembers = fourWithoutM03,
            conferenceEpoch = 8L,
            left = setOf("M03"),
            groupAuthority = "M01",
            conferenceHost = "M02",
        )

        assertEquals(8L, nodeM05.runtime.testConferenceMembershipEpoch(conferenceSessionId))
        assertEquals(
            fourWithoutM03.toSet(),
            nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId),
        )
        assertTrue(nodeM05.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId).contains("M03"))
        val groupEpochBefore = nodeM05.runtime.testGroupSessionRosterEpoch(groupSessionId)
        assertEquals(1L, groupEpochBefore)

        val logMark = synchronized(nodeM05.logs) { nodeM05.logs.size }

        assertTrue(
            injectConferenceSnapshot(
                node = nodeM05,
                caller = "M02",
                port = 50602,
                sessionId = conferenceSessionId,
                members = allFive,
                epoch = 9L,
            ),
        )
        assertTrue(
            nodeM05.hasLogSince(logMark) {
                it.contains("snapshotApplied") &&
                    it.contains("rosterEpoch=9") &&
                    it.contains("from=M02")
            },
        )
        assertEquals(9L, nodeM05.runtime.testConferenceMembershipEpoch(conferenceSessionId))
        assertEquals(
            allFive.toSet(),
            nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId),
        )
        assertFalse(nodeM05.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId).contains("M03"))
        assertEquals(groupEpochBefore, nodeM05.runtime.testGroupSessionRosterEpoch(groupSessionId))

        val afterApplyMark = synchronized(nodeM05.logs) { nodeM05.logs.size }

        assertTrue(
            injectConferenceSnapshot(
                node = nodeM05,
                caller = "M01",
                port = 50601,
                sessionId = conferenceSessionId,
                members = fourWithoutM03,
                epoch = 10L,
            ),
        )
        assertTrue(
            nodeM05.hasLogSince(afterApplyMark) {
                it.contains("snapshotIgnored notAuthority") &&
                    it.contains("from=M01") &&
                    it.contains("authority=M02")
            },
        )
        assertConferenceUnchangedAfterApply(nodeM05)
        assertEquals(groupEpochBefore, nodeM05.runtime.testGroupSessionRosterEpoch(groupSessionId))

        val afterSpoofMark = synchronized(nodeM05.logs) { nodeM05.logs.size }

        assertTrue(
            injectConferenceSnapshot(
                node = nodeM05,
                caller = "M02",
                port = 50602,
                sessionId = conferenceSessionId,
                members = fourWithoutM03,
                epoch = 8L,
            ),
        )
        assertTrue(
            nodeM05.hasLogSince(afterSpoofMark) {
                it.contains("snapshotIgnored") &&
                    it.contains("reason=EPOCH_REGRESSION") &&
                    it.contains("from=M02")
            },
        )
        assertFalse(nodeM05.hasLogSince(afterSpoofMark) { it.contains("uiRosterHealed") })
        assertConferenceUnchangedAfterApply(nodeM05)
        assertEquals(groupEpochBefore, nodeM05.runtime.testGroupSessionRosterEpoch(groupSessionId))
    }

    @Test
    fun unknownConferenceSnapshot_isConsumedWithoutTouchingGroupOrCreatingSession() {
        seedStayPeer(
            conferenceMembers = fourWithoutM03,
            conferenceEpoch = 8L,
            left = setOf("M03"),
            groupAuthority = "M01",
            conferenceHost = "M02",
        )
        val sessionsBefore = nodeM05.runtime.testAcceptedSessionIds()
        val groupMembersBefore = nodeM05.runtime.testGroupSessionMemberModuleIds(groupSessionId)
        val conferenceEpochBefore = nodeM05.runtime.testConferenceMembershipEpoch(conferenceSessionId)
        val conferenceUiBefore = nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId)
        val tombstonesBefore = nodeM05.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId)
        val logMark = synchronized(nodeM05.logs) { nodeM05.logs.size }

        val staleConferenceId = "ended-conference-unknown-id"
        assertTrue(
            injectConferenceSnapshot(
                node = nodeM05,
                caller = "M02",
                port = 50602,
                sessionId = staleConferenceId,
                members = allFive,
                epoch = 9L,
            ),
        )

        assertTrue(
            nodeM05.hasLogSince(logMark) {
                it.contains("MEMBERSHIP_SNAPSHOT_APPLY_DISPATCH_REJECTED") &&
                    it.contains("reason=CONFERENCE_SNAPSHOT_NO_EXACT_TARGET") &&
                    it.contains("sessionId=$staleConferenceId")
            },
        )
        assertFalse(nodeM05.hasLogSince(logMark) { it.contains("snapshotApplied") })
        assertFalse(
            nodeM05.hasLogSince(logMark) {
                it.contains("MEMBERSHIP_SNAPSHOT_APPLY_DISPATCH channel=") &&
                    it.contains("membershipContext=GROUP")
            },
        )
        assertEquals(sessionsBefore, nodeM05.runtime.testAcceptedSessionIds())
        assertFalse(nodeM05.runtime.testAcceptedSessionIds().contains(staleConferenceId))
        assertEquals(groupMembersBefore, nodeM05.runtime.testGroupSessionMemberModuleIds(groupSessionId))
        assertEquals(1L, nodeM05.runtime.testGroupSessionRosterEpoch(groupSessionId))
        assertEquals(conferenceEpochBefore, nodeM05.runtime.testConferenceMembershipEpoch(conferenceSessionId))
        assertEquals(conferenceUiBefore, nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId))
        assertEquals(tombstonesBefore, nodeM05.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId))
    }

    @Test
    fun hostReceivesEndedConferencePureSnapshot_doesNotCounterInviteIntoCurrentMeeting() {
        nodeM02.runtime.testPrepareConferenceMembershipSnapshotAuthorityDesk(
            channelId = channelId,
            groupSessionId = groupSessionId,
            conferenceSessionId = conferenceSessionId,
            groupAuthorityModuleId = "M01",
            conferenceHostModuleId = "M02",
            groupMemberModuleIds = allFive,
            conferenceMemberModuleIds = fourWithoutM03,
            conferenceRosterEpoch = 9L,
            leftModuleIds = setOf("M03"),
        )

        val sessionsBefore = nodeM02.runtime.testAcceptedSessionIds()
        val conferenceUiBefore = nodeM02.runtime.testConferenceUiRosterModuleIds(conferenceSessionId)
        val tombstonesBefore = nodeM02.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId)
        val epochBefore = nodeM02.runtime.testConferenceMembershipEpoch(conferenceSessionId)
        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }

        val endedConferenceId = "previous-conference-session"
        assertTrue(
            injectConferenceSnapshot(
                node = nodeM02,
                caller = "M03",
                port = 50603,
                sessionId = endedConferenceId,
                members = allFive,
                epoch = 3L,
            ),
        )

        assertTrue(
            nodeM02.hasLogSince(logMark) {
                it.contains("MEMBERSHIP_SNAPSHOT_APPLY_DISPATCH_REJECTED") &&
                    it.contains("reason=CONFERENCE_SNAPSHOT_NO_EXACT_TARGET") &&
                    it.contains("sessionId=$endedConferenceId")
            },
        )
        assertFalse(
            nodeM02.hasLogSince(logMark) {
                it.contains("Host counter-invited") ||
                    it.contains("JOIN_RESTORE_STARTED") ||
                    it.contains("Conference rejoin invite")
            },
        )
        assertEquals(sessionsBefore, nodeM02.runtime.testAcceptedSessionIds())
        assertEquals(epochBefore, nodeM02.runtime.testConferenceMembershipEpoch(conferenceSessionId))
        assertEquals(conferenceUiBefore, nodeM02.runtime.testConferenceUiRosterModuleIds(conferenceSessionId))
        assertEquals(tombstonesBefore, nodeM02.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId))
    }

    @Test
    fun legitimateGroupSnapshot_changesGroupMembers_withoutRewritingIndependentConference() {
        seedStayPeer(
            conferenceMembers = allFive,
            conferenceEpoch = 9L,
            left = emptySet(),
            groupAuthority = "M01",
            conferenceHost = "M02",
        )
        assertEquals(allFive.toSet(), nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId))
        assertEquals(allFive.toSet(), nodeM05.runtime.testGroupSessionMemberModuleIds(groupSessionId))

        val conferenceEpochBefore = nodeM05.runtime.testConferenceMembershipEpoch(conferenceSessionId)
        val conferenceUiBefore = nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId)
        val tombstonesBefore = nodeM05.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId)
        val logMark = synchronized(nodeM05.logs) { nodeM05.logs.size }

        assertTrue(
            nodeM05.runtime.testInjectMembershipSnapshotInvite(
                callerModuleId = "M01",
                channelId = channelId,
                sessionId = groupSessionId,
                fromPeer = TestTalkbackNode.peerTarget(50601),
                memberModuleIds = fourWithoutM03,
                rosterEpoch = 2L,
                sessionMode = MeshSessionMode.GROUP,
            ),
        )

        assertTrue(
            nodeM05.hasLogSince(logMark) {
                it.contains("snapshotApplied") &&
                    it.contains("rosterEpoch=2") &&
                    it.contains("from=M01")
            },
        )
        assertFalse(
            nodeM05.hasLogSince(logMark) {
                it.contains("conferenceMembershipAligned")
            },
        )
        assertEquals(2L, nodeM05.runtime.testGroupSessionRosterEpoch(groupSessionId))
        assertEquals(
            fourWithoutM03.toSet(),
            nodeM05.runtime.testGroupSessionMemberModuleIds(groupSessionId),
        )
        assertEquals(conferenceEpochBefore, nodeM05.runtime.testConferenceMembershipEpoch(conferenceSessionId))
        assertEquals(conferenceUiBefore, nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId))
        assertEquals(tombstonesBefore, nodeM05.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId))
        assertTrue(nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId).contains("M03"))
    }

    @Test
    fun sameHostGroupSnapshot_doesNotRewriteIndependentConferenceRoster() {
        seedStayPeer(
            conferenceMembers = allFive,
            conferenceEpoch = 9L,
            left = emptySet(),
            groupAuthority = "M02",
            conferenceHost = "M02",
        )
        assertEquals(allFive.toSet(), nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId))
        assertEquals(allFive.toSet(), nodeM05.runtime.testGroupSessionMemberModuleIds(groupSessionId))

        val conferenceEpochBefore = nodeM05.runtime.testConferenceMembershipEpoch(conferenceSessionId)
        val conferenceUiBefore = nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId)
        val tombstonesBefore = nodeM05.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId)
        val logMark = synchronized(nodeM05.logs) { nodeM05.logs.size }

        assertTrue(
            nodeM05.runtime.testInjectMembershipSnapshotInvite(
                callerModuleId = "M02",
                channelId = channelId,
                sessionId = groupSessionId,
                fromPeer = TestTalkbackNode.peerTarget(50602),
                memberModuleIds = fourWithoutM03,
                rosterEpoch = 2L,
                sessionMode = MeshSessionMode.GROUP,
            ),
        )

        assertTrue(
            nodeM05.hasLogSince(logMark) {
                it.contains("snapshotApplied") &&
                    it.contains("rosterEpoch=2") &&
                    it.contains("from=M02")
            },
        )
        assertFalse(nodeM05.hasLogSince(logMark) { it.contains("conferenceMembershipAligned") })
        assertEquals(2L, nodeM05.runtime.testGroupSessionRosterEpoch(groupSessionId))
        assertEquals(
            fourWithoutM03.toSet(),
            nodeM05.runtime.testGroupSessionMemberModuleIds(groupSessionId),
        )
        assertEquals(conferenceEpochBefore, nodeM05.runtime.testConferenceMembershipEpoch(conferenceSessionId))
        assertEquals(conferenceUiBefore, nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId))
        assertEquals(tombstonesBefore, nodeM05.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId))
        assertTrue(nodeM05.runtime.testConferenceUiRosterModuleIds(conferenceSessionId).contains("M03"))
    }

    @Test
    fun anchorPresenceFollowsAcceptedMembershipOnHostAndStayingPeer() {
        val nodes = listOf(nodeM02, nodeM05)
        fun assertPresence(expected: List<String>) {
            nodes.forEach { node ->
                val session = node.runtime.sessionSnapshots().single { it.sessionId == conferenceSessionId }
                val presence = requireNotNull(session.conferencePresenceProjection)
                assertEquals(expected.toSet(), presence.participants.map { it.moduleId }.toSet())
                assertEquals(expected.size, presence.joinedCount)
                assertFalse(presence.participants.any { it.moduleId == "M03" && it.mediaConnected })
            }
        }
        nodes.forEach { node ->
            node.runtime.testPrepareConferenceMembershipSnapshotAuthorityDesk(
                channelId, groupSessionId, conferenceSessionId, "M01", "M02",
                allFive, allFive, 7L
            )
        }
        nodeM02.runtime.testAuthorityPruneConferenceMember(conferenceSessionId, "M03")
        injectConferenceSnapshot(nodeM05, "M02", 50602, conferenceSessionId, fourWithoutM03, 8L)
        assertPresence(fourWithoutM03)
        nodeM02.runtime.testApplyAcceptedConferenceRoster(conferenceSessionId, allFive)
        assertTrue(injectConferenceSnapshot(nodeM05, "M02", 50602, conferenceSessionId, allFive, 9L))
        assertPresence(allFive)
    }

    private fun seedStayPeer(
        conferenceMembers: List<String>,
        conferenceEpoch: Long,
        left: Set<String>,
        groupAuthority: String,
        conferenceHost: String,
    ) {
        nodeM05.runtime.testPrepareConferenceMembershipSnapshotAuthorityDesk(
            channelId = channelId,
            groupSessionId = groupSessionId,
            conferenceSessionId = conferenceSessionId,
            groupAuthorityModuleId = groupAuthority,
            conferenceHostModuleId = conferenceHost,
            groupMemberModuleIds = allFive,
            conferenceMemberModuleIds = conferenceMembers,
            conferenceRosterEpoch = conferenceEpoch,
            leftModuleIds = left,
        )
    }

    private fun injectConferenceSnapshot(
        node: TestTalkbackNode,
        caller: String,
        port: Int,
        sessionId: String,
        members: List<String>,
        epoch: Long,
    ): Boolean =
        node.runtime.testInjectMembershipSnapshotInvite(
            callerModuleId = caller,
            channelId = channelId,
            sessionId = sessionId,
            fromPeer = TestTalkbackNode.peerTarget(port),
            memberModuleIds = members,
            rosterEpoch = epoch,
            sessionMode = MeshSessionMode.CONFERENCE,
        )

    private fun assertConferenceUnchangedAfterApply(node: TestTalkbackNode) {
        assertEquals(9L, node.runtime.testConferenceMembershipEpoch(conferenceSessionId))
        assertEquals(
            allFive.toSet(),
            node.runtime.testConferenceUiRosterModuleIds(conferenceSessionId),
        )
        assertFalse(node.runtime.testConferenceLeaveTombstoneModuleIds(conferenceSessionId).contains("M03"))
    }

    private fun TestTalkbackNode.hasLogSince(mark: Int, predicate: (String) -> Boolean): Boolean =
        synchronized(logs) { logs.drop(mark).any(predicate) }
}
