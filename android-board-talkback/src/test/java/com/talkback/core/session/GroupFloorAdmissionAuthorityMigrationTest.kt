package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.FloorAdmissionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupFloorAdmissionAuthorityMigrationTest {

    private fun memberSession(moduleId: String = "M03"): TalkbackSession =
        TalkbackSession(
            "sess",
            SessionType.GROUP,
            EndpointAddress(ModuleId(moduleId), EndpointId("E01")),
            "CH-01",
        ).also {
            it.rosterEpoch = 1L
            it.anchorModuleId = ModuleId("M02")
        }

    private fun bindPending(session: TalkbackSession, id: FloorAdmissionId, authority: String) {
        val decision =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session = session,
                inviteAdmissionId = id,
                inviteFromModuleId = authority,
                confirmedAuthorityModuleId = authority,
                rejoin = false,
            )
        assertEquals(LocalAdmissionInviteDecision.BOUND, decision)
    }

    private fun activateLocal(session: TalkbackSession, id: FloorAdmissionId, authority: String) {
        GroupFloorAdmissionSupport.onAcceptSent(session)
        GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
            session,
            mapOf(session.local.moduleId.value to id.value),
            authority,
            authority,
            snapshotRosterEpoch = 1L,
        )
        assertEquals(LocalFloorAdmissionState.ACTIVE, session.localGroupFloorAdmission.state)
    }

    @Test
    fun a01_pendingMemberMigratesWhenAuthorityChanges() {
        val session = memberSession()
        val oldId = FloorAdmissionId.generate()
        val newId = FloorAdmissionId.generate()
        bindPending(session, oldId, "M02")
        session.anchorModuleId = ModuleId("M01")
        val decision =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session,
                newId,
                "M01",
                "M01",
                rejoin = false,
            )
        assertEquals(LocalAdmissionInviteDecision.MIGRATED, decision)
        assertEquals(LocalFloorAdmissionState.PENDING, session.localGroupFloorAdmission.state)
        assertEquals(newId, session.localGroupFloorAdmission.admissionId)
        assertEquals(
            newId.value,
            GroupFloorAdmissionSupport.admissionIdForAcceptEcho(session, newId.value),
        )
    }

    @Test
    fun a02_acceptSentEchoUsesNewAuthorityAdmissionId() {
        val session = memberSession()
        val oldId = FloorAdmissionId.generate()
        val newId = FloorAdmissionId.generate()
        bindPending(session, oldId, "M02")
        GroupFloorAdmissionSupport.onAcceptSent(session)
        session.anchorModuleId = ModuleId("M01")
        GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
            session,
            newId,
            "M01",
            "M01",
            rejoin = false,
        )
        assertEquals(LocalFloorAdmissionState.PENDING, session.localGroupFloorAdmission.state)
        assertEquals(
            newId.value,
            GroupFloorAdmissionSupport.admissionIdForAcceptEcho(session, newId.value),
        )
        assertNotEquals(
            oldId.value,
            GroupFloorAdmissionSupport.admissionIdForAcceptEcho(session, newId.value),
        )
    }

    @Test
    fun a03_activeMemberMigratesOnNewAuthorityFacts() {
        val session = memberSession("M04")
        val oldId = FloorAdmissionId.generate()
        val newId = FloorAdmissionId.generate()
        bindPending(session, oldId, "M02")
        activateLocal(session, oldId, "M02")
        session.memberFloorAdmissionByModule.getOrPut("M04") { MemberFloorAdmission() }.activeId = oldId
        session.anchorModuleId = ModuleId("M01")
        val migrated =
            GroupFloorAdmissionSupport.maybeMigrateLocalAdmissionFromAuthorityFacts(
                session,
                mapOf("M04" to newId.value, "M02" to FloorAdmissionId.generate().value),
                "M01",
                "M01",
            )
        assertTrue(migrated)
        assertEquals(LocalFloorAdmissionState.PENDING, session.localGroupFloorAdmission.state)
        assertEquals(newId, session.localGroupFloorAdmission.admissionId)
        assertNull(session.memberFloorAdmissionByModule["M04"]?.activeId)
        val applied =
            GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
                session,
                mapOf("M04" to newId.value, "M01" to FloorAdmissionId.generate().value),
                "M01",
                "M01",
                snapshotRosterEpoch = 1L,
            )
        assertFalse(applied.rejectedCycleConflict)
        assertEquals(newId, session.localGroupFloorAdmission.admissionId)
        assertEquals(LocalFloorAdmissionState.PENDING, session.localGroupFloorAdmission.state)
    }

    @Test
    fun a04_activeMemberMigratesOnNewAuthorityInvite() {
        val session = memberSession("M02")
        val oldId = FloorAdmissionId.generate()
        val newId = FloorAdmissionId.generate()
        bindPending(session, oldId, "M02")
        activateLocal(session, oldId, "M02")
        session.anchorModuleId = ModuleId("M01")
        val decision =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session,
                newId,
                "M01",
                "M01",
                rejoin = false,
            )
        assertEquals(LocalAdmissionInviteDecision.MIGRATED, decision)
        assertEquals(LocalFloorAdmissionState.PENDING, session.localGroupFloorAdmission.state)
        assertEquals(newId, session.localGroupFloorAdmission.admissionId)
    }

    @Test
    fun a05_lateOldAuthorityInviteDoesNotRollback() {
        val session = memberSession()
        val oldId = FloorAdmissionId.generate()
        val newId = FloorAdmissionId.generate()
        bindPending(session, oldId, "M02")
        session.anchorModuleId = ModuleId("M01")
        GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
            session,
            newId,
            "M01",
            "M01",
            rejoin = false,
        )
        val late =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session,
                oldId,
                "M02",
                "M01",
                rejoin = false,
            )
        assertEquals(LocalAdmissionInviteDecision.IGNORED_NOT_AUTHORITY, late)
        assertEquals(newId, session.localGroupFloorAdmission.admissionId)
    }

    @Test
    fun a06_duplicateAcceptRemainsIdempotentOnAuthority() {
        val session =
            TalkbackSession(
                "sess",
                SessionType.GROUP,
                EndpointAddress(ModuleId("M01"), EndpointId("E01")),
                "CH-01",
            )
        val pending = GroupFloorAdmissionSupport.ensurePendingAdmission(session, "M03")!!
        assertEquals(
            GroupAcceptAdmissionResult.ACTIVATED,
            GroupFloorAdmissionSupport.activateMemberAdmission(session, "M03", pending),
        )
        assertEquals(
            GroupAcceptAdmissionResult.IDEMPOTENT_ACTIVE,
            GroupFloorAdmissionSupport.evaluateGroupAcceptAdmission(session, "M03", pending),
        )
        val stale = FloorAdmissionId.generate()
        assertEquals(
            GroupAcceptAdmissionResult.REJECTED_MISMATCH,
            GroupFloorAdmissionSupport.evaluateGroupAcceptAdmission(session, "M03", stale),
        )
    }

    @Test
    fun a07_sameAuthorityDifferentIdWithoutNewCycleIsRejected() {
        val session = memberSession()
        val current = FloorAdmissionId.generate()
        val stale = FloorAdmissionId.generate()
        bindPending(session, current, "M01")
        GroupFloorAdmissionSupport.onAcceptSent(session)
        val decision =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session,
                stale,
                "M01",
                "M01",
                rejoin = false,
            )
        assertEquals(LocalAdmissionInviteDecision.IGNORED_STALE_CYCLE, decision)
        assertEquals(current, session.localGroupFloorAdmission.admissionId)
    }

    @Test
    fun a08_sameAuthorityRejoinDoesNotReplaceActiveCycle() {
        val session = memberSession()
        val current = FloorAdmissionId.generate()
        val next = FloorAdmissionId.generate()
        bindPending(session, current, "M01")
        activateLocal(session, current, "M01")
        val decision =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session,
                next,
                "M01",
                "M01",
                rejoin = true,
            )
        assertEquals(LocalAdmissionInviteDecision.IGNORED_STALE_CYCLE, decision)
        assertEquals(current, session.localGroupFloorAdmission.admissionId)
        assertEquals(LocalFloorAdmissionState.ACTIVE, session.localGroupFloorAdmission.state)
    }

    @Test
    fun a11_lateRejoinCannotRollbackActiveIdentity() {
        val session = memberSession()
        val first = FloorAdmissionId.generate()
        val second = FloorAdmissionId.generate()
        bindPending(session, first, "M01")
        activateLocal(session, first, "M01")
        GroupFloorAdmissionSupport.revokeMemberAdmission(session, "M03")
        val rebound =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session,
                second,
                "M01",
                "M01",
                rejoin = true,
            )
        assertEquals(LocalAdmissionInviteDecision.BOUND, rebound)
        GroupFloorAdmissionSupport.onAcceptSent(session)
        GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
            session,
            mapOf("M03" to second.value),
            "M01",
            "M01",
            snapshotRosterEpoch = 1L,
        )
        assertEquals(LocalFloorAdmissionState.ACTIVE, session.localGroupFloorAdmission.state)
        val late =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session,
                first,
                "M01",
                "M01",
                rejoin = true,
            )
        assertEquals(LocalAdmissionInviteDecision.IGNORED_STALE_CYCLE, late)
        assertEquals(second, session.localGroupFloorAdmission.admissionId)
        assertEquals(LocalFloorAdmissionState.ACTIVE, session.localGroupFloorAdmission.state)
    }

    @Test
    fun a12_factsMigrationLeavesPendingUntilAcceptConfirm() {
        val session = memberSession("M04")
        val oldId = FloorAdmissionId.generate()
        val newId = FloorAdmissionId.generate()
        val authoritySelfId = FloorAdmissionId.generate()
        bindPending(session, oldId, "M02")
        activateLocal(session, oldId, "M02")
        session.anchorModuleId = ModuleId("M01")
        val applied =
            GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
                session,
                mapOf("M04" to newId.value, "M01" to authoritySelfId.value),
                "M01",
                "M01",
                snapshotRosterEpoch = 1L,
            )
        assertFalse(applied.rejectedCycleConflict)
        assertEquals(LocalFloorAdmissionState.PENDING, session.localGroupFloorAdmission.state)
        assertEquals(newId, session.localGroupFloorAdmission.admissionId)
        assertTrue(GroupFloorAdmissionSupport.shouldAttemptResync(session, nowMs = 1L))
        GroupFloorAdmissionSupport.onAcceptSent(session)
        val confirmed =
            GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
                session,
                mapOf("M04" to newId.value, "M01" to authoritySelfId.value),
                "M01",
                "M01",
                snapshotRosterEpoch = 1L,
            )
        assertFalse(confirmed.rejectedCycleConflict)
        assertEquals(LocalFloorAdmissionState.ACTIVE, session.localGroupFloorAdmission.state)
        assertEquals(newId, session.localGroupFloorAdmission.admissionId)
    }

    @Test
    fun a09_migrationKeepsOtherMemberRecords() {
        val session = memberSession()
        val oldId = FloorAdmissionId.generate()
        val newId = FloorAdmissionId.generate()
        val otherId = FloorAdmissionId.generate()
        bindPending(session, oldId, "M02")
        session.memberFloorAdmissionByModule["M04"] = MemberFloorAdmission(activeId = otherId)
        session.anchorModuleId = ModuleId("M01")
        GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
            session,
            newId,
            "M01",
            "M01",
            rejoin = false,
        )
        assertEquals(otherId, session.memberFloorAdmissionByModule["M04"]?.activeId)
        assertEquals("sess", session.id)
        assertEquals(SessionType.GROUP, session.type)
    }

    @Test
    fun a10_nonAuthorityInviteDoesNotChangeAdmission() {
        val session = memberSession()
        val current = FloorAdmissionId.generate()
        bindPending(session, current, "M02")
        val decision =
            GroupFloorAdmissionSupport.prepareLocalAdmissionForAuthorityInvite(
                session,
                FloorAdmissionId.generate(),
                "M04",
                "M02",
                rejoin = false,
            )
        assertEquals(LocalAdmissionInviteDecision.IGNORED_NOT_AUTHORITY, decision)
        assertEquals(current, session.localGroupFloorAdmission.admissionId)
        assertEquals(LocalFloorAdmissionState.PENDING, session.localGroupFloorAdmission.state)
    }
}
