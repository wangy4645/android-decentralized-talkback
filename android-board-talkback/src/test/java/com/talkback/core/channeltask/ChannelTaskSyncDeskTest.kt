package com.talkback.core.channeltask

import com.talkback.core.model.ChannelTaskPhase
import com.talkback.core.model.TaskAckPayload
import com.talkback.core.model.TaskClosePayload
import com.talkback.core.model.TaskIssuePayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Desk simulation of CT01–CT10 style flows using one [ChannelTaskController] per device.
 */
class ChannelTaskSyncDeskTest {
    @Test
    fun ct01_allConfirm_fiveOfFiveOnEveryDevice() {
        val net = Network()
        val payload = issueAllFive()
        net.issue(payload)
        listOf("M02", "M03", "M04", "M05").forEach { net.memberAck(it) }
        net.all().forEach { (id, ctrl) ->
            val snap = ctrl.snapshot(payload.taskId, 100L, id)!!
            assertEquals("device $id", 5, snap.ackedCount)
        }
    }

    @Test
    fun ct02_partialConfirm_threeOfFiveEverywhere() {
        val net = Network()
        val payload = issueAllFive()
        net.issue(payload)
        net.memberAck("M02")
        net.memberAck("M03")
        net.all().forEach { (id, ctrl) ->
            assertEquals(3, ctrl.snapshot(payload.taskId, 50L, id)!!.ackedCount)
        }
    }

    @Test
    fun ct04_outOfOrderProgress_keepsHighWaterMark() {
        val net = Network()
        val payload = issueAllFive()
        net.issue(payload)
        net.memberAck("M02")
        net.memberAck("M03")
        net.memberAck("M04")
        net.issuerBroadcastProgress()
        val before = net.device("M05").snapshot(payload.taskId, 10L, "M05")!!.ackedCount
        net.issuerFanoutProgress(listOf("M01", "M02", "M03"))
        val after = net.device("M05").snapshot(payload.taskId, 11L, "M05")!!.ackedCount
        assertEquals(before, after)
    }

    @Test
    fun ct05_missingProgressPacket_recoveredByNextBroadcast() {
        val net = Network()
        val payload = issueAllFive()
        net.issue(payload)
        net.memberAckOnlyOnIssuer("M02")
        net.memberAckOnlyOnIssuer("M03")
        net.issuerFanoutProgress(listOf("M01", "M02"))
        assertEquals(2, net.device("M05").snapshot(payload.taskId, 1L, "M05")!!.ackedCount)
        net.issuerFanoutProgress(listOf("M01", "M02", "M03"))
        assertEquals(3, net.device("M05").snapshot(payload.taskId, 2L, "M05")!!.ackedCount)
    }

    @Test
    fun ct10_naturalExpire_terminalFanoutAlignsAllDevices() {
        val net = Network()
        val payload = issueAllFive(deadline = 100L)
        net.issue(payload)
        listOf("M02", "M03", "M04", "M05").forEach { net.memberAck(it) }
        val maint = net.device("M01").issuerMaintenance("M01", nowMs = 150L)
        assertTrue(maint.single().needsTerminalFanout)
        val roster = net.device("M01").cumulativeAckListForTask(payload.taskId, 150L)!!
        net.issuerFanoutClose(ChannelTaskPhase.EXPIRED, roster)
        net.device("M01").markTerminalFanoutSent(payload.taskId)
        net.all().forEach { (id, ctrl) ->
            val snap = ctrl.snapshot(payload.taskId, 200L, id)!!
            assertEquals(ChannelTaskPhase.EXPIRED, snap.phase)
            assertEquals(5, snap.ackedCount)
        }
    }

    @Test
    fun ct07_nonIssuerProgressRejected() {
        val net = Network()
        val payload = issueAllFive()
        net.issue(payload)
        val forged = net.device("M02").onAckProgress(
            "M02",
            TaskAckPayload(payload.taskId, ackedBy = listOf("M01", "M02", "M03", "M04", "M05")),
            "M03",
            1L,
        )
        assertFalse(forged.progressed)
        assertEquals(1, forged.snapshot!!.ackedCount)
    }

    private fun issueAllFive(deadline: Long = 9_999_999_999L) = TaskIssuePayload(
        taskId = "task-1",
        channelId = "CH-01",
        title = "T",
        body = "",
        deadlineEpochMs = deadline,
        targets = listOf("M01", "M02", "M03", "M04", "M05"),
    )

    private class Network {
        private val devices = listOf("M01", "M02", "M03", "M04", "M05").associateWith {
            ChannelTaskController()
        }

        fun device(id: String) = devices.getValue(id)

        fun all() = devices

        fun issue(payload: TaskIssuePayload) {
            device("M01").createLocalIssue("M01", payload)
            listOf("M02", "M03", "M04", "M05").forEach { member ->
                device(member).onIssue("M01", payload, member, 1L)
            }
        }

        fun memberAck(member: String) {
            memberAckOnlyOnIssuer(member)
            issuerBroadcastProgress()
        }

        fun memberAckOnlyOnIssuer(member: String) {
            device(member).ackLocal("task-1", member, 2L)
            val onIssuer = device("M01").onMemberAck(member, TaskAckPayload("task-1"), "M01", 2L)
            assertTrue(onIssuer.progressed)
        }

        fun issuerBroadcastProgress() {
            val roster = device("M01").cumulativeAckListForTask("task-1", 3L)!!
            issuerFanoutProgress(roster)
        }

        fun issuerFanoutProgress(ackedBy: List<String>) {
            listOf("M02", "M03", "M04", "M05").forEach { member ->
                device(member).onAckProgress(
                    "M01",
                    TaskAckPayload("task-1", ackedBy = ackedBy),
                    member,
                    3L,
                )
            }
        }

        fun issuerFanoutClose(phase: ChannelTaskPhase, ackedBy: List<String>) {
            listOf("M02", "M03", "M04", "M05").forEach { member ->
                device(member).onClose(
                    "M01",
                    TaskClosePayload("task-1", phase, ackedBy),
                    member,
                    200L,
                )
            }
        }
    }
}