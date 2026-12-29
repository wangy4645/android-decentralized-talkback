package com.talkback.core.channeltask

import com.talkback.core.model.ChannelTaskPhase
import com.talkback.core.model.TaskAckPayload
import com.talkback.core.model.TaskClosePayload
import com.talkback.core.model.TaskIssuePayload
import java.util.concurrent.ConcurrentHashMap

enum class ChannelTaskAckStatus {
    PENDING,
    ACKED,
    UNACKED,
    /** Deadline passed locally but issuer final roster not received yet. */
    UNSYNCED,
}

data class ChannelTaskMember(
    val moduleId: String,
    val status: ChannelTaskAckStatus,
)

data class ChannelTaskSnapshot(
    val taskId: String,
    val channelId: String,
    val issuerModuleId: String,
    val title: String,
    val body: String,
    val deadlineEpochMs: Long,
    val phase: ChannelTaskPhase,
    val members: List<ChannelTaskMember>,
    val localAcked: Boolean,
) {
    val ackedCount: Int get() = members.count { it.status == ChannelTaskAckStatus.ACKED }
    val targetCount: Int get() = members.size
    val needsLocalAck: Boolean get() = phase == ChannelTaskPhase.OPEN && !localAcked
    val cumulativeAckedModuleIds: List<String>
        get() = members.filter { it.status == ChannelTaskAckStatus.ACKED }.map { it.moduleId }
}

data class ChannelTaskAckApplyResult(
    val snapshot: ChannelTaskSnapshot?,
    val progressed: Boolean,
)

data class ChannelTaskIssuerMaintenance(
    val taskId: String,
    val phase: ChannelTaskPhase,
    val needsTerminalFanout: Boolean,
    val openNeedsIssueRetry: Boolean,
    val needsProgressResend: Boolean,
)

internal data class MutableChannelTask(
    val taskId: String,
    val channelId: String,
    val issuerModuleId: String,
    val title: String,
    val body: String,
    val deadlineEpochMs: Long,
    val targets: List<String>,
    val acked: MutableSet<String>,
    var phase: ChannelTaskPhase,
    var localConfirmSubmitted: Boolean = false,
    var finalResultSynced: Boolean = false,
    var terminalFanoutSent: Boolean = false,
)

class ChannelTaskController {
    private val tasks = ConcurrentHashMap<String, MutableChannelTask>()

    fun snapshot(taskId: String, nowMs: Long, localModuleId: String): ChannelTaskSnapshot? {
        expireIfDue(taskId, nowMs)
        val task = tasks[taskId] ?: return null
        return toSnapshot(task, localModuleId)
    }

    fun list(channelId: String, nowMs: Long, localModuleId: String): List<ChannelTaskSnapshot> {
        tasks.keys.forEach { expireIfDue(it, nowMs) }
        return tasks.values
            .filter { it.channelId == channelId }
            .map { toSnapshot(it, localModuleId) }
            .sortedWith(
                compareBy<ChannelTaskSnapshot> {
                    when (it.phase) {
                        ChannelTaskPhase.OPEN -> 0
                        ChannelTaskPhase.CLOSED, ChannelTaskPhase.EXPIRED -> 1
                    }
                }.thenByDescending { it.deadlineEpochMs }
            )
    }

    fun createLocalIssue(
        issuerModuleId: String,
        payload: TaskIssuePayload,
    ): ChannelTaskSnapshot {
        val issuer = issuerModuleId.uppercase()
        val acked = mutableSetOf(issuer)
        val task = MutableChannelTask(
            taskId = payload.taskId,
            channelId = payload.channelId,
            issuerModuleId = issuer,
            title = payload.title,
            body = payload.body,
            deadlineEpochMs = payload.deadlineEpochMs,
            targets = payload.targets.map { it.uppercase() },
            acked = acked,
            phase = ChannelTaskPhase.OPEN,
        )
        tasks[payload.taskId] = task
        return toSnapshot(task, issuer)
    }

    fun onIssue(
        issuerModuleId: String,
        payload: TaskIssuePayload,
        localModuleId: String,
        nowMs: Long,
    ): IssueResult {
        val local = localModuleId.uppercase()
        val issuer = issuerModuleId.uppercase()
        if (!payload.targets.map { it.uppercase() }.contains(local) && local != issuer) {
            return IssueResult.Ignored
        }
        val existing = tasks[payload.taskId]
        if (existing != null) {
            expireIfDue(existing.taskId, nowMs)
            val latest = tasks[payload.taskId] ?: existing
            val shouldReack = latest.phase == ChannelTaskPhase.OPEN &&
                local in latest.targets &&
                (local in latest.acked || latest.localConfirmSubmitted)
            return if (shouldReack) IssueResult.DuplicateResendAck(toSnapshot(latest, local))
            else IssueResult.Duplicate(toSnapshot(latest, local))
        }
        val acked = mutableSetOf(issuer)
        if (local == issuer) acked += local
        val task = MutableChannelTask(
            taskId = payload.taskId,
            channelId = payload.channelId,
            issuerModuleId = issuer,
            title = payload.title,
            body = payload.body,
            deadlineEpochMs = payload.deadlineEpochMs,
            targets = payload.targets.map { it.uppercase() },
            acked = acked,
            phase = ChannelTaskPhase.OPEN,
        )
        expireIfDueLocked(task, nowMs)
        tasks[payload.taskId] = task
        return IssueResult.New(toSnapshot(task, local))
    }

