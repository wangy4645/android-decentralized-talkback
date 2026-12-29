package com.talkback.core.channeltask

import com.talkback.core.model.ChannelTaskPhase
import com.talkback.core.model.TaskAckPayload
import com.talkback.core.model.TaskClosePayload
import com.talkback.core.model.TaskIssuePayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelTaskControllerTest {
    @Test
    fun duplicateIssueResendsAckWhenAlreadyAcked() {
        val c = ChannelTaskController()
        val payload = issue()
        c.onIssue("M01", payload, "M03", nowMs = 1L)
        c.ackLocal("t1", "M03", nowMs = 2L)
        val again = c.onIssue("M01", payload, "M03", nowMs = 3L)
        assertTrue(again is ChannelTaskController.IssueResult.DuplicateResendAck)
    }

    @Test
    fun memberAckOnlyWhenProgressed() {
        val c = ChannelTaskController()
        c.createLocalIssue("M01", issue())
        val first = c.onMemberAck("M03", TaskAckPayload("t1"), "M01", nowMs = 1L)
        assertTrue(first.progressed)
        val dup = c.onMemberAck("M03", TaskAckPayload("t1"), "M01", nowMs = 2L)
        assertFalse(dup.progressed)
        val outsider = c.onMemberAck("M99", TaskAckPayload("t1"), "M01", nowMs = 3L)
        assertFalse(outsider.progressed)
    }

    @Test
    fun progressSyncMonotonic() {
        val c = ChannelTaskController()
        c.onIssue("M01", issue(targets = listOf("M01", "M02", "M03", "M04")), "M02", nowMs = 1L)
        val early = c.onAckProgress(
            "M01",
            TaskAckPayload("t1", ackedBy = listOf("M01", "M03", "M05")),
            "M02",
            nowMs = 2L,
        )
        assertTrue(early.progressed)
        assertEquals(2, early.snapshot!!.ackedCount)
        val late = c.onAckProgress(
            "M01",
            TaskAckPayload("t1", ackedBy = listOf("M01", "M03")),
            "M02",
            nowMs = 3L,
        )
        assertFalse(late.progressed)
        assertEquals(2, late.snapshot!!.ackedCount)
    }

    @Test
    fun rejectProgressFromNonIssuer() {
        val c = ChannelTaskController()
        c.onIssue("M01", issue(), "M03", nowMs = 1L)
        val res = c.onAckProgress(
            "M03",
            TaskAckPayload("t1", ackedBy = listOf("M01", "M03")),
            "M02",
            nowMs = 2L,
        )
        assertFalse(res.progressed)
        assertEquals(1, res.snapshot!!.ackedCount)
    }

    @Test
    fun finalCloseAppliesAckRosterAfterLocalExpire() {
        val c = ChannelTaskController()
        c.createLocalIssue("M01", issue(deadline = 100L, targets = listOf("M01", "M02", "M03")))
        c.onMemberAck("M02", TaskAckPayload("t1"), "M01", nowMs = 1L)
        c.onMemberAck("M03", TaskAckPayload("t1"), "M01", nowMs = 2L)
        val memberCtrl = ChannelTaskController()
        memberCtrl.onIssue("M01", issue(deadline = 100L, targets = listOf("M01", "M02", "M03")), "M02", nowMs = 1L)
        memberCtrl.ackLocal("t1", "M02", nowMs = 2L)
        val localExpired = memberCtrl.snapshot("t1", nowMs = 200L, "M02")!!
        assertEquals(ChannelTaskPhase.EXPIRED, localExpired.phase)
        assertEquals(ChannelTaskAckStatus.UNSYNCED, localExpired.members.first { it.moduleId == "M03" }.status)
        val fixed = memberCtrl.onClose(
            "M01",
            TaskClosePayload("t1", ChannelTaskPhase.EXPIRED, ackedBy = listOf("M01", "M02", "M03")),
            "M02",
            nowMs = 250L,
        )!!
        assertEquals(3, fixed.ackedCount)
        assertEquals(ChannelTaskAckStatus.ACKED, fixed.members.first { it.moduleId == "M03" }.status)
    }

    @Test
    fun issuerMaintenanceReportsTerminalFanoutWhenExpired() {
        val c = ChannelTaskController()
        c.createLocalIssue("M01", issue(deadline = 10L))
        assertTrue(c.openIssuerTaskIds("M01", nowMs = 5L).contains("t1"))
        val maint = c.issuerMaintenance("M01", nowMs = 11L)
        assertEquals(1, maint.size)
        assertTrue(maint.single().needsTerminalFanout)
        assertTrue(c.openIssuerTaskIds("M01", nowMs = 11L).isEmpty())
    }

    @Test
    fun issuerExpiryMarksFinalResultSyncedOnPublisher() {
        val c = ChannelTaskController()
        c.createLocalIssue("M01", issue(deadline = 10L, targets = listOf("M01", "M02", "M03")))
        c.onMemberAck("M02", TaskAckPayload("t1"), "M01", nowMs = 1L)
        val snap = c.issuerMaintenance("M01", nowMs = 20L).let {
            c.snapshot("t1", 20L, "M01")!!
        }
        assertEquals(ChannelTaskPhase.EXPIRED, snap.phase)
        assertEquals(ChannelTaskAckStatus.UNACKED, snap.members.first { it.moduleId == "M03" }.status)
        assertEquals(ChannelTaskAckStatus.ACKED, snap.members.first { it.moduleId == "M02" }.status)
    }

    @Test
    fun legacyCloseWithoutRosterDoesNotMarkFinalSynced() {
        val c = ChannelTaskController()
        c.onIssue("M01", issue(targets = listOf("M01", "M02", "M03")), "M03", nowMs = 1L)
        c.ackLocal("t1", "M03", nowMs = 2L)
        val after = c.onClose(
            "M01",
            TaskClosePayload("t1", ChannelTaskPhase.CLOSED, ackedBy = null),
            "M03",
            nowMs = 3L,
        )!!
        assertEquals(ChannelTaskAckStatus.UNSYNCED, after.members.first { it.moduleId == "M02" }.status)
    }

    @Test
    fun emptyRetryAfterDeadline() {
        val c = ChannelTaskController()
        c.createLocalIssue("M01", issue(deadline = 10L))
        assertTrue(c.pendingRetryTargets("t1", nowMs = 11L).isEmpty())
        assertEquals(ChannelTaskPhase.EXPIRED, c.snapshot("t1", 11L, "M01")!!.phase)
    }

    private fun issue(
        deadline: Long = 9_999_999_999L,
        targets: List<String> = listOf("M01", "M03"),
    ) = TaskIssuePayload(
        taskId = "t1",
        channelId = "CH-01",
        title = "Check north",
        body = "",
        deadlineEpochMs = deadline,
        targets = targets,
    )
}