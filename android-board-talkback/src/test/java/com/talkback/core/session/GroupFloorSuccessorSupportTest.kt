package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.FloorAdmissionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupFloorSuccessorSupportTest {
    private val store = GroupAdmissionReadyObservationStore(successionFreshnessMs = 6_000L)
    private val sid = "grp:CH-B2"
    private fun session(vararg members: String, local: String = "M02"): TalkbackSession =
        TalkbackSession(sid, SessionType.GROUP, EndpointAddress(ModuleId(local), EndpointId("E1")), "CH-B2").also { s ->
            s.accepted = true
            s.groupMembers =
                members.mapIndexed { i, m ->
                    EndpointAddress(ModuleId(m), EndpointId("E%02d".format(i + 1)))
                }
            members.filter { it != local }.forEach { m ->
                val id = GroupFloorAdmissionSupport.ensurePendingAdmission(s, m)!!
                GroupFloorAdmissionSupport.activateMemberAdmission(s, m, id)
                s.meshCompletedModules.add(m)
            }
            GroupMembershipSupport.recordAuthorityRosterConfirmation(s, 1L, members.toList())
        }

    @Test fun b02_localAcceptSentNotEligible() {
        val s = session("M01", "M02", "M03", local = "M02")
        val id = FloorAdmissionId.generate()
        s.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACCEPT_SENT
        s.localGroupFloorAdmission.admissionId = id
        assertFalse(GroupFloorSuccessorSupport.localEstablishedActive(s, "M02"))
    }

    @Test fun missingActiveFact_blocksRemoteSuccession() {
        val s = session("M01", "M02", "M03", local = "M02")
        val declared = FloorAdmissionId.generate().value
        s.memberFloorAdmissionByModule.remove("M03")
        store.applyFromHello(sid, s.groupAdmissionReadyScope, "M03", true, declared, 10L, 1L, 100L, 100L)
        assertFalse(
            GroupFloorSuccessorSupport.remoteSuccessionEligible(s, store, "M03", 100L, 100L),
        )
    }

    @Test fun admissionIdConflict_blocksRemoteSuccession() {
        val s = session("M01", "M02", "M03", local = "M02")
        val known = requireNotNull(GroupFloorAdmissionSupport.activeAdmissionId(s, "M03")).value
        val conflict = FloorAdmissionId.generate().value
        store.applyFromHello(sid, s.groupAdmissionReadyScope, "M03", true, conflict, 10L, 1L, 100L, 100L)
        assertFalse(
            GroupFloorSuccessorSupport.remoteSuccessionEligible(s, store, "M03", 100L, 100L),
        )
        store.applyFromHello(sid, s.groupAdmissionReadyScope, "M03", true, known, 20L, 1L, 101L, 101L)
        assertTrue(
            GroupFloorSuccessorSupport.remoteSuccessionEligible(s, store, "M03", 101L, 101L),
        )
    }

    @Test fun eligibleSuccessor_skipsIneligibleMembershipAuthority() {
        val s = session("M01", "M02", "M03", local = "M02")
        s.floorAuthorityModuleId = ModuleId("M01")
        val m02Id = FloorAdmissionId.generate()
        s.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACCEPT_SENT
        s.localGroupFloorAdmission.admissionId = m02Id
        val m03Id = requireNotNull(GroupFloorAdmissionSupport.activeAdmissionId(s, "M03")).value
        store.applyFromHello(sid, s.groupAdmissionReadyScope, "M03", true, m03Id, 5L, 1L, 10L, 10L)
        val live = setOf(ModuleId("M02"), ModuleId("M03"))
        val picked =
            GroupFloorSuccessorSupport.eligibleSuccessor(
                session = s,
                store = store,
                liveMembers = live,
                localModuleId = ModuleId("M02"),
                membershipAuthorityId = "M02",
                electAmong = { c -> c.minByOrNull { it.value } },
                nowMs = 10L,
                nowElapsedMs = 10L,
            )
        assertEquals(ModuleId("M03"), picked)
    }

    @Test fun localActiveButAbsentFromCanonicalRoster_notEligible() {
        val s = session("M01", "M03", local = "M02")
        s.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACTIVE
        s.localGroupFloorAdmission.admissionId = FloorAdmissionId.generate()
        assertFalse(GroupFloorSuccessorSupport.localEstablishedActive(s, "M02"))
        val m03Id = requireNotNull(GroupFloorAdmissionSupport.activeAdmissionId(s, "M03")).value
        store.applyFromHello(sid, s.groupAdmissionReadyScope, "M03", true, m03Id, 5L, 1L, 10L, 10L)
        val picked =
            GroupFloorSuccessorSupport.eligibleSuccessor(
                session = s,
                store = store,
                liveMembers = setOf(ModuleId("M02"), ModuleId("M03")),
                localModuleId = ModuleId("M02"),
                membershipAuthorityId = "M01",
                electAmong = { c -> c.minByOrNull { it.value } },
                nowMs = 10L,
                nowElapsedMs = 10L,
            )
        assertEquals(ModuleId("M03"), picked)
    }

    @Test fun eligibleSuccessor_emptyWhenNobodyQualified() {
        val s = session("M01", "M02", "M03", local = "M02")
        s.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACCEPT_SENT
        s.localGroupFloorAdmission.admissionId = FloorAdmissionId.generate()
        val picked =
            GroupFloorSuccessorSupport.eligibleSuccessor(
                session = s,
                store = store,
                liveMembers = setOf(ModuleId("M02"), ModuleId("M03")),
                localModuleId = ModuleId("M02"),
                membershipAuthorityId = "M02",
                electAmong = { c -> c.firstOrNull() },
                nowMs = 10L,
                nowElapsedMs = 10L,
            )
        assertNull(picked)
    }
}