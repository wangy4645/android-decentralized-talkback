package com.talkback.core.channeltask

import java.util.concurrent.ConcurrentHashMap

/**
 * Separates OPEN progress throttling from finite progress/terminal retry budgets.
 * Retry budgets do not fall through to unbounded periodic sends after exhaustion.
 */
class ChannelTaskFanoutLimiter(
    private val minProgressIntervalMs: Long = 500L,
) {
    private data class ProgressLane(
        var retryRemaining: Int = 0,
        var lastSentMs: Long = 0L,
    )

    private data class TerminalLane(
        var retryRemaining: Int = 0,
        var exhausted: Boolean = false,
    )

    private val progressByTask = ConcurrentHashMap<String, ProgressLane>()
    private val terminalByTask = ConcurrentHashMap<String, TerminalLane>()

    fun scheduleProgressRetries(taskId: String, bursts: Int = 2) {
        if (bursts <= 0) return
        val lane = progressByTask.getOrPut(taskId) { ProgressLane() }
        lane.retryRemaining += bursts
    }

    fun scheduleTerminalRetries(taskId: String, bursts: Int = 2) {
        if (bursts <= 0) return
        val lane = terminalByTask.getOrPut(taskId) { TerminalLane() }
        if (lane.exhausted) return
        lane.retryRemaining += bursts
    }

    fun markProgressSent(taskId: String, nowMs: Long) {
        progressByTask.getOrPut(taskId) { ProgressLane() }.lastSentMs = nowMs
    }

    fun tryConsumeProgressRetry(taskId: String, nowMs: Long): Boolean {
        val lane = progressByTask[taskId] ?: return false
        if (lane.retryRemaining <= 0) return false
        lane.retryRemaining--
        lane.lastSentMs = nowMs
        return true
    }

    fun tryConsumeTerminalRetry(taskId: String): Boolean {
        val lane = terminalByTask[taskId] ?: return false
        if (lane.exhausted) return false
        if (lane.retryRemaining <= 0) {
            lane.exhausted = true
            return false
        }
        lane.retryRemaining--
        if (lane.retryRemaining <= 0) {
            lane.exhausted = true
        }
        return true
    }

    fun releaseTask(taskId: String) {
        progressByTask.remove(taskId)
        terminalByTask.remove(taskId)
    }
}