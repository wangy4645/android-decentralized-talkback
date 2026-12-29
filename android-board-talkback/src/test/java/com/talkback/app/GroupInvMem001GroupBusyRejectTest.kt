package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.model.GroupSessionPayload
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.signaling.InMemorySignalingHub
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupInvMem001GroupBusyRejectTest {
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

  /** W01: canonical member BUSY must not evict roster or close PC. */
    @Test
    fun w01_canonicalMemberPlainBusy_preservesRosterAndPc() {
        val channelId = "CH-W01"
        val sessionId = bootstrapThreeMemberGroup(channelId)
        val epochBefore = nodeM02.runtime.testRosterEpoch(sessionId)
        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }

        nodeM02.runtime.testInjectCallReject(
            fromModuleId = "M03",
            sessionId = sessionId,
            payload = "BUSY",
            fromPeer = TestTalkbackNode.peerTarget(50013),
        )
        Thread.sleep(200L)

        assertTrue(
            nodeM02.waitForLogSince(logMark) { it.contains("INV-MEM-001") && it.contains("M03") }
        )
        assertCanonicalRosterContains(nodeM02, sessionId, "M01", "M02", "M03")
        assertEquals(epochBefore, nodeM02.runtime.testRosterEpoch(sessionId))
        val logs = logsSince(nodeM02, logMark)
        assertFalse(logs.any { it.contains("MEDIA_RELEASED module=M03") })
        assertFalse(logs.any { it.contains("PC_CLOSE_ENTER module=M03") })
    }

    @Test
    fun w01b_canonicalMemberBusy_preservesMeshPcGeneration() {
        val channelId = "CH-W01B"
        val sessionId = bootstrapThreeMemberGroup(channelId)
        val generationBefore = nodeM02.runtime.testGroupMeshPcGeneration("M03")
        assertTrue(nodeM02.runtime.testHasGroupEngine("M03"))
        nodeM02.runtime.testInjectCallReject(
            fromModuleId = "M03",
            sessionId = sessionId,
            payload = "BUSY",
            fromPeer = TestTalkbackNode.peerTarget(50013),
        )
        Thread.sleep(200L)
        assertEquals(generationBefore, nodeM02.runtime.testGroupMeshPcGeneration("M03"))
        assertTrue(nodeM02.runtime.testHasGroupEngine("M03"))
    }

    /** W02: JSON canonical BUSY must not change roster or epoch. */
    @Test
    fun w02_canonicalMemberJsonBusy_preservesRosterEpochAndHash() {
        val channelId = "CH-W02"
        val sessionId = bootstrapThreeMemberGroup(channelId)
        val epochBefore = nodeM02.runtime.testRosterEpoch(sessionId)
        val membersBefore = nodeM02.runtime.testGroupMemberModuleIds(sessionId).sorted()
        val canonicalJson = GroupSessionPayload(
            sdp = "",
            channelId = channelId,
            members = membersBefore.map { EndpointAddress(ModuleId(it), EndpointId("E01")).key },
            initiatorModuleId = "M01",
            floorAuthorityModuleId = "M02",
            rosterEpoch = epochBefore,
        ).encode()

        nodeM02.runtime.testInjectCallReject(
            fromModuleId = "M01",
            sessionId = sessionId,
            payload = canonicalJson,
            fromPeer = TestTalkbackNode.peerTarget(50011),
        )
        Thread.sleep(200L)

        assertCanonicalRosterContains(nodeM02, sessionId, "M01", "M02", "M03")
        assertEquals(epochBefore, nodeM02.runtime.testRosterEpoch(sessionId))
        assertEquals(membersBefore, nodeM02.runtime.testGroupMemberModuleIds(sessionId).sorted())
    }

    @Test
    fun w02b_repeatJsonBusy_doesNotExtendMeshRepairSuppress() {
        val channelId = "CH-W02B"
        val sessionId = bootstrapThreeMemberGroup(channelId)
        fun canonicalJson(): String {
            val epoch = nodeM02.runtime.testRosterEpoch(sessionId)
            val members = nodeM02.runtime.testGroupMemberModuleIds(sessionId).sorted()
            return GroupSessionPayload(
                sdp = "",
                channelId = channelId,
                members = members.map { EndpointAddress(ModuleId(it), EndpointId("E01")).key },
                initiatorModuleId = "M01",
                floorAuthorityModuleId = "M02",
                rosterEpoch = epoch,
            ).encode()
        }
        val suppressBefore = nodeM02.runtime.testMeshRepairSuppressedUntilMs(channelId)
        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }
        nodeM02.runtime.testInjectCallReject(
            fromModuleId = "M03",
            sessionId = sessionId,
            payload = canonicalJson(),
            fromPeer = TestTalkbackNode.peerTarget(50013),
        )
        assertTrue(
            nodeM02.waitForLogSince(logMark) { it.contains("INV-MEM-001") && it.contains("M03") }
        )
        val suppressMid = nodeM02.runtime.testMeshRepairSuppressedUntilMs(channelId)
        val logMark2 = synchronized(nodeM02.logs) { nodeM02.logs.size }
        nodeM02.runtime.testInjectCallReject(
            fromModuleId = "M01",
            sessionId = sessionId,
            payload = canonicalJson(),
            fromPeer = TestTalkbackNode.peerTarget(50011),
        )
        assertTrue(
            nodeM02.waitForLogSince(logMark2) { it.contains("INV-MEM-001") && it.contains("M01") }
        )
        val suppressAfter = nodeM02.runtime.testMeshRepairSuppressedUntilMs(channelId)
        assertEquals(suppressBefore, suppressMid)
        assertEquals(suppressBefore, suppressAfter)
    }

    @Test
    fun w03b_firstBootstrapInviteBusy_doesNotPreserveInvitingPeer() {
        val channelId = "CH-W03B"
        listOf(nodeM01, nodeM02).forEach {
            it.runtime.configureChannelMembership(channelId, listOf("M01", "M02"))
        }
        val inviteSeen = CountDownLatch(1)
        hub.intercept = { target, msg, from ->
            if (target.port == nodeM02.port && msg.type.name == "GROUP_INVITE") {
                inviteSeen.countDown()
            }
            target.port == nodeM02.port || from.localPort == nodeM02.port
        }
        val sessionId = requireNotNull(
            nodeM01.runtime.groupCall(
                nodeM01.localEndpoint,
                listOf(EndpointAddress(m02, EndpointId("E01"))),
                channelId,
            )
        )
        assertTrue(inviteSeen.await(5, TimeUnit.SECONDS))
        hub.intercept = null
        assertEquals("INVITING", nodeM01.runtime.testParticipantInviteState(sessionId, "M02"))
        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        assertTrue(
            nodeM01.runtime.testInjectCallReject(
                fromModuleId = "M02",
                sessionId = sessionId,
                payload = "BUSY",
                fromPeer = TestTalkbackNode.peerTarget(nodeM02.port),
            )
        )
        Thread.sleep(300L)
        val logs = logsSince(nodeM01, logMark)
        assertFalse(logs.any { it.contains("INV-MEM-001") && it.contains("M02") })
        assertNotEquals(
            "ACCEPTED",
            nodeM01.runtime.testParticipantInviteState(sessionId, "M02"),
        )
    }

    private fun canonicalGroupSessionId(channelId: String): String = "grp:$channelId"

    private fun waitCanonicalThreeMemberRoster(node: TestTalkbackNode, channelId: String, timeoutMs: Long = 10_000L) {
        val sessionId = canonicalGroupSessionId(channelId)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val roster = node.runtime.testGroupMemberModuleIds(sessionId)
            if (roster.size >= 3 && roster.containsAll(listOf("M01", "M02", "M03"))) return
            Thread.sleep(50L)
        }
        val roster = node.runtime.testGroupMemberModuleIds(sessionId)
        error("canonical roster timeout on ${node.moduleId.value}: session=$sessionId roster=$roster")
    }

    private fun bootstrapThreeMemberGroup(channelId: String): String {
        requireNotNull(
            nodeM01.runtime.groupCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        ) { "groupCall blocked" }
        assertTrue(nodeM02.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") })
        Thread.sleep(1_500L)
        listOf(nodeM01, nodeM02, nodeM03).forEach { node ->
            listOf("M01", "M02", "M03")
                .filter { it != node.moduleId.value }
                .forEach { node.runtime.simulateRemoteIceState(it, "CONNECTED") }
        }
        Thread.sleep(300L)
        listOf(nodeM01, nodeM02, nodeM03).forEach { waitCanonicalThreeMemberRoster(it, channelId) }
        return canonicalGroupSessionId(channelId)
    }

    private fun assertCanonicalRosterContains(
        node: TestTalkbackNode,
        sessionId: String,
        vararg moduleIds: String,
    ) {
        val members = node.runtime.testGroupMemberModuleIds(sessionId).toSet()
        moduleIds.forEach { assertTrue("$sessionId roster missing $it: $members", members.contains(it)) }
    }

    private fun logsSince(node: TestTalkbackNode, mark: Int): List<String> =
        synchronized(node.logs) { node.logs.drop(mark) }

    @Test
    fun w06a_authoritySnapshot_none_plainBusy_preservesRoster() =
        confirmedRosterAfterSnapshotBusy(plain = true, inviting = false)

    @Test
    fun w06b_authoritySnapshot_none_jsonBusy_preservesRoster() =
        confirmedRosterAfterSnapshotBusy(plain = false, inviting = false)

    @Test
    fun w06c_authoritySnapshot_inviting_plainBusy_preservesRoster() =
        confirmedRosterAfterSnapshotBusy(plain = true, inviting = true)

    @Test
    fun w06d_authoritySnapshot_inviting_jsonBusy_preservesRoster() =
        confirmedRosterAfterSnapshotBusy(plain = false, inviting = true)

    @Test
    fun w06e_evictedMember_busyDoesNotRestoreFromSnapshotConfirmation() {
        val channel = "CH-W06E"
        val sessionId = "grp:$channel"
        val members = listOf("M01", "M02", "M03")
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        rt.configureChannelMembership(channel, members)
        val p1 = TestTalkbackNode.peerTarget(50011)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, members))
        Thread.sleep(900L)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, members, 5L))
        Thread.sleep(300L)
        rt.testEvictGroupMember(sessionId, "M03")
        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }
        rt.testInjectCallReject(
            fromModuleId = "M03",
            sessionId = sessionId,
            payload = "BUSY",
            fromPeer = TestTalkbackNode.peerTarget(50013),
        )
        Thread.sleep(300L)
        val roster = rt.testGroupMemberModuleIds(sessionId)
        assertFalse(roster.contains("M03"))
        assertFalse(
            logsSince(nodeM02, logMark).any { it.contains("INV-MEM-001") && it.contains("M03") },
        )
        hub.intercept = null
    }

    private fun confirmedRosterAfterSnapshotBusy(plain: Boolean, inviting: Boolean) {
        val channel = "CH-W06-${if (plain) "P" else "J"}-${if (inviting) "I" else "N"}"
        val sessionId = "grp:$channel"
        val members = listOf("M01", "M02", "M03")
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        rt.configureChannelMembership(channel, members)
        val p1 = TestTalkbackNode.peerTarget(50011)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, members))
        Thread.sleep(900L)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, members, 5L))
        Thread.sleep(300L)
        if (inviting) {
            rt.testForceParticipantInviting(sessionId, "M03")
        }
        val payload = if (plain) {
            "BUSY"
        } else {
            GroupSessionPayload(
                sdp = "",
                channelId = channel,
                members = members.map { EndpointAddress(ModuleId(it), EndpointId("E01")).key },
                initiatorModuleId = "M01",
                floorAuthorityModuleId = "M01",
                rosterEpoch = 5L,
            ).encode()
        }
        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }
        rt.testInjectCallReject(
            fromModuleId = "M03",
            sessionId = sessionId,
            payload = payload,
            fromPeer = TestTalkbackNode.peerTarget(50013),
        )
        Thread.sleep(300L)
        assertEquals(5L, rt.testRosterEpoch(sessionId))
        assertCanonicalRosterContains(nodeM02, sessionId, "M01", "M02", "M03")
        assertTrue(
            nodeM02.waitForLogSince(logMark) { it.contains("INV-MEM-001") && it.contains("M03") },
        )
        hub.intercept = null
    }

    @Test
    fun w07a_sameEpochFirstConfirmation_plainBusy_preservesRoster() =
        sameEpochFirstConfirmationBusy(plain = true)

    @Test
    fun w07b_sameEpochFirstConfirmation_jsonBusy_preservesRoster() =
        sameEpochFirstConfirmationBusy(plain = false)

    @Test
    fun w08a_siblingEvict_plainBusy_preservesOtherMember() =
        siblingEvictThenBusy(plain = true)

    @Test
    fun w08b_siblingEvict_jsonBusy_preservesOtherMember() =
        siblingEvictThenBusy(plain = false)

    @Test
    fun w09a_lateAuthoritySnapshot_sameAuthority_doesNotRestoreRemovedMember() =
        delayedLateSnapshot(delayedSender = "M01", expectM03OnRoster = false)

    @Test
    fun w09b_lateAuthoritySnapshot_nonAuthority_doesNotRestoreRemovedMember() =
        delayedLateSnapshot(delayedSender = "M03", expectM03OnRoster = false)

    private fun sameEpochFirstConfirmationBusy(plain: Boolean) {
        val channel = if (plain) "CH-W07A" else "CH-W07B"
        val sessionId = "grp:$channel"
        val members = listOf("M01", "M02", "M03", "M04")
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        rt.configureChannelMembership(channel, members)
        val p1 = TestTalkbackNode.peerTarget(50011)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, members))
        Thread.sleep(900L)
        val epoch = rt.testRosterEpoch(sessionId)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, members, epoch))
        Thread.sleep(300L)
        val rosterBefore = rt.testGroupMemberModuleIds(sessionId).sorted()
        val payload = if (plain) {
            "BUSY"
        } else {
            GroupSessionPayload(
                sdp = "",
                channelId = channel,
                members = rosterBefore.map { EndpointAddress(ModuleId(it), EndpointId("E01")).key },
                initiatorModuleId = "M01",
                floorAuthorityModuleId = "M01",
                rosterEpoch = epoch,
            ).encode()
        }
        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }
        rt.testInjectCallReject("M03", sessionId, payload, TestTalkbackNode.peerTarget(50013))
        Thread.sleep(300L)
        assertEquals(epoch, rt.testRosterEpoch(sessionId))
        assertEquals(rosterBefore, rt.testGroupMemberModuleIds(sessionId).sorted())
        assertTrue(
            nodeM02.waitForLogSince(logMark) { it.contains("INV-MEM-001") && it.contains("M03") },
        )
        hub.intercept = null
    }

    private fun siblingEvictThenBusy(plain: Boolean) {
        val channel = if (plain) "CH-W08A" else "CH-W08B"
        val sessionId = "grp:$channel"
        val members = listOf("M01", "M02", "M03", "M04")
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        rt.configureChannelMembership(channel, members)
        val p1 = TestTalkbackNode.peerTarget(50011)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, members))
        Thread.sleep(900L)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, members, 5L))
        Thread.sleep(300L)
        rt.testEvictGroupMember(sessionId, "M04")
        val version = rt.testRosterEpoch(sessionId)
        val rosterBefore = rt.testGroupMemberModuleIds(sessionId).sorted()
        assertTrue("M03" in rosterBefore)
        val payload = if (plain) {
            "BUSY"
        } else {
            GroupSessionPayload(
                sdp = "",
                channelId = channel,
                members = rosterBefore.map { EndpointAddress(ModuleId(it), EndpointId("E01")).key },
                initiatorModuleId = "M01",
                floorAuthorityModuleId = "M01",
                rosterEpoch = version,
            ).encode()
        }
        val logMark = synchronized(nodeM02.logs) { nodeM02.logs.size }
        rt.testInjectCallReject("M03", sessionId, payload, TestTalkbackNode.peerTarget(50013))
        Thread.sleep(300L)
        assertEquals(version, rt.testRosterEpoch(sessionId))
        assertEquals(rosterBefore, rt.testGroupMemberModuleIds(sessionId).sorted())
        assertTrue(
            nodeM02.waitForLogSince(logMark) { it.contains("INV-MEM-001") && it.contains("M03") },
        )
        hub.intercept = null
    }

    private fun delayedLateSnapshot(delayedSender: String, expectM03OnRoster: Boolean) {
        val channel = "CH-W09-$delayedSender"
        val sessionId = "grp:$channel"
        val members = listOf("M01", "M02", "M03")
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        rt.configureChannelMembership(channel, members)
        val p1 = TestTalkbackNode.peerTarget(50011)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, members))
        Thread.sleep(900L)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, members, 5L))
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                channel,
                sessionId,
                p1,
                members.take(2),
                6L,
            ),
        )
        assertFalse(rt.testGroupMemberModuleIds(sessionId).contains("M03"))
        val peer =
            if (delayedSender == "M01") p1 else TestTalkbackNode.peerTarget(50013)
        val before = synchronized(nodeM02.logs) { nodeM02.logs.size }
        assertTrue(rt.testInjectMembershipSnapshotInvite(delayedSender, channel, sessionId, peer, members, 5L))
        assertEquals(
            expectM03OnRoster,
            rt.testGroupMemberModuleIds(sessionId).contains("M03"),
        )
        rt.testInjectCallReject("M03", sessionId, "BUSY", TestTalkbackNode.peerTarget(50013))
        Thread.sleep(300L)
        assertFalse(rt.testGroupMemberModuleIds(sessionId).contains("M03"))
        assertFalse(
            logsSince(nodeM02, before).any { it.contains("INV-MEM-001") && it.contains("M03") },
        )
        hub.intercept = null
    }

    @Test fun w09d_newAuthorityStartsLowerEpoch() = changeAuthority(2L)

    @Test fun w09d_newAuthorityStartsHigherEpoch() = changeAuthority(7L)

    @Test fun w09d_newAuthoritySameEpoch() = changeAuthority(6L)

    @Test fun w09d_oldAuthorityLateSnapshotRejected() = changeAuthority(7L, lateOld = true)

    @Test fun w09d_floorAuthorityOnlyPreservesMembershipWatermark() =
        changeAuthority(2L, floorOnly = true)

    @Test fun w09d_handover_evictOld_lowerEpoch() = evictThenChange(2L)

    @Test fun w09d_handover_evictOld_higherEpoch() = evictThenChange(8L)

    @Test fun w09d_split_floorSnapshotBeforeMembership() = splitAuthoritySequence(true)

    @Test fun w09d_split_noFloorSnapshotControl() = splitAuthoritySequence(false)

    private fun changeAuthority(
        newEpoch: Long,
        lateOld: Boolean = false,
        floorOnly: Boolean = false,
    ) {
        val channel = "CH-W09D"
        val sessionId = "grp:$channel"
        val members = listOf("M01", "M02", "M03")
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        rt.configureChannelMembership(channel, members)
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(50013)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, members))
        Thread.sleep(900L)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, members, 6L))
        assertEquals(6L, rt.testRosterEpoch(sessionId))
        assertEquals(members, rt.testGroupMemberModuleIds(sessionId).sorted())
        rt.testConfigureSplitGroupAuthority(
            channel,
            if (floorOnly) "M01" else "M03",
            "M03",
        )
        val newRoster = listOf("M02", "M03", "M04")
        val sender = if (floorOnly) "M01" else "M03"
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                sender,
                channel,
                sessionId,
                if (floorOnly) p1 else p3,
                newRoster,
                newEpoch,
            ),
        )
        if (lateOld) {
            assertTrue(
                rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, members, 8L),
            )
        }
        val after = rt.testGroupMemberModuleIds(sessionId).sorted()
        if (floorOnly) {
            assertEquals(6L, rt.testRosterEpoch(sessionId))
            assertEquals(members, after)
            return
        }
        assertEquals(newEpoch, rt.testRosterEpoch(sessionId))
        assertEquals(newRoster, after)
        assertTrue(rt.testInjectCallReject("M04", sessionId, "BUSY", TestTalkbackNode.peerTarget(50014)))
        assertEquals(newRoster, rt.testGroupMemberModuleIds(sessionId).sorted())
    }

    private fun evictThenChange(next: Long) {
        val channel = "CH-W09D-NAT"
        val sessionId = "grp:$channel"
        val before = listOf("M01", "M02", "M03")
        val rt = nodeM03.runtime
        hub.intercept = { _, _, _ -> true }
        rt.configureChannelMembership(channel, before)
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p2 = TestTalkbackNode.peerTarget(50012)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, before))
        Thread.sleep(900L)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, before, 6L))
        assertEquals(6L, rt.testRosterEpoch(sessionId))
        rt.testEvictGroupMember(sessionId, "M01")
        assertEquals(listOf("M02", "M03"), rt.testGroupMemberModuleIds(sessionId).sorted())
        val newRoster = listOf("M02", "M03", "M04")
        assertTrue(
            rt.testInjectMembershipSnapshotInvite("M02", channel, sessionId, p2, newRoster, next),
        )
        val roster = rt.testGroupMemberModuleIds(sessionId).sorted()
        assertEquals(next, rt.testRosterEpoch(sessionId))
        assertEquals(newRoster, roster)
        rt.testInjectCallReject("M04", sessionId, "BUSY", TestTalkbackNode.peerTarget(50014))
        assertEquals(newRoster, rt.testGroupMemberModuleIds(sessionId).sorted())
    }

    private fun splitAuthoritySequence(withFloorSnapshot: Boolean) {
        val channel = "CH-W09D-SPLIT"
        val sessionId = "grp:$channel"
        val before = listOf("M01", "M02", "M03")
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        rt.configureChannelMembership(channel, before)
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(50013)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, before))
        Thread.sleep(900L)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, before, 6L))
        assertEquals(6L, rt.testRosterEpoch(sessionId))
        rt.testConfigureSplitGroupAuthority(channel, "M01", "M03")
        if (withFloorSnapshot) {
            assertTrue(
                rt.testInjectMembershipSnapshotInvite("M03", channel, sessionId, p3, before, 9L),
            )
        }
        val newer = before + "M04"
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, newer, 7L))
        assertEquals(newer, rt.testGroupMemberModuleIds(sessionId).sorted())
    }

    @Test fun w10_restartSelfActive_recoversViaMembershipAuthoritySnapshot() {
        val channel = "CH-W10"
        val sessionId = "grp:$channel"
        val members = listOf("M01", "M02", "M03")
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(
            channel,
            sessionId,
            "M01",
            members,
            rosterEpoch = 6L,
        )
        assertTrue(rt.testEnsureHostSelfActive(sessionId))
        assertEquals(LocalFloorAdmissionState.ACTIVE, rt.testLocalFloorAdmissionState(sessionId))
        assertTrue(rt.testSeedMembershipAuthorityConfirmation(sessionId, "M01", 6L, members))
        assertTrue(rt.testSimulateLocalMembershipBootstrapDrift(sessionId))
        val p1 = TestTalkbackNode.peerTarget(50011)
        assertTrue(
            rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, members, 7L),
        )
        assertEquals(members, rt.testGroupMemberModuleIds(sessionId).sorted())
        assertEquals(7L, rt.testRosterEpoch(sessionId))
        hub.intercept = null
    }

    @Test fun w11_membershipAuthorityChanges_factsWatermarkUnchanged() {
        val channel = "CH-W11"
        val sessionId = "grp:$channel"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val before = listOf("M01", "M02", "M03")
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(50013)
        rt.configureChannelMembership(channel, before)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, before))
        Thread.sleep(900L)
        val id3 = java.util.UUID.randomUUID().toString()
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                channel,
                sessionId,
                p1,
                before,
                6L,
                reviewFacts = mapOf("M03" to id3),
            ),
        )
        assertEquals(6L, rt.testFloorAdmissionFactsEpochWatermark(sessionId))
        assertEquals("M01", rt.testFloorAdmissionFactsAuthorityModuleId(sessionId))
        rt.testConfigureSplitGroupAuthority(channel, "M03", "M01")
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M03",
                channel,
                sessionId,
                p3,
                before + "M04",
                7L,
            ),
        )
        assertEquals(6L, rt.testFloorAdmissionFactsEpochWatermark(sessionId))
        assertEquals("M01", rt.testFloorAdmissionFactsAuthorityModuleId(sessionId))
        hub.intercept = null
    }

    @Test fun w12_rejectedAuthoritySnapshot_preservesBindings() {
        val channel = "CH-W12"
        val sessionId = "grp:$channel"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val before = listOf("M01", "M02", "M03")
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(50013)
        rt.configureChannelMembership(channel, before)
        assertTrue(rt.testInjectGroupInvite("M01", channel, sessionId, "M01", p1, before))
        Thread.sleep(900L)
        val id3 = java.util.UUID.randomUUID().toString()
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M01",
                channel,
                sessionId,
                p1,
                before,
                6L,
                reviewFacts = mapOf("M03" to id3),
            ),
        )
        val wmBefore = rt.testFloorAdmissionFactsEpochWatermark(sessionId)
        val factsAuthBefore = rt.testFloorAdmissionFactsAuthorityModuleId(sessionId)
        val rosterBefore = rt.testGroupMemberModuleIds(sessionId).sorted()
        val epochBefore = rt.testRosterEpoch(sessionId)
        val bogus = java.util.UUID.randomUUID().toString()
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M03",
                channel,
                sessionId,
                p3,
                before,
                2L,
                reviewFacts = mapOf("M03" to bogus),
            ),
        )
        assertEquals(rosterBefore, rt.testGroupMemberModuleIds(sessionId).sorted())
        assertEquals(epochBefore, rt.testRosterEpoch(sessionId))
        assertEquals(wmBefore, rt.testFloorAdmissionFactsEpochWatermark(sessionId))
        assertEquals(factsAuthBefore, rt.testFloorAdmissionFactsAuthorityModuleId(sessionId))
        assertEquals(id3, rt.testActiveAdmissionId(sessionId, "M03"))
        hub.intercept = null
    }

    @Test fun w13_pruneSnapshot_withPending_doesNotDropPending() {
        val channel = "CH-W13"
        val sessionId = "grp:$channel"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val before = listOf("M01", "M02", "M03", "M04")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(channel, sessionId, "M01", before)
        rt.testConfigureSplitGroupAuthority(channel, "M01", "M03")
        val id3 = java.util.UUID.randomUUID().toString()
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(50013)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", channel, sessionId, p1, before, 6L))
        val pendingId = rt.testEnsureMemberPendingAdmission(sessionId, "M04")
        assertNotNull(pendingId)
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M03",
                channel,
                sessionId,
                p3,
                before.take(3),
                7L,
                reviewFacts = mapOf("M03" to id3),
            ),
        )
        assertEquals(pendingId, rt.testPendingAdmissionId(sessionId, "M04"))
        hub.intercept = null
    }

    @Test fun w09e_changedLowerWithPreviousFacts_converges() = changedFacts(2L, true)

    @Test fun w09f_changedHigherWithPreviousFacts_converges() = changedFacts(7L, true)

    @Test fun w09g_changedLowerNoEarlierFacts_converges() = changedFacts(2L, false)

  private fun changedFacts(epoch: Long, initialFacts: Boolean) {
        val ch = "CH-W09F-$epoch-$initialFacts"
        val sid = "grp:$ch"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val before = listOf("M01", "M02", "M03")
        val next = listOf("M02", "M03", "M04")
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(50013)
        rt.configureChannelMembership(ch, before)
        assertTrue(rt.testInjectGroupInvite("M01", ch, sid, "M01", p1, before))
        Thread.sleep(900L)
        val id3 = java.util.UUID.randomUUID().toString()
        val id4 = java.util.UUID.randomUUID().toString()
        val old = if (initialFacts) mapOf("M03" to id3) else emptyMap()
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", ch, sid, p1, before, 6L, reviewFacts = old))
        rt.testConfigureSplitGroupAuthority(ch, "M03", "M03")
        repeat(3) {
            assertTrue(
                rt.testInjectMembershipSnapshotInvite(
                    "M03",
                    ch,
                    sid,
                    p3,
                    next,
                    epoch,
                    reviewFacts = mapOf("M03" to id3, "M04" to id4),
                ),
            )
        }
        assertEquals(next, rt.testGroupMemberModuleIds(sid).sorted())
        assertEquals(id4, rt.testActiveAdmissionId(sid, "M04"))
        hub.intercept = null
    }

    @Test fun w09h_split_floorFactsOnly_doesNotAdvanceMembership() = splitFacts("M03")

    @Test fun w09i_split_unrelatedPeerIgnored() = splitFacts("M04")

    private fun splitFacts(sender: String) {
        val ch = "CH-W09H-$sender"
        val sid = "grp:$ch"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val before = listOf("M01", "M02", "M03")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", before)
        rt.testConfigureSplitGroupAuthority(ch, "M01", "M03")
        val id = java.util.UUID.randomUUID().toString()
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(if (sender == "M03") 50013 else 50014)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", ch, sid, p1, before, 6L))
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                sender,
                ch,
                sid,
                p3,
                before + "M04",
                9L,
                reviewFacts = mapOf("M03" to id),
            ),
        )
        assertEquals(before, rt.testGroupMemberModuleIds(sid).sorted())
        assertEquals(6L, rt.testRosterEpoch(sid))
        assertEquals(sender == "M03", rt.testActiveAdmissionId(sid, "M03") == id)
        hub.intercept = null
    }

    @Test fun w09j_localFloorBeforeFirstPtt_rejectsForeignRosterRewrite() {
        val ch = "CH-W09J"
        val sid = "grp:$ch"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val before = listOf("M01", "M02", "M03")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", before)
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(50013)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", ch, sid, p1, before, 6L))
        rt.testConfigureSplitGroupAuthority(ch, "M01", "M02")
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M03",
                ch,
                sid,
                p3,
                listOf("M02", "M03", "M04"),
                9L,
            ),
        )
        assertEquals(before, rt.testGroupMemberModuleIds(sid).sorted())
        assertEquals(6L, rt.testRosterEpoch(sid))
        hub.intercept = null
    }

    @Test fun w09k_healthyHostBeforeFirstPtt_rejectsHijack() {
        val ch = "CH-W09K"
        val sid = bootstrapThreeMemberGroup(ch)
        val rt = nodeM01.runtime
        val roster = rt.testGroupMemberModuleIds(sid).sorted()
        val epoch = rt.testRosterEpoch(sid)
        val owner = rt.testAuthorityBeliefModuleId(ch)
        hub.intercept = { _, _, _ -> true }
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M03",
                ch,
                sid,
                TestTalkbackNode.peerTarget(50013),
                listOf("M01", "M03"),
                epoch + 1L,
            ),
        )
        assertEquals(roster, rt.testGroupMemberModuleIds(sid).sorted())
        assertEquals(epoch, rt.testRosterEpoch(sid))
        assertEquals(owner, rt.testAuthorityBeliefModuleId(ch))
        hub.intercept = null
    }

    @Test fun w09l_prune_onlyRemoval() = pruneCase(false)

    @Test fun w09m_prune_removalAndChange() = pruneCase(true)

    private fun pruneCase(change: Boolean) {
        val ch = "CH-W09L-$change"
        val sid = "grp:$ch"
        val rt = nodeM02.runtime
        hub.intercept = { _, _, _ -> true }
        val before = listOf("M01", "M02", "M03", "M04")
        rt.testPrepareGroupSessionForPairwiseMeshAdmission(ch, sid, "M01", before)
        rt.testConfigureSplitGroupAuthority(ch, "M01", "M03")
        val id3 = java.util.UUID.randomUUID().toString()
        val id4 = java.util.UUID.randomUUID().toString()
        val p1 = TestTalkbackNode.peerTarget(50011)
        val p3 = TestTalkbackNode.peerTarget(50013)
        assertTrue(rt.testInjectMembershipSnapshotInvite("M01", ch, sid, p1, before, 6L))
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M03",
                ch,
                sid,
                p3,
                before,
                6L,
                reviewFacts = mapOf("M03" to id3, "M04" to id4),
            ),
        )
        val next3 = if (change) java.util.UUID.randomUUID().toString() else id3
        assertTrue(
            rt.testInjectMembershipSnapshotInvite(
                "M03",
                ch,
                sid,
                p3,
                before.take(3),
                7L,
                reviewFacts = mapOf("M03" to next3),
            ),
        )
        assertEquals(next3, rt.testActiveAdmissionId(sid, "M03"))
        assertEquals(null, rt.testActiveAdmissionId(sid, "M04"))
        hub.intercept = null
    }
}