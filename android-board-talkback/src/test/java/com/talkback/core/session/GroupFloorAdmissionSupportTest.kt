package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.FloorSnapshotDigest
import com.talkback.core.model.HelloPayload
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.FloorAdmissionId
import com.talkback.core.session.LocalFloorAdmissionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupFloorAdmissionSupportTest {

    private val local = EndpointAddress(ModuleId("M01"), EndpointId("E01"))

    private fun groupSession(rosterEpoch: Long = 1L): TalkbackSession =
        TalkbackSession("sess", SessionType.GROUP, local, "CH-01").also {
            it.rosterEpoch = rosterEpoch
        }

    @Test
    fun ensureHostSelfActive_assignsActiveForLocal() {
        val session = groupSession()
        GroupFloorAdmissionSupport.ensureHostSelfActive(session, "M01")
        val record = session.memberFloorAdmissionByModule["M01"]
        assertNotNull(record?.activeId)
        assertEquals(LocalFloorAdmissionState.ACTIVE, session.localGroupFloorAdmission.state)
    }

    @Test
    fun ensurePending_reusesPendingOnInviteRetry() {
        val session = groupSession()
        val first = GroupFloorAdmissionSupport.ensurePendingAdmission(session, "M03")!!
        val second = GroupFloorAdmissionSupport.ensurePendingAdmission(session, "M03")!!
        assertEquals(first, second)
    }

    @Test
    fun activate_movesPendingToActive() {
        val session = groupSession()
        val id = GroupFloorAdmissionSupport.ensurePendingAdmission(session, "M03")!!
        val verdict =
            GroupFloorAdmissionSupport.activateMemberAdmission(session, "M03", id)
        assertEquals(GroupAcceptAdmissionResult.ACTIVATED, verdict)
        assertEquals(id, GroupFloorAdmissionSupport.activeAdmissionId(session, "M03"))
        assertEquals(null, GroupFloorAdmissionSupport.pendingAdmissionId(session, "M03"))
    }

    @Test
    fun evaluate_rejectsStaleAcceptId() {
        val session = groupSession()
        val pending = GroupFloorAdmissionSupport.ensurePendingAdmission(session, "M03")!!
        GroupFloorAdmissionSupport.activateMemberAdmission(session, "M03", pending)
        val stale = FloorAdmissionId.generate()
        val verdict =
            GroupFloorAdmissionSupport.evaluateGroupAcceptAdmission(session, "M03", stale)
        assertEquals(GroupAcceptAdmissionResult.REJECTED_MISMATCH, verdict)
    }

    @Test
    fun confirmLocal_onlyFromAcceptSent() {
        val session = groupSession()
        val id = FloorAdmissionId.generate()
        session.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACCEPT_SENT
        session.localGroupFloorAdmission.admissionId = id
        assertTrue(GroupFloorAdmissionSupport.tryConfirmLocalAdmissionFromAuthoritySnapshot(session, id))
        assertEquals(LocalFloorAdmissionState.ACTIVE, session.localGroupFloorAdmission.state)
    }

    @Test
    fun unsolicitedSnapshot_doesNotActivateFromNone() {
        val session =
            TalkbackSession(
                "sess",
                SessionType.GROUP,
                EndpointAddress(ModuleId("M03"), EndpointId("E01")),
                "CH-01"
            )
        val applied =
            GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
                session,
                mapOf("M03" to "a"),
                "M01",
                "M01",
                snapshotRosterEpoch = 1L,
            )
        assertFalse(session.localGroupFloorAdmission.state == LocalFloorAdmissionState.ACTIVE)
        assertFalse(applied.applied)
    }

    @Test
    fun staleEpoch_rejectsOlderAdmissionFacts() {
        val session = groupSession(rosterEpoch = 3L)
        val stale =
            GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
                session,
                mapOf("M03" to "old-a"),
                "M01",
                "M01",
                snapshotRosterEpoch = 1L,
            )
        assertTrue(stale.rejectedStaleEpoch)
        assertEquals(null, GroupFloorAdmissionSupport.activeAdmissionId(session, "M03"))
    }

    @Test
    fun staleActiveFact_doesNotReplaceCurrentCycle() {
        val session =
            TalkbackSession(
                "sess",
                SessionType.GROUP,
                EndpointAddress(ModuleId("M03"), EndpointId("E01")),
                "CH-01"
            )
        val b = FloorAdmissionId.generate()
        val a = FloorAdmissionId.generate()
        GroupFloorAdmissionSupport.onInviteReceived(session, b)
        GroupFloorAdmissionSupport.onAcceptSent(session)
        GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
            session,
            mapOf("M03" to b.value),
            "M01",
            "M01",
            snapshotRosterEpoch = 1L,
        )
        GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
            session,
            mapOf("M03" to a.value),
            "M01",
            "M01",
            snapshotRosterEpoch = 1L,
        )
        assertEquals(b, session.localGroupFloorAdmission.admissionId)
        assertEquals(b, GroupFloorAdmissionSupport.activeAdmissionId(session, "M03"))
    }

    @Test
    fun cycleConflict_rejectsFactsForKnownMemberWithoutRecord() {
        val session = groupSession(rosterEpoch = 2L)
        GroupFloorAdmissionSupport.bindAdmissionFactsAuthority(session, "M01")
        GroupFloorAdmissionSupport.touchAdmissionFactsEpoch(session, "M01", 2L)
        session.groupMembers = listOf(EndpointAddress(ModuleId("M03"), EndpointId("E03")))
        val stale = FloorAdmissionId.generate()
        assertFalse(
            GroupFloorAdmissionSupport.admissionFactsCompatibleWithCurrentCycle(
                session,
                mapOf("M03" to stale.value),
                snapshotRosterEpoch = 1L,
            ),
        )
    }

    @Test
    fun acceptSent_rejectsConflictingLocalFactInSnapshot() {
        val session =
            TalkbackSession(
                "sess",
                SessionType.GROUP,
                EndpointAddress(ModuleId("M02"), EndpointId("E02")),
                "CH-01",
            )
        val candidate = FloorAdmissionId.generate()
        GroupFloorAdmissionSupport.onInviteReceived(session, candidate)
        GroupFloorAdmissionSupport.onAcceptSent(session)
        GroupFloorAdmissionSupport.touchAdmissionFactsEpoch(session, "M01", 1L)
        val stale = FloorAdmissionId.generate()
        assertFalse(
            GroupFloorAdmissionSupport.admissionFactsCompatibleWithCurrentCycle(
                session,
                mapOf("M02" to stale.value),
                snapshotRosterEpoch = 2L,
            ),
        )
    }

    @Test
    fun cycleConflict_reportsFirstRemoteIncumbentMismatch() {
        val session = groupSession(rosterEpoch = 2L)
        val incumbent = FloorAdmissionId.generate()
        val incoming = FloorAdmissionId.generate()
        session.memberFloorAdmissionByModule.getOrPut("M03") { MemberFloorAdmission() }.activeId = incumbent
        GroupFloorAdmissionSupport.bindAdmissionFactsAuthority(session, "M02")
        GroupFloorAdmissionSupport.touchAdmissionFactsEpoch(session, "M02", 2L)
        val check =
            GroupFloorAdmissionSupport.checkAdmissionFactsCompatibleWithCurrentCycle(
                session,
                mapOf("M03" to incoming.value),
                snapshotRosterEpoch = 2L,
                incomingAuthorityModuleId = "M02",
            )
        assertFalse(check.compatible)
        assertEquals("M03", check.conflict?.conflictModule)
        assertEquals(AdmissionFactConflictType.REMOTE_INCUMBENT_MISMATCH, check.conflict?.conflictType)
    }

    @Test
    fun cycleConflict_rejectsEntireSnapshot() {
        val session =
            TalkbackSession(
                "sess",
                SessionType.GROUP,
                EndpointAddress(ModuleId("M02"), EndpointId("E02")),
                "CH-01",
            )
        val current = FloorAdmissionId.generate()
        GroupFloorAdmissionSupport.onInviteReceived(session, current)
        GroupFloorAdmissionSupport.onAcceptSent(session)
        GroupFloorAdmissionSupport.touchAdmissionFactsEpoch(session, "M01", 1L)
        session.memberFloorAdmissionByModule.getOrPut("M02") { MemberFloorAdmission() }.activeId = current
        val stale = FloorAdmissionId.generate()
        val rejected =
            GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
                session,
                mapOf("M02" to stale.value, "M03" to stale.value),
                "M01",
                "M01",
                snapshotRosterEpoch = 2L,
            )
        assertTrue(rejected.rejectedCycleConflict)
        assertEquals(current, GroupFloorAdmissionSupport.activeAdmissionId(session, "M02"))
    }

    @Test
    fun watermark_blocksFactsAfterRosterForceAlign() {
        val session = groupSession(rosterEpoch = 3L)
        val a = FloorAdmissionId.generate()
        val b = FloorAdmissionId.generate()
        GroupFloorAdmissionSupport.bindAdmissionFactsAuthority(session, "M01")
        GroupFloorAdmissionSupport.touchAdmissionFactsEpoch(session, "M01", 3L)
        GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
            session,
            mapOf("M03" to b.value),
            "M01",
            "M01",
            snapshotRosterEpoch = 3L,
        )
        session.rosterEpoch = 1L
        val stale =
            GroupFloorAdmissionSupport.applyRemoteAdmissionFacts(
                session,
                mapOf("M03" to a.value),
                "M01",
                "M01",
                snapshotRosterEpoch = 1L,
            )
        assertTrue(stale.rejectedStaleEpoch)
        assertEquals(b, GroupFloorAdmissionSupport.activeAdmissionId(session, "M03"))
    }

    @Test
    fun helloSnapshot_rejectsMismatchedTargetAdmission() {
        val localM03 = EndpointAddress(ModuleId("M03"), EndpointId("E01"))
        val activeId = FloorAdmissionId.generate()
        val session =
            TalkbackSession("sess", SessionType.GROUP, localM03, "CH-01").also {
                it.floorAuthorityModuleId = ModuleId("M01")
                it.rosterEpoch = 1L
                it.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACTIVE
                it.localGroupFloorAdmission.admissionId = activeId
            }
        val payload =
            HelloPayload(
                moduleId = "M01",
                endpoints = emptyList(),
                channelId = "CH-01",
                membershipSessionId = "sess",
                membershipSessionType = SessionType.GROUP.name,
                rosterEpoch = 1L,
                floorSnapshot =
                    FloorSnapshotDigest(
                        epoch = 0L,
                        version = 1L,
                        ownerKey = "M01-E01",
                        targetAdmissionId = FloorAdmissionId.generate().value,
                    ),
            )
        assertFalse(
            GroupFloorAdmissionSupport.helloFloorSnapshotCompatibleWithSession(session, payload)
        )
    }

    @Test
    fun helloSnapshot_rejectsStaleRosterEpoch() {
        val session = groupSession(rosterEpoch = 3L).also {
            it.floorAdmissionFactsEpochWatermark = 2L
        }
        val payload =
            HelloPayload(
                moduleId = "M01",
                endpoints = emptyList(),
                channelId = "CH-01",
                membershipSessionId = "sess",
                membershipSessionType = SessionType.GROUP.name,
                rosterEpoch = 1L,
                floorSnapshot =
                    FloorSnapshotDigest(
                        epoch = 0L,
                        version = 1L,
                        ownerKey = "M03:E01",
                    ),
            )
        assertFalse(
            GroupFloorAdmissionSupport.helloFloorSnapshotCompatibleWithSession(session, payload)
        )
    }

    @Test
    fun admissionFactsApplyNeeded_detectsRemoteActivePrune() {
        val session = groupSession()
        session.floorAdmissionFactsAuthorityModuleId = "M01"
        session.floorAdmissionFactsEpochWatermark = 6L
        val id = FloorAdmissionId.generate()
        GroupFloorAdmissionSupport.activateMemberAdmission(session, "M04", id)
        val facts = mapOf("M03" to FloorAdmissionId.generate().value)
        assertTrue(
            GroupFloorAdmissionSupport.admissionFactsApplyNeeded(
                session,
                facts,
                7L,
                "M01",
                pruneToFactKeys = true,
            ),
        )
    }

    @Test
    fun revoke_clearsMemberState() {
        val session = groupSession()
        val id = GroupFloorAdmissionSupport.ensurePendingAdmission(session, "M03")!!
        GroupFloorAdmissionSupport.activateMemberAdmission(session, "M03", id)
        GroupFloorAdmissionSupport.revokeMemberAdmission(session, "M03")
        assertFalse(session.memberFloorAdmissionByModule.containsKey("M03"))
    }

    @Test
    fun admissionFactConflictDedup_allowsPeriodicRepeatAndNewSignature() {
        GroupFloorAdmissionDiag.resetForTests()
        val session = groupSession()
        val sig = "M03|REMOTE_INCUMBENT_MISMATCH|a|b|c|3|M02"
        val t0 = 1_000_000L
        val first = GroupFloorAdmissionDiag.shouldLogAdmissionFactConflict(session, sig, t0)
        assertEquals(true to false, first)
        val suppressed =
            GroupFloorAdmissionDiag.shouldLogAdmissionFactConflict(session, sig, t0 + 1_000L)
        assertEquals(false to false, suppressed)
        val periodic =
            GroupFloorAdmissionDiag.shouldLogAdmissionFactConflict(session, sig, t0 + 5_000L)
        assertEquals(true to true, periodic)
        val changed =
            GroupFloorAdmissionDiag.shouldLogAdmissionFactConflict(
                session,
                sig.replace("M03", "M04"),
                t0 + 5_001L,
            )
        assertEquals(true to false, changed)
        val newSession =
            TalkbackSession("sess", SessionType.GROUP, session.local, "CH-01")
        val fresh =
            GroupFloorAdmissionDiag.shouldLogAdmissionFactConflict(newSession, sig, t0 + 6_000L)
        assertEquals(true to false, fresh)
    }
}