    /**
     * Member → issuer: confirms [fromModuleId] only (payload must not carry ackedBy).
     */
    fun onMemberAck(
        fromModuleId: String,
        payload: TaskAckPayload,
        localIssuerModuleId: String,
        nowMs: Long,
    ): ChannelTaskAckApplyResult {
        if (payload.ackedBy != null) {
            return ChannelTaskAckApplyResult(null, progressed = false)
        }
        val from = fromModuleId.uppercase()
        val issuer = localIssuerModuleId.uppercase()
        val task = tasks[payload.taskId] ?: return ChannelTaskAckApplyResult(null, progressed = false)
        if (task.issuerModuleId != issuer) {
            return ChannelTaskAckApplyResult(null, progressed = false)
        }
        expireIfDue(task.taskId, nowMs)
        val latest = tasks[payload.taskId] ?: return ChannelTaskAckApplyResult(null, progressed = false)
        val snap = toSnapshot(latest, issuer)
        if (latest.phase != ChannelTaskPhase.OPEN) {
            return ChannelTaskAckApplyResult(snap, progressed = false)
        }
        if (from !in latest.targets) {
            return ChannelTaskAckApplyResult(snap, progressed = false)
        }
        if (from in latest.acked) {
            return ChannelTaskAckApplyResult(snap, progressed = false)
        }
        latest.acked += from
        return ChannelTaskAckApplyResult(toSnapshot(latest, issuer), progressed = true)
    }

    /**
     * Issuer → members: cumulative ack roster (monotonic merge, never removes confirmed members).
     */
    fun onAckProgress(
        issuerModuleId: String,
        payload: TaskAckPayload,
        localModuleId: String,
        nowMs: Long,
    ): ChannelTaskAckApplyResult {
        val list = payload.ackedBy ?: return ChannelTaskAckApplyResult(null, progressed = false)
        val issuer = issuerModuleId.uppercase()
        val latest = tasks[payload.taskId] ?: return ChannelTaskAckApplyResult(null, progressed = false)
        if (issuer != latest.issuerModuleId) {
            return ChannelTaskAckApplyResult(
                toSnapshot(latest, localModuleId),
                progressed = false,
            )
        }
        expireIfDue(latest.taskId, nowMs)
        val task = tasks[payload.taskId] ?: return ChannelTaskAckApplyResult(null, progressed = false)
        if (task.phase != ChannelTaskPhase.OPEN) {
            return ChannelTaskAckApplyResult(toSnapshot(task, localModuleId), progressed = false)
        }
        val before = task.acked.size
        mergeAllowedAcks(task, list)
        val progressed = task.acked.size > before
        return ChannelTaskAckApplyResult(
            toSnapshot(task, localModuleId),
            progressed = progressed,
        )
    }

    fun ackLocal(taskId: String, localModuleId: String, nowMs: Long): ChannelTaskSnapshot? {
        val local = localModuleId.uppercase()
        val task = tasks[taskId] ?: return null
        expireIfDue(taskId, nowMs)
        val latest = tasks[taskId] ?: return null
        if (latest.phase != ChannelTaskPhase.OPEN) return toSnapshot(latest, local)
        if (local == latest.issuerModuleId) return toSnapshot(latest, local)
        if (local !in latest.targets) return toSnapshot(latest, local)
        latest.localConfirmSubmitted = true
        latest.acked += local
        return toSnapshot(latest, local)
    }

    fun onClose(
        fromModuleId: String,
        payload: TaskClosePayload,
        localModuleId: String,
        nowMs: Long,
    ): ChannelTaskSnapshot? {
        val from = fromModuleId.uppercase()
        val task = tasks[payload.taskId] ?: return null
        expireIfDue(task.taskId, nowMs)
        val latest = tasks[payload.taskId] ?: return null
        if (from != latest.issuerModuleId) {
            return toSnapshot(latest, localModuleId)
        }
        if (payload.ackedBy != null) {
            applyFinalAckRoster(latest, payload.ackedBy)
            latest.finalResultSynced = true
        }
        if (latest.phase == ChannelTaskPhase.OPEN) {
            latest.phase = if (payload.phase == ChannelTaskPhase.EXPIRED) {
                ChannelTaskPhase.EXPIRED
            } else {
                ChannelTaskPhase.CLOSED
            }
        }
        return toSnapshot(latest, localModuleId)
    }

    fun closeLocal(taskId: String, issuerModuleId: String, nowMs: Long): ChannelTaskSnapshot? {
        val issuer = issuerModuleId.uppercase()
        return onClose(
            issuer,
            TaskClosePayload(
                taskId = taskId,
                phase = ChannelTaskPhase.CLOSED,
                ackedBy = tasks[taskId]?.let { cumulativeAckList(it) },
            ),
            issuer,
            nowMs,
        )?.also { tasks[taskId]?.terminalFanoutSent = true }
    }

