package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.FloorAdmissionId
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
    fun revoke_clearsMemberState() {
        val session = groupSession()
        val id = GroupFloorAdmissionSupport.ensurePendingAdmission(session, "M03")!!
        GroupFloorAdmissionSupport.activateMemberAdmission(session, "M03", id)
        GroupFloorAdmissionSupport.revokeMemberAdmission(session, "M03")
        assertFalse(session.memberFloorAdmissionByModule.containsKey("M03"))
    }
}