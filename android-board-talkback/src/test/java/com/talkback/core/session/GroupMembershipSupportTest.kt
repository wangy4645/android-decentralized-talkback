package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.talkback.core.session.InviteState

class GroupMembershipSupportTest {

    private fun session(vararg memberIds: String): TalkbackSession {
        val local = ModuleId("M02")
        val s = TalkbackSession(
            id = "s1",
            type = SessionType.GROUP,
            local = EndpointAddress(local, EndpointId("E01")),
            channelId = "CH-01"
        )
        s.groupMembers = memberIds.map { EndpointAddress(ModuleId(it), EndpointId("E01")) }
        s.memberModules.addAll(memberIds.map { ModuleId(it) })
        GroupMembershipSupport.syncMembershipFromGroupMembers(s)
        return s
    }

    @Test
    fun suspectWithIceAlive_isActiveMember() {
        val s = session("M01", "M02", "M03")
        GroupMembershipSupport.markSuspect(s, "M01", System.currentTimeMillis())
        assertTrue(GroupMembershipSupport.isActiveMember(s, "M01", "CONNECTED"))
    }

    @Test
    fun onlineWithIceDead_notActiveMember() {
        val s = session("M01", "M02", "M03")
        assertFalse(GroupMembershipSupport.isActiveMember(s, "M01", "DISCONNECTED"))
    }

    @Test
    fun suspectWithIceDead_notActiveMember() {
        val s = session("M01", "M02", "M03")
        GroupMembershipSupport.markSuspect(s, "M01", System.currentTimeMillis())
        assertFalse(GroupMembershipSupport.isActiveMember(s, "M01", "DISCONNECTED"))
    }

    @Test
    fun evicted_notInActiveOrCanonical() {
        val s = session("M01", "M02", "M03")
        GroupMembershipSupport.markEvicted(s, "M01")
        s.groupMembers = s.groupMembers.filter { it.moduleId.value != "M01" }
        assertFalse(GroupMembershipSupport.canonicalMemberModuleIds(s).any { it.value == "M01" })
        val active = GroupMembershipSupport.activeMemberModuleIds(s) { "CONNECTED" }
        assertFalse(active.any { it.value == "M01" })
    }

    @Test
    fun w03_pendingModuleId_notEstablishedGroupMember() {
        val s = session("M01", "M02")
        s.pendingInviteeEndpoints["M03"] = EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        assertFalse(GroupMembershipSupport.isEstablishedGroupMember(s, "M03"))
    }

    @Test
    fun w03b_bootstrapPrefillInviting_notEstablished() {
        val s = session("M01", "M02")
        s.participants.getOrPut("M02") { ParticipantState(ModuleId("M02")) }.invite = InviteState.INVITING
        assertFalse(GroupMembershipSupport.isEstablishedGroupMember(s, "M02"))
    }

    @Test
    fun w06_authoritySnapshotConfirmed_establishedWithoutMeshOrAdmission() {
        val s = session("M01", "M02", "M03")
        s.rosterEpoch = 5L
        GroupMembershipSupport.recordAuthorityRosterConfirmation(s, 5L, listOf("M01", "M02", "M03"))
        assertTrue(GroupMembershipSupport.isEstablishedGroupMember(s, "M03"))
        GroupMembershipSupport.markEvicted(s, "M03")
        s.groupMembers = s.groupMembers.filter { it.moduleId.value != "M03" }
        assertFalse(GroupMembershipSupport.isEstablishedGroupMember(s, "M03"))
    }

