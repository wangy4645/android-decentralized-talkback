package com.talkback.core.conference.session.integration

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import com.talkback.core.conference.runtime.MixedBlock
import com.talkback.core.conference.runtime.ProductionPlayoutTickTelemetry
import com.talkback.core.conference.session.ConferenceSessionMediaBridge
import com.talkback.core.conference.session.ConferenceSessionMediaWiring
import com.talkback.core.conference.transport.AbsoluteMediaPlayoutClock
import com.talkback.core.conference.session.integration.cutover.AudibleOwnershipState
import com.talkback.core.conference.session.integration.cutover.ReplacementCutoverRc1
import com.talkback.core.conference.transport.PipelinePlayoutResult
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * PR-PA-SR4-PLAY — session-scoped absolute 20 ms playout clock →
 * [ConferenceSessionMediaWiring.runMixPlayoutCycle] (existing Top-K / decode / mix / metrics seam).
 *
 * Does not own AudioTrack or Profile03 parameters. Tick failures are OBS-only.
 */
class Profile01ShadowPlayoutClockSeam(
    private val wiringProvider: () -> ConferenceSessionMediaWiring? = { ConferenceSessionMediaBridge.wiring },
    private val hasSession: (String) -> Boolean = { ConferenceSessionMediaBridge.hasSession(it) },
    private val sessionAnchorMs: (String) -> Long? = { id ->
        wiringProvider()?.sessionPlayoutAnchorMs(id)
    },
    private val resolveBufferedSlot: (
        ConferenceSessionMediaWiring,
        String,
        Long,
    ) -> ConferenceSessionMediaWiring.BufferedMixSlot? = { wiring, sessionId, tickMediaTimeMs ->
        wiring.resolvePlayoutMixSlot(sessionId, tickMediaTimeMs)
    },
    private val runMixPlayoutCycle: (
        ConferenceSessionMediaWiring,
        String,
        Long,
        Long,
        Long,
        Map<String, Long>,
    ) -> PipelinePlayoutResult? = { wiring, sessionId, nowMs, slot, slotMediaTimeMs, perSourceSlots ->
        wiring.prepareMixPlayoutCycle(sessionId, nowMs, slot, slotMediaTimeMs, perSourceSlots)
    },
    private val writeMixedBlock: (
        ConferenceSessionMediaWiring,
        String,
        MixedBlock,
        Long,
    ) -> Boolean = { wiring, sessionId, block, nowMs ->
        wiring.writeMixedBlock(sessionId, block, nowMs)
    },
    private val clockFactory: (
        anchorMs: Long,
        threadName: String,
        onTick: (Long) -> Unit,
    ) -> AbsoluteMediaPlayoutClock = { anchorMs, threadName, onTick ->
        AbsoluteMediaPlayoutClock(
            anchorMs = anchorMs,
            threadName = threadName,
            onTick = onTick,
        )
    },
    private val disarmJoinTimeoutMs: Long = DEFAULT_DISARM_JOIN_TIMEOUT_MS,
) {
    private data class ArmedSession(
        val sessionId: String,
        val anchorMs: Long,
        val clock: AbsoluteMediaPlayoutClock,
        val mixCyclesExecuted: AtomicLong,
        val tickFailures: AtomicLong,
        val mixRunning: AtomicBoolean = AtomicBoolean(true),
        val mixJobs: ArrayBlockingQueue<Long> = ArrayBlockingQueue(1),
        val deadlinePump: ProductionPlayoutDeadlinePump = ProductionPlayoutDeadlinePump(),
        var mixThread: Thread? = null,
        var lastTickStartNs: Long = 0L,
    )

    private val armed = ConcurrentHashMap<String, ArmedSession>()

    fun onShadowSessionStarted(sessionId: String) {
        if (!MeetingProductMediaShadow.enabled) return
        try {
            if (!hasSession(sessionId)) return
            if (armed.containsKey(sessionId)) {
                Profile01ShadowRuntimeObservability.logShadowPlayoutArmed(
                    sessionId = sessionId,
                    outcome = "ALREADY_ARMED",
                    anchorMs = armed[sessionId]?.anchorMs,
                )
                return
            }
            val anchorMs = sessionAnchorMs(sessionId)
            if (anchorMs == null) {
                Profile01ShadowRuntimeObservability.logShadowPlayoutFailed(
                    sessionId = sessionId,
                    reason = "NO_SESSION_ANCHOR",
                    detail = "missing startedAtMs",
                )
                return
            }
            val mixCyclesExecuted = AtomicLong(0L)
            val tickFailures = AtomicLong(0L)
            lateinit var armedSession: ArmedSession
            val clock =
                clockFactory(
                    anchorMs,
                    "shadow-playout-$sessionId",
                ) { tickMediaTimeMs ->
                    onPlayoutTick(armedSession, tickMediaTimeMs)
                }
            armedSession =
                ArmedSession(
                    sessionId = sessionId,
                    anchorMs = anchorMs,
                    clock = clock,
                    mixCyclesExecuted = mixCyclesExecuted,
                    tickFailures = tickFailures,
                )
            val prior = armed.putIfAbsent(sessionId, armedSession)
            if (prior != null) {
                clock.stop()
                Profile01ShadowRuntimeObservability.logShadowPlayoutArmed(
                    sessionId = sessionId,
                    outcome = "ALREADY_ARMED",
                    anchorMs = prior.anchorMs,
                )
                return
            }
            clock.start()
            armedSession.mixThread =
                Thread(
                    { mixLoop(armedSession) },
                    "tb-playout-mix-${sessionId.take(8)}",
                ).apply {
                    isDaemon = true
                    start()
                }
            Profile01ShadowRuntimeObservability.logShadowPlayoutArmed(
                sessionId = sessionId,
                outcome = "APPLIED",
                anchorMs = anchorMs,
            )
        } catch (t: Throwable) {
            armed.remove(sessionId)
            Profile01ShadowRuntimeObservability.logShadowPlayoutFailed(
                sessionId = sessionId,
                reason = t.javaClass.simpleName,
                detail = t.message,
            )
        }
    }

    /**
     * Disarm playout clock and wait for tick thread termination before runtime teardown (PLAY-HC1).
     */
    fun onShadowSessionStopping(sessionId: String) {
        disarmSession(sessionId)
    }

    fun onSessionStopped(sessionId: String) {
        disarmSession(sessionId)
    }

    internal fun isArmed(sessionId: String): Boolean = armed.containsKey(sessionId)

    internal fun mixCyclesExecuted(sessionId: String): Long = armed[sessionId]?.mixCyclesExecuted?.get() ?: 0L

    private fun disarmSession(sessionId: String) {
        val session = armed.remove(sessionId) ?: return
        session.mixRunning.set(false)
        session.clock.stop()
        session.mixThread?.interrupt()
        try {
            session.mixThread?.join(disarmJoinTimeoutMs)
        } catch (_: InterruptedException) {
            // best-effort shutdown
        }
        ProductionPlayoutTickTelemetry.flush()
        Profile01ShadowRuntimeObservability.logShadowPlayoutDisarmed(
            sessionId = sessionId,
            mixCyclesExecuted = session.mixCyclesExecuted.get(),
            tickFailures = session.tickFailures.get(),
        )
    }

    private fun mixLoop(session: ArmedSession) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        while (session.mixRunning.get()) {
            val tickMediaTimeMs =
                try {
                    session.mixJobs.poll(20L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
            runMixPrepare(session, tickMediaTimeMs)
        }
    }

    private fun onPlayoutTick(
        session: ArmedSession,
        tickMediaTimeMs: Long,
    ) {
        val tickStartNs = System.nanoTime()
        val intervalValid = session.lastTickStartNs != 0L
        val tickIntervalUs =
            if (intervalValid) (tickStartNs - session.lastTickStartNs) / 1_000L else 0L
        session.lastTickStartNs = tickStartNs
        var writeUs = 0L
        var skipReason = "na"
        var writtenSamples = 0
        val production = rc1AudioTrackOwnerLabel() == "MULTICAST_PRODUCTION"
        try {
            if (!armed.containsKey(session.sessionId)) {
                skipReason = "NOT_ARMED"
                return
            }
            if (!hasSession(session.sessionId)) {
                skipReason = "NO_SESSION"
                return
            }
            val wiring = wiringProvider()
            if (wiring == null) {
                skipReason = "NO_WIRING"
                return
            }
            if (wiring.isIngressBlocked(session.sessionId)) {
                skipReason = "INGRESS_BLOCKED"
                return
            }
            val deadlineBlock = session.deadlinePump.blockForDeadlineWrite()
            val writeStartNs = System.nanoTime()
            val wrote = writeMixedBlock(wiring, session.sessionId, deadlineBlock, System.currentTimeMillis())
            writeUs = (System.nanoTime() - writeStartNs) / 1_000L
            if (wrote) {
                writtenSamples = deadlineBlock.samples.size
                skipReason = if (deadlineBlock.samples.isEmpty()) "DEADLINE_SILENCE" else "DEADLINE_WRITE"
            } else {
                skipReason = if (deadlineBlock.samples.isEmpty()) "DEADLINE_EMPTY" else "WRITE_NOT_OBSERVED"
            }
            // Coalesce latest tick into the capacity-1 queue. Never drop a tick while the
            // mix worker is busy: that used to idle another 20 ms and turn a 21 ms decode
            // overrun into a 40 ms DeadlinePump fadeOut/fadeIn cliff (25 Hz buzz).
            enqueueLatestMixJob(session.mixJobs, tickMediaTimeMs)
        } catch (t: Throwable) {
            session.tickFailures.incrementAndGet()
            skipReason = "TICK_FAILED"
            Profile01ShadowRuntimeObservability.logShadowPlayoutTickFailed(
                sessionId = session.sessionId,
                reason = t.javaClass.simpleName,
                detail = t.message,
                stackTrace = t.stackTraceToString(),
            )
        } finally {
            if (production) {
                ProductionPlayoutTickTelemetry.record(
                    elapsedMs = SystemClock.elapsedRealtime(),
                    tickIntervalUs = tickIntervalUs,
                    intervalValid = intervalValid,
                    lockWaitUs = 0L,
                    resolveUs = 0L,
                    decodeUs = 0L,
                    mixUs = 0L,
                    writeUs = writeUs,
                    tickTotalUs = (System.nanoTime() - tickStartNs) / 1_000L,
                    skipReason = skipReason,
                    writtenSamples = writtenSamples,
                    ticksFired = session.clock.ticksFired,
                    ticksSkipped = session.clock.ticksSkipped,
                )
            }
        }
    }

    private fun runMixPrepare(
        session: ArmedSession,
        tickMediaTimeMs: Long,
    ) {
        if (!session.mixRunning.get() || !armed.containsKey(session.sessionId)) return
        if (!hasSession(session.sessionId)) return
        val wiring = wiringProvider() ?: return
        if (wiring.isIngressBlocked(session.sessionId)) return
        val wallStartNs = System.nanoTime()
        val cpuStartNs = Debug.threadCpuTimeNanos()
        var prepared: PipelinePlayoutResult? = null
        try {
            wiring.withSessionPipelineLock(session.sessionId) {
                if (!hasSession(session.sessionId)) return@withSessionPipelineLock
                val nowMs = System.currentTimeMillis()
                wiring.maintainOffTopKPlayoutCursors(
                    session.sessionId,
                    tickMediaTimeMs,
                    nowMs,
                )
                wiring.recoverEmptyBufferPlayoutCursors(
                    session.sessionId,
                    tickMediaTimeMs,
                    nowMs,
                )
                val buffered =
                    resolveBufferedSlot(wiring, session.sessionId, tickMediaTimeMs)
                        ?: run {
                            wiring.capturePlayoutFunnelSnapshot(
                                sessionId = session.sessionId,
                                tickMediaTimeMs = tickMediaTimeMs,
                            )?.let { funnel ->
                                Profile01ShadowRuntimeObservability.maybeLogPlayoutBufferStarvation(
                                    sessionId = session.sessionId,
                                    funnel = funnel,
                                    liveDecoders = wiring.runtimeSnapshot(session.sessionId)?.liveDecoders ?: 0,
                                    resolveSkipReason =
                                        wiring.lastPlayoutResolveSkipReason(session.sessionId)?.name,
                                )
                            }
                            return@withSessionPipelineLock
                        }
                val result =
                    runMixPlayoutCycle(
                        wiring,
                        session.sessionId,
                        nowMs,
                        buffered.slot,
                        buffered.slotMediaTimeMs,
                        buffered.perSourceSlots,
                    )
                if (result != null) {
                    prepared = result
                    session.deadlinePump.publishPrepared(result.mixCycle.mixedBlock)
                    session.mixCyclesExecuted.incrementAndGet()
                    val liveDecoders = wiring.runtimeSnapshot(session.sessionId)?.liveDecoders ?: 0
                    val successfulPlayoutWrites =
                        wiring.playoutSuccessfulWrites(session.sessionId) ?: 0L
                    val audioTrackOwner = rc1AudioTrackOwnerLabel()
                    wiring.capturePlayoutFunnelSnapshot(
                        sessionId = session.sessionId,
                        tickMediaTimeMs = tickMediaTimeMs,
                        resolvedMixSlot = buffered.slot,
                    )?.let { funnel ->
                        Profile01ShadowRuntimeObservability.maybeLogPlayoutFunnelCycle(
                            sessionId = session.sessionId,
                            funnel = funnel,
                            liveDecoders = liveDecoders,
                            successfulPlayoutWrites = successfulPlayoutWrites,
                            audioTrackOwner = audioTrackOwner,
                        )
                    }
                    Profile01ShadowRuntimeObservability.maybeLogShadowPlayoutCycle(
                        sessionId = session.sessionId,
                        tickMediaTimeMs = tickMediaTimeMs,
                        slot = buffered.slot,
                        liveDecoders = liveDecoders,
                        successfulPlayoutWrites = successfulPlayoutWrites,
                        audioTrackOwner = audioTrackOwner,
                    )
                }
            }
            val recorded = prepared
            if (recorded != null) {
                Profile01DecodeBudgetTelemetry.record(
                    sessionId = session.sessionId,
                    decodeUs = recorded.decodeDurationUs,
                    workerWallUs = (System.nanoTime() - wallStartNs) / 1_000L,
                    workerCpuUs = (Debug.threadCpuTimeNanos() - cpuStartNs) / 1_000L,
                    successfulDecodes = recorded.mixCycle.decodeInvocationIdentities.size,
                )
            }
        } catch (t: Throwable) {
            session.tickFailures.incrementAndGet()
            Profile01ShadowRuntimeObservability.logShadowPlayoutTickFailed(
                sessionId = session.sessionId,
                reason = t.javaClass.simpleName,
                detail = t.message,
                stackTrace = t.stackTraceToString(),
            )
        }
    }

    private fun rc1AudioTrackOwnerLabel(): String =
        when (ReplacementCutoverRc1.currentState()) {
            AudibleOwnershipState.MULTICAST_ACTIVE -> "MULTICAST_PRODUCTION"
            AudibleOwnershipState.CUTOVER_ARMED -> "CUTOVER_ARMED"
            AudibleOwnershipState.ANCHOR_ACTIVE, null -> "SHADOW_METRICS_ONLY"
        }

    companion object {
        const val DEFAULT_DISARM_JOIN_TIMEOUT_MS = 2_000L

        /**
         * Keep only the newest pending mix tick in [queue]. Safe to call from the 20 ms
         * playout deadline thread while the mix worker is still decoding.
         */
        internal fun enqueueLatestMixJob(
            queue: ArrayBlockingQueue<Long>,
            tickMediaTimeMs: Long,
        ) {
            if (queue.offer(tickMediaTimeMs)) return
            queue.poll()
            queue.offer(tickMediaTimeMs)
        }
    }
}
