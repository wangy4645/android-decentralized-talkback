package com.talkback.core.conference.session.integration

import java.util.concurrent.ConcurrentHashMap

/**
 * Windowed mix-worker budget for the native-vs-Concentus experiment.
 * Emitted about once per 50 mix ticks. Not a per-packet log.
 *
 * [fourDecodeUs] is the existing pipeline decode-loop time on ticks that successfully
 * decoded four sources. [workerWallUs] and [workerCpuUs] cover that same worker call.
 */
object Profile01DecodeBudgetTelemetry {
    const val PHASE = "DECODE_BUDGET"
    private const val WINDOW = 50

    private class WindowState {
        var mixTicks: Int = 0
        var fourDecodeTicks: Int = 0
        val fourDecodeUs = LongArray(WINDOW)
        val workerWallUs = LongArray(WINDOW)
        val workerCpuUs = LongArray(WINDOW)
    }

    private val windows = ConcurrentHashMap<String, WindowState>()

    fun clearSession(sessionId: String) {
        windows.remove(sessionId)
    }

    fun resetForTest() {
        windows.clear()
    }

    fun record(
        sessionId: String,
        decodeUs: Long,
        workerWallUs: Long,
        workerCpuUs: Long,
        successfulDecodes: Int,
    ) {
        val window = windows.computeIfAbsent(sessionId) { WindowState() }
        val snapshot =
            synchronized(window) {
                window.mixTicks += 1
                if (successfulDecodes == 4 && window.fourDecodeTicks < WINDOW) {
                    val index = window.fourDecodeTicks
                    window.fourDecodeUs[index] = decodeUs
                    window.workerWallUs[index] = workerWallUs
                    window.workerCpuUs[index] = workerCpuUs
                    window.fourDecodeTicks += 1
                }
                if (window.mixTicks < WINDOW) {
                    null
                } else {
                    val copy = WindowState()
                    copy.mixTicks = window.mixTicks
                    copy.fourDecodeTicks = window.fourDecodeTicks
                    window.fourDecodeUs.copyInto(copy.fourDecodeUs)
                    window.workerWallUs.copyInto(copy.workerWallUs)
                    window.workerCpuUs.copyInto(copy.workerCpuUs)
                    window.mixTicks = 0
                    window.fourDecodeTicks = 0
                    copy
                }
            } ?: return
        emit(sessionId, snapshot)
    }

    private fun emit(sessionId: String, window: WindowState) {
        val fields =
            linkedMapOf(
                "mixTicks" to window.mixTicks.toString(),
                "fourDecodeTicks" to window.fourDecodeTicks.toString(),
                "fourDecodeUsP50" to percentile(window.fourDecodeUs, window.fourDecodeTicks, 50),
                "fourDecodeUsP95" to percentile(window.fourDecodeUs, window.fourDecodeTicks, 95),
                "fourDecodeUsP99" to percentile(window.fourDecodeUs, window.fourDecodeTicks, 99),
                "workerWallUsP50" to percentile(window.workerWallUs, window.fourDecodeTicks, 50),
                "workerWallUsP95" to percentile(window.workerWallUs, window.fourDecodeTicks, 95),
                "workerWallUsP99" to percentile(window.workerWallUs, window.fourDecodeTicks, 99),
                "workerCpuUsP50" to percentile(window.workerCpuUs, window.fourDecodeTicks, 50),
                "workerCpuUsP95" to percentile(window.workerCpuUs, window.fourDecodeTicks, 95),
                "workerCpuUsP99" to percentile(window.workerCpuUs, window.fourDecodeTicks, 99),
            )
        Profile01ShadowRuntimeObservability.logPhase(
            phase = PHASE,
            sessionId = sessionId,
            fields = fields,
        )
    }

    private fun percentile(values: LongArray, count: Int, percent: Int): String {
        if (count <= 0) return "na"
        val copy = values.copyOf(count)
        copy.sort()
        val index = ((count - 1) * percent) / 100
        return copy[index].toString()
    }
}
