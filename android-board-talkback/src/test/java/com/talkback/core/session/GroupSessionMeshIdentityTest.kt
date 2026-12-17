package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupSessionMeshIdentityTest {

    @Test
    fun meshIdentity_whitelistDispositions_whenAccepted() {
        val base = groupSession()
        for (disposition in listOf(
                SessionDisposition.ACTIVE,
                SessionDisposition.SUSPENDED,
                SessionDisposition.RESUMING
            )) {
            base.disposition = disposition
            assertTrue("expected valid for $disposition", base.isGroupMeshIdentityValid())
        }
    }

    @Test
    fun meshIdentity_rejectsTerminalAndYieldDispositions_whenAccepted() {
        val base = groupSession()
        for (disposition in listOf(
                SessionDisposition.TERMINATING,
                SessionDisposition.TERMINATED,
                SessionDisposition.YIELDED_TO_AUTHORITY,
                SessionDisposition.ABANDONED
            )) {
            base.disposition = disposition
            assertFalse("expected invalid for $disposition", base.isGroupMeshIdentityValid())
        }
    }

    @Test
    fun meshIdentity_requiresAccepted() {
        val session = groupSession()
        session.accepted = false
        session.disposition = SessionDisposition.ACTIVE
        assertFalse(session.isGroupMeshIdentityValid())
    }

    private fun groupSession(): TalkbackSession =
        TalkbackSession(
            id = "grp:test",
            type = SessionType.GROUP,
            local = EndpointAddress(ModuleId("M01"), EndpointId("E01")),
            channelId = "CH-TEST"
        ).apply { accepted = true }
}