    fun markTerminalFanoutSent(taskId: String) {
        tasks[taskId]?.terminalFanoutSent = true
    }

    fun pendingRetryTargets(taskId: String, nowMs: Long): List<String> {
        expireIfDue(taskId, nowMs)
        val task = tasks[taskId] ?: return emptyList()
        if (task.phase != ChannelTaskPhase.OPEN) return emptyList()
        return task.targets.filter { it !in task.acked }
    }

    fun openIssuerTaskIds(issuerModuleId: String, nowMs: Long): List<String> {
        val issuer = issuerModuleId.uppercase()
        return tasks.values.mapNotNull { task ->
            if (task.issuerModuleId != issuer) return@mapNotNull null
            expireIfDue(task.taskId, nowMs)
            val latest = tasks[task.taskId] ?: return@mapNotNull null
            if (latest.phase == ChannelTaskPhase.OPEN) latest.taskId else null
        }
    }

    fun issuerMaintenance(
        issuerModuleId: String,
        nowMs: Long,
    ): List<ChannelTaskIssuerMaintenance> {
        val issuer = issuerModuleId.uppercase()
        return tasks.values.mapNotNull { task ->
            if (task.issuerModuleId != issuer) return@mapNotNull null
            expireIfDue(task.taskId, nowMs)
            val latest = tasks[task.taskId] ?: return@mapNotNull null
            if (latest.phase != ChannelTaskPhase.OPEN && !latest.finalResultSynced) {
                latest.finalResultSynced = true
            }
            val pending = latest.targets.filter { it !in latest.acked }
            ChannelTaskIssuerMaintenance(
                taskId = latest.taskId,
                phase = latest.phase,
                needsTerminalFanout = latest.phase != ChannelTaskPhase.OPEN &&
                    !latest.terminalFanoutSent,
                openNeedsIssueRetry = latest.phase == ChannelTaskPhase.OPEN && pending.isNotEmpty(),
                needsProgressResend = latest.phase == ChannelTaskPhase.OPEN && latest.acked.size > 1,
            )
        }
    }

    fun cumulativeAckListForTask(taskId: String, nowMs: Long): List<String>? {
        expireIfDue(taskId, nowMs)
        val task = tasks[taskId] ?: return null
        return cumulativeAckList(task)
    }

    private fun cumulativeAckList(task: MutableChannelTask): List<String> {
        return task.targets.filter { it in task.acked }.distinct()
    }

    private fun mergeAllowedAcks(task: MutableChannelTask, ackedBy: List<String>) {
        val allowed = ackedBy.map { it.uppercase() }.filter { it in task.targets }.toSet()
        task.acked.add(task.issuerModuleId)
        task.acked.addAll(allowed)
    }

    private fun applyFinalAckRoster(task: MutableChannelTask, ackedBy: List<String>?) {
        if (ackedBy == null) return
        val allowed = ackedBy.map { it.uppercase() }.filter { it in task.targets }.toSet()
        task.acked.clear()
        task.acked.add(task.issuerModuleId)
        task.acked.addAll(allowed)
    }

    private fun expireIfDue(taskId: String, nowMs: Long) {
        val task = tasks[taskId] ?: return
        expireIfDueLocked(task, nowMs)
    }

    private fun expireIfDueLocked(task: MutableChannelTask, nowMs: Long) {
        if (task.phase == ChannelTaskPhase.OPEN &&
            task.deadlineEpochMs > 0L &&
            nowMs >= task.deadlineEpochMs
        ) {
            task.phase = ChannelTaskPhase.EXPIRED
        }
    }

    private fun toSnapshot(task: MutableChannelTask, localModuleId: String): ChannelTaskSnapshot {
        val local = localModuleId.uppercase()
        val members = task.targets.map { id ->
            val status = when {
                id in task.acked -> ChannelTaskAckStatus.ACKED
                task.phase == ChannelTaskPhase.OPEN -> ChannelTaskAckStatus.PENDING
                !task.finalResultSynced -> ChannelTaskAckStatus.UNSYNCED
                else -> ChannelTaskAckStatus.UNACKED
            }
            ChannelTaskMember(id, status)
        }
        return ChannelTaskSnapshot(
            taskId = task.taskId,
            channelId = task.channelId,
            issuerModuleId = task.issuerModuleId,
            title = task.title,
            body = task.body,
            deadlineEpochMs = task.deadlineEpochMs,
            phase = task.phase,
            members = members,
            localAcked = local in task.acked || local == task.issuerModuleId,
        )
    }

    sealed class IssueResult {
        object Ignored : IssueResult()
        data class New(val snapshot: ChannelTaskSnapshot) : IssueResult()
        data class Duplicate(val snapshot: ChannelTaskSnapshot) : IssueResult()
        data class DuplicateResendAck(val snapshot: ChannelTaskSnapshot) : IssueResult()
    }
}