    @Test
    fun w07_sameEpochDuplicateSnapshot_recordsAuthorityConfirmation() {
        val s = session("M01", "M02", "M03", "M04")
        val members = s.groupMembers
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s,
            s.rosterEpoch,
            0L,
            members,
            "M01",
            "M01",
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.IGNORED_STALE, result)
        assertTrue(GroupMembershipSupport.isAuthorityRosterConfirmedMember(s, "M03"))
    }

    @Test
    fun w08_siblingEvict_preservesOtherMemberConfirmation() {
        val s = session("M01", "M02", "M03", "M04")
        s.rosterEpoch = 5L
        GroupMembershipSupport.recordAuthorityRosterConfirmation(s, 5L, listOf("M01", "M02", "M03", "M04"))
        GroupMembershipSupport.bumpRosterEpoch(s)
        s.groupMembers = s.groupMembers.filter { it.moduleId.value != "M04" }
        GroupMembershipSupport.clearAuthorityRosterConfirmation(s, "M04")
        assertTrue(GroupMembershipSupport.isEstablishedGroupMember(s, "M03"))
        assertFalse(GroupMembershipSupport.isEstablishedGroupMember(s, "M04"))
    }

    @Test
    fun w09d_newMembershipAuthority_acceptsLowerEpochThanPriorAuthorityWatermark() {
        val s = session("M01", "M02", "M03")
        val m01Roster = s.groupMembers.toList()
        GroupMembershipSupport.applyMembershipSnapshot(s, 6L, 0L, m01Roster, "M01", "M01")
        val m03Roster =
            m01Roster.filter { it.moduleId.value != "M01" } +
                EndpointAddress(ModuleId("M04"), EndpointId("E01"))
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s,
            2L,
            0L,
            m03Roster,
            "M03",
            "M03",
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.APPLIED, result)
        assertEquals(2L, s.rosterEpoch)
        assertEquals("M03", s.membershipAuthoritySnapshotWatermarkModuleId)
        assertEquals(2L, s.membershipAuthoritySnapshotWatermarkMaxEpoch)
    }

    @Test
    fun w09d_sameMembershipAuthority_rejectsLateLowerEpoch() {
        val s = session("M01", "M02", "M03")
        val roster = s.groupMembers.toList()
        GroupMembershipSupport.applyMembershipSnapshot(s, 6L, 0L, roster, "M01", "M01")
        val trimmed = roster.filter { it.moduleId.value != "M03" }
        GroupMembershipSupport.applyMembershipSnapshot(s, 7L, 0L, trimmed, "M01", "M01")
        val late = GroupMembershipSupport.applyMembershipSnapshot(s, 6L, 0L, roster, "M01", "M01")
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.IGNORED_STALE, late)
    }

    @Test
    fun w09_lateAuthoritySnapshot_doesNotRestoreRemovedMember() {
        val s = session("M01", "M02", "M03")
        val three = s.groupMembers
        GroupMembershipSupport.applyMembershipSnapshot(s, 5L, 0L, three, "M01", "M01")
        val two = three.filter { it.moduleId.value != "M03" }
        GroupMembershipSupport.applyMembershipSnapshot(s, 6L, 0L, two, "M01", "M01")
        assertFalse(s.groupMembers.any { it.moduleId.value == "M03" })
        val late = GroupMembershipSupport.applyMembershipSnapshot(s, 5L, 0L, three, "M01", "M01")
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.IGNORED_STALE, late)
        assertFalse(s.groupMembers.any { it.moduleId.value == "M03" })
        assertFalse(GroupMembershipSupport.isAuthorityRosterConfirmedMember(s, "M03"))
    }

    @Test
    fun w01_w02_establishedCanonicalMember_recognizedExcludingEvicted() {
        val s = session("M01", "M02", "M03")
        s.meshCompletedModules.add("M03")
        assertTrue(GroupMembershipSupport.isEstablishedGroupMember(s, "M03"))
        assertFalse(GroupMembershipSupport.isEstablishedGroupMember(s, "M02"))
        GroupMembershipSupport.markEvicted(s, "M01")
        s.groupMembers = s.groupMembers.filter { it.moduleId.value != "M01" }
        assertFalse(GroupMembershipSupport.isEstablishedGroupMember(s, "M01"))
    }

    @Test
    fun bumpRosterEpoch_incrementsMonotonically() {
        val s = session("M02", "M03")
        assertEquals(1L, s.rosterEpoch)
        assertEquals(2L, GroupMembershipSupport.bumpRosterEpoch(s))
        assertEquals(3L, GroupMembershipSupport.bumpRosterEpoch(s))
    }

    @Test
    fun memberHash_stableForSameRoster() {
        val h1 = GroupMembershipSupport.memberHash("CH-01", 1L, listOf("M01", "M02", "M03"))
        val h2 = GroupMembershipSupport.memberHash("CH-01", 1L, listOf("M03", "M02", "M01"))
        assertEquals(h1, h2)
    }

    @Test
    fun memberHash_changesWhenRosterEpochChanges() {
        val h1 = GroupMembershipSupport.memberHash("CH-01", 1L, listOf("M01", "M02"))
        val h2 = GroupMembershipSupport.memberHash("CH-01", 2L, listOf("M01", "M02"))
        assertFalse(h1 == h2)
    }

    @Test
    fun applyMembershipSnapshot_advancesEpochWithoutMediaSideEffects() {
        val s = session("M01", "M02", "M03")
        assertEquals(1L, s.rosterEpoch)
        val updated = listOf(
            EndpointAddress(ModuleId("M01"), EndpointId("E01")),
            EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        )
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s, 2L, 0L, updated, "M01", "M01"
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.APPLIED, result)
        assertEquals(2L, s.rosterEpoch)
        assertEquals(2, s.groupMembers.size)
    }

    @Test
    fun applyMembershipSnapshot_forceAlignsWhenLocalEpochAheadFromAuthority() {
        val s = session("M01", "M02", "M03")
        s.rosterEpoch = 3L
        val authorityMembers = listOf(
            EndpointAddress(ModuleId("M01"), EndpointId("E01")),
            EndpointAddress(ModuleId("M02"), EndpointId("E01")),
            EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        )
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s, 2L, 0L, authorityMembers, "M01", "M01"
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.APPLIED, result)
        assertEquals(2L, s.rosterEpoch)
        assertEquals(3, s.groupMembers.size)
    }

    @Test
    fun applyMembershipSnapshot_monotonicEpoch_rejectsRegression() {
        val s = session("M01", "M02", "M03")
        s.rosterEpoch = 5L
        val authorityMembers = listOf(
            EndpointAddress(ModuleId("M01"), EndpointId("E01")),
            EndpointAddress(ModuleId("M02"), EndpointId("E01")),
            EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        )
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s, 4L, 0L, authorityMembers, "M01", "M01", monotonicEpoch = true
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.IGNORED_STALE, result)
        assertEquals(5L, s.rosterEpoch)
    }

    @Test
    fun applyMembershipSnapshot_rejectsHigherEpochFromNonAuthority() {
        val s = session("M01", "M03")
        assertEquals(1L, s.rosterEpoch)
        val followerMembers = listOf(
            EndpointAddress(ModuleId("M01"), EndpointId("E01")),
            EndpointAddress(ModuleId("M02"), EndpointId("E01")),
            EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        )
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s, 2L, 0L, followerMembers, "M03", "M01"
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.IGNORED_NOT_AUTHORITY, result)
        assertEquals(1L, s.rosterEpoch)
        assertEquals(2, s.groupMembers.size)
    }

    @Test
    fun removeCanonicalMember_dropsFromGroupMembersAndMemberModules() {
        val s = session("M01", "M02", "M03", "M04", "M05")
        GroupMembershipSupport.removeCanonicalMember(s, "M05")
        assertEquals(4, s.groupMembers.size)
        assertFalse(s.groupMembers.any { it.moduleId.value == "M05" })
        assertFalse(s.memberModules.any { it.value == "M05" })
        assertEquals(1L, s.rosterEpoch)
        val hashAfterLeave = GroupMembershipSupport.memberHashForSession(s)
        val fivePersonHash = GroupMembershipSupport.memberHash(
            "CH-01",
            1L,
            listOf("M01", "M02", "M03", "M04", "M05")
        )
        assertFalse(hashAfterLeave == fivePersonHash)
    }

    @Test
    fun ensureCanonicalMember_isIdempotentAndRestoresAfterLeave() {
        val s = session("M01", "M02", "M03", "M04")
        val m05 = EndpointAddress(ModuleId("M05"), EndpointId("E01"))
        GroupMembershipSupport.ensureCanonicalMember(s, m05)
        GroupMembershipSupport.ensureCanonicalMember(s, m05)
        assertEquals(1, s.groupMembers.count { it.moduleId.value == "M05" })
        assertTrue(s.memberModules.any { it.value == "M05" })
    }

    @Test
    fun applyMembershipSnapshot_sameEpochSameMembers_ignored() {
        val s = session("M01", "M02", "M03")
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s,
            1L,
            0L,
            s.groupMembers.toList(),
            "M01",
            "M01"
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.IGNORED_STALE, result)
        assertEquals(1L, s.rosterEpoch)
    }

    @Test
    fun isSameEpochAuthorityRosterReconfirm_trueAfterDuplicateAuthoritySnapshot() {
        val s = session("M01", "M02", "M03")
        val members = s.groupMembers.map { it.moduleId.value }
        GroupMembershipSupport.applyMembershipSnapshot(s, 1L, 0L, s.groupMembers.toList(), "M01", "M01")
        assertTrue(
            GroupMembershipSupport.isSameEpochAuthorityRosterReconfirm(s, 1L, members, "M01", "M01"),
        )
    }

    @Test
    fun isSameEpochAuthorityRosterReconfirm_falseWhenAuthorityWatermarkAhead() {
        val s = session("M01", "M02", "M03")
        GroupMembershipSupport.applyMembershipSnapshot(s, 1L, 0L, s.groupMembers.toList(), "M01", "M01")
        GroupMembershipSupport.applyMembershipSnapshot(
            s,
            3L,
            0L,
            s.groupMembers.toList(),
            "M01",
            "M01",
        )
        val members = s.groupMembers.map { it.moduleId.value }
        assertFalse(
            GroupMembershipSupport.isSameEpochAuthorityRosterReconfirm(s, 1L, members, "M01", "M01"),
        )
    }

    @Test
    fun applyMembershipSnapshot_higherEpochSameMembers_applied() {
        val s = session("M01", "M02", "M03")
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s,
            2L,
            0L,
            s.groupMembers.toList(),
            "M01",
            "M01"
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.APPLIED, result)
        assertEquals(2L, s.rosterEpoch)
        assertEquals(3, s.groupMembers.size)
    }

    @Test
    fun applyMembershipSnapshot_leaveThenRejoinUsesEpochNotMemberSetAlone() {
        val s = session("M01", "M02", "M03", "M04", "M05")
        GroupMembershipSupport.removeCanonicalMember(s, "M05")
        val four = s.groupMembers.toList()
        assertEquals(
            GroupMembershipSupport.MembershipSnapshotApplyResult.APPLIED,
            GroupMembershipSupport.applyMembershipSnapshot(s, 2L, 0L, four, "M01", "M01")
        )
        val five = four + EndpointAddress(ModuleId("M05"), EndpointId("E01"))
        val rejoin = GroupMembershipSupport.applyMembershipSnapshot(s, 3L, 0L, five, "M01", "M01")
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.APPLIED, rejoin)
        assertEquals(3L, s.rosterEpoch)
        assertTrue(s.groupMembers.any { it.moduleId.value == "M05" })
    }

    @Test
    fun applyMembershipSnapshot_sameEpochAuthorityHealsStaleRoster() {
        val s = session("M01", "M03")
        val authorityMembers = listOf(
            EndpointAddress(ModuleId("M01"), EndpointId("E01")),
            EndpointAddress(ModuleId("M02"), EndpointId("E01")),
            EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        )
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s, 1L, 0L, authorityMembers, "M01", "M01"
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.APPLIED, result)
        assertEquals(1L, s.rosterEpoch)
        assertEquals(3, s.groupMembers.size)
    }

    @Test
    fun applyMembershipSnapshot_sameEpochNonAuthorityIgnored() {
        val s = session("M01", "M03")
        val followerMembers = listOf(
            EndpointAddress(ModuleId("M01"), EndpointId("E01")),
            EndpointAddress(ModuleId("M02"), EndpointId("E01")),
            EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        )
        val result = GroupMembershipSupport.applyMembershipSnapshot(
            s, 1L, 0L, followerMembers, "M03", "M01"
        )
        assertEquals(GroupMembershipSupport.MembershipSnapshotApplyResult.IGNORED_NOT_AUTHORITY, result)
        assertEquals(2, s.groupMembers.size)
    }

    @Test
    fun memberHash_ignoresPendingInvitees() {
        val s = session("M01", "M03")
        val hashBefore = GroupMembershipSupport.memberHashForSession(s)
        s.pendingInviteeEndpoints["M02"] = EndpointAddress(ModuleId("M02"), EndpointId("E01"))
        val hashAfter = GroupMembershipSupport.memberHashForSession(s)
        assertEquals(hashBefore, hashAfter)
    }

    @Test
    fun replaceGroupMemberEndpoint_replacesStaleEndpointForExistingModule() {
        val s = session("M01", "M02", "M03")
        val rebound = GroupMembershipSupport.replaceGroupMemberEndpoint(
            s,
            "M03",
            EndpointId("E03")
        )
        assertEquals("M03-E01", rebound!!.oldEndpoint.key)
        assertEquals("M03-E03", rebound.newEndpoint.key)
        assertEquals(1, s.groupMembers.count { it.moduleId.value == "M03" })
        assertEquals("M03-E03", s.groupMembers.single { it.moduleId.value == "M03" }.key)
        assertEquals("M01-E01", s.groupMembers.single { it.moduleId.value == "M01" }.key)
    }

    @Test
    fun replaceGroupMemberEndpoint_noOpWhenModuleAbsentOrEndpointUnchanged() {
        val s = session("M01", "M03")
        assertNull(GroupMembershipSupport.replaceGroupMemberEndpoint(s, "M02", EndpointId("E03")))
        assertNull(GroupMembershipSupport.replaceGroupMemberEndpoint(s, "M03", EndpointId("E01")))
    }

    @Test
    fun replaceGroupMemberEndpoint_refreshesPendingInviteeEndpoint() {
        val s = session("M01", "M03")
        s.pendingInviteeEndpoints["M03"] = EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        GroupMembershipSupport.replaceGroupMemberEndpoint(s, "M03", EndpointId("E03"))
        assertEquals("M03-E03", s.pendingInviteeEndpoints["M03"]!!.key)
    }

    @Test
    fun canonicalMemberKeys_excludesPendingAndEvicted() {
        val s = session("M01", "M02", "M03")
        s.pendingInviteeEndpoints["M04"] = EndpointAddress(ModuleId("M04"), EndpointId("E01"))
        GroupMembershipSupport.markEvicted(s, "M03")
        assertEquals(listOf("M01-E01", "M02-E01"), GroupMembershipSupport.canonicalMemberKeys(s))
    }
}
