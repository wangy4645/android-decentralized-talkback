package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.FloorAdmissionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GroupHelloSenderActiveAdmissionTest {
    @Test fun b1_02_nonActiveOmitsDeclaration() {
        val session = groupSession("M02", LocalFloorAdmissionState.ACCEPT_SENT)
        assertNull(GroupHelloSenderActiveAdmission.senderActiveAdmissionIdForSession(session))
    }

    @Test fun b1_02_activeReturnsId() {
        val session = groupSession("M02", LocalFloorAdmissionState.ACTIVE)
        val id = FloorAdmissionId.generate()
        session.localGroupFloorAdmission.admissionId = id
        assertEquals(id.value, GroupHelloSenderActiveAdmission.senderActiveAdmissionIdForSession(session))
    }

    @Test fun retiredIdNotPublished() {
        val session = groupSession("M02", LocalFloorAdmissionState.ACTIVE)
        val id = FloorAdmissionId.generate()
        session.localGroupFloorAdmission.admissionId = id
        session.retiredLocalAdmissionIds.add(id.value)
        assertNull(GroupHelloSenderActiveAdmission.senderActiveAdmissionIdForSession(session))
    }

    private fun groupSession(moduleId: String, state: LocalFloorAdmissionState): TalkbackSession =
        TalkbackSession(
            "grp:CH-T",
            SessionType.GROUP,
            EndpointAddress(ModuleId(moduleId), EndpointId("E01")),
            "CH-T",
        ).also {
            it.accepted = true
            it.localGroupFloorAdmission.state = state
        }
}