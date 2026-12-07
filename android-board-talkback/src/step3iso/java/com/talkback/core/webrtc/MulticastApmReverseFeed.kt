package com.talkback.core.webrtc

import android.util.Log
import com.talkback.core.conference.runtime.OpusCodecConstants
import com.talkback.core.conference.session.integration.MeetingProductMediaShadow
import java.util.concurrent.atomic.AtomicLong
import org.webrtc.TalkbackApmReverseFeed

/**
 * step3-lease: post-write reverse inject with playout lease (Gate 1 field isolation).
 */
object MulticastApmReverseFeed {
    internal const val APM_REVERSE_CHUNK_SAMPLES: Int =
        OpusCodecConstants.SAMPLE_RATE_HZ / 100

    private const val FRAMING_CAPACITY: Int =
        OpusCodecConstants.FRAME_SAMPLES_20MS + APM_REVERSE_CHUNK_SAMPLES

    private const val STATUS_INTERVAL_MS = 5_000L

    @Volatile
    internal var deskTestOnReverseChunkInjected: ((ShortArray) -> Unit)? = null

    @Volatile
    internal var deskTestLastSubmittedPcm: ShortArray? = null

    @Volatile
    var enabled: Boolean = false

    @Volatile
    private var activePlayoutLease: Long = 0

    private var kotlinFallbackLeaseCounter: Long = 0

    private val framingBuffer = ShortArray(FRAMING_CAPACITY)
    private var framingLength: Int = 0

    private val jniCalls = AtomicLong(0)
    private val jniAccepted = AtomicLong(0)
    private val jniRejectedNative = AtomicLong(0)
    private val rejectedStaleLease = AtomicLong(0)
    private val rejectedSubmitGate = AtomicLong(0)
    private val lastStatusMs = AtomicLong(0)

    /** Serializes session enable/disable, factory re-arm, and framing buffer mutation. */
    private val sessionLock = Any()

    /**
     * Called once after [WebRtcSharedFactory] creates a new PeerConnectionFactory (not on ref reuse).
     * Re-binds reverse lease when production playout is active but Kotlin/native leases diverged.
     */
    fun onPeerConnectionFactoryCreated() {
        synchronized(sessionLock) {
            if (!enabled) return
            val kotlinBefore = activePlayoutLease
            val nativeBefore = TalkbackApmReverseFeed.getActiveReverseLeaseId()
            if (!MulticastApmReverseLeaseRearm.shouldRearm(enabled, kotlinBefore, nativeBefore)) {
                runCatching {
                    Log.i(
                        MeetingProductMediaShadow.LOG_TAG,
                        "PROFILE01_SHADOW_RUNTIME phase=REVERSE_LEASE_REARM outcome=SKIP_ALIGNED " +
                            "enabled=$enabled kotlinLease=$kotlinBefore nativeLease=$nativeBefore",
                    )
                }
                return
            }
            if (!enabled) return
            resetPlayoutReverseState()
            TalkbackApmReverseFeed.setEnabled(true)
            var lease = TalkbackApmReverseFeed.getActiveReverseLeaseId()
            if (lease == 0L) {
                kotlinFallbackLeaseCounter += 1
                lease = kotlinFallbackLeaseCounter
            }
            activePlayoutLease = lease
            if (!enabled) {
                activePlayoutLease = 0L
                TalkbackApmReverseFeed.setEnabled(false)
                return
            }
            val nativeAfter = TalkbackApmReverseFeed.getActiveReverseLeaseId()
            val leaseAlignedAfter =
                activePlayoutLease != 0L &&
                    activePlayoutLease == nativeAfter
            runCatching {
                Log.i(
                    MeetingProductMediaShadow.LOG_TAG,
                    "PROFILE01_SHADOW_RUNTIME phase=REVERSE_LEASE_REARM outcome=APPLIED " +
                        "enabled=$enabled kotlinBefore=$kotlinBefore nativeBefore=$nativeBefore " +
                        "kotlinAfter=$activePlayoutLease nativeAfter=$nativeAfter " +
                        "leaseAlignedAfter=$leaseAlignedAfter " +
                        "framingPendingSamples=$framingLength",
                )
            }
        }
    }

    fun setSessionActive(active: Boolean) {
        synchronized(sessionLock) {
            if (active) {
                enabled = true
                TalkbackApmReverseFeed.setEnabled(true)
                var lease = TalkbackApmReverseFeed.getActiveReverseLeaseId()
                if (lease == 0L) {
                    kotlinFallbackLeaseCounter += 1
                    lease = kotlinFallbackLeaseCounter
                }
                activePlayoutLease = lease
                resetReverseInjectCounters()
            } else {
                enabled = false
                activePlayoutLease = 0L
                TalkbackApmReverseFeed.setEnabled(false)
                resetPlayoutReverseState()
            }
        }
    }

    private fun resetReverseInjectCounters() {
        jniCalls.set(0)
        jniAccepted.set(0)
        jniRejectedNative.set(0)
        rejectedStaleLease.set(0)
        rejectedSubmitGate.set(0)
        lastStatusMs.set(0)
    }

    fun playoutLeaseForWrite(): Long =
        synchronized(sessionLock) {
            if (enabled) activePlayoutLease else 0L
        }

    fun clearDeskTestCapture() {
        deskTestLastSubmittedPcm = null
    }

    fun resetPlayoutReverseState() {
        framingLength = 0
    }

    internal fun deskTestPendingAcceptedSamples(): ShortArray =
        if (framingLength == 0) {
            ShortArray(0)
        } else {
            framingBuffer.copyOfRange(0, framingLength)
        }

    internal fun activePlayoutLeaseForDeskTest(): Long = activePlayoutLease

    /** Desk / f8prod-shaped API for shared unit tests on step3iso variant. */
    fun submitPlayoutPcm(samples: ShortArray): Boolean {
        if (!enabled || samples.isEmpty()) return false
        if (samples.size != OpusCodecConstants.FRAME_SAMPLES_20MS) return false
        return submitAcceptedPlayoutPcm(
            pcm = samples,
            writtenSamples = samples.size,
            writeLease = activePlayoutLease,
        )
    }

    fun submitAcceptedPlayoutPcm(
        pcm: ShortArray,
        writtenSamples: Int,
        writeLease: Long,
        sourceOffset: Int = 0,
    ): Boolean =
        synchronized(sessionLock) {
            submitAcceptedPlayoutPcmLocked(pcm, writtenSamples, writeLease, sourceOffset)
        }

    private fun submitAcceptedPlayoutPcmLocked(
        pcm: ShortArray,
        writtenSamples: Int,
        writeLease: Long,
        sourceOffset: Int,
    ): Boolean {
        if (
            !enabled ||
            writtenSamples <= 0 ||
            pcm.isEmpty() ||
            writeLease == 0L ||
            writeLease != activePlayoutLease
        ) {
            if (writeLease != 0L && writeLease != activePlayoutLease) {
                rejectedStaleLease.incrementAndGet()
            } else {
                rejectedSubmitGate.incrementAndGet()
            }
            return false
        }
        if (sourceOffset < 0 || sourceOffset >= pcm.size) {
            rejectedSubmitGate.incrementAndGet()
            return false
        }
        val end = (sourceOffset + writtenSamples).coerceAtMost(pcm.size)
        val newlyAccepted = end - sourceOffset
        if (newlyAccepted <= 0) {
            rejectedSubmitGate.incrementAndGet()
            return false
        }
        if (framingLength + newlyAccepted > framingBuffer.size) {
            rejectedSubmitGate.incrementAndGet()
            return false
        }
        pcm.copyInto(
            destination = framingBuffer,
            destinationOffset = framingLength,
            startIndex = sourceOffset,
            endIndex = end,
        )
        framingLength += newlyAccepted
        var lastInjectOk = true
        var injectedAny = false
        while (framingLength >= APM_REVERSE_CHUNK_SAMPLES) {
            if (!enabled || writeLease != activePlayoutLease) {
                rejectedStaleLease.incrementAndGet()
                return false
            }
            val chunk = ShortArray(APM_REVERSE_CHUNK_SAMPLES)
            framingBuffer.copyInto(chunk, 0, 0, APM_REVERSE_CHUNK_SAMPLES)
            val remainder = framingLength - APM_REVERSE_CHUNK_SAMPLES
            if (remainder > 0) {
                framingBuffer.copyInto(
                    destination = framingBuffer,
                    destinationOffset = 0,
                    startIndex = APM_REVERSE_CHUNK_SAMPLES,
                    endIndex = framingLength,
                )
            }
            framingLength = remainder
            val chunkOk = injectChunkLocked(chunk, writeLease)
            lastInjectOk = lastInjectOk && chunkOk
            injectedAny = true
        }
        return (injectedAny && lastInjectOk) || (!injectedAny && newlyAccepted > 0)
    }

    private fun injectChunkLocked(
        chunk: ShortArray,
        writeLease: Long,
    ): Boolean {
        if (!enabled || writeLease != activePlayoutLease) {
            rejectedStaleLease.incrementAndGet()
            return false
        }
        deskTestOnReverseChunkInjected?.let { hook ->
            hook.invoke(chunk)
            deskTestLastSubmittedPcm = chunk
        }
        jniCalls.incrementAndGet()
        val ok =
            TalkbackApmReverseFeed.injectPcm16(
                chunk,
                OpusCodecConstants.SAMPLE_RATE_HZ,
                1,
                writeLease,
            )
        if (ok) jniAccepted.incrementAndGet() else jniRejectedNative.incrementAndGet()
        maybeLogReverseInjectStatus()
        return ok
    }

    private fun maybeLogReverseInjectStatus() {
        val now = System.currentTimeMillis()
        val last = lastStatusMs.get()
        if (last == 0L) {
            lastStatusMs.compareAndSet(0L, now)
            return
        }
        if (now - last < STATUS_INTERVAL_MS) return
        if (!lastStatusMs.compareAndSet(last, now)) return
        runCatching {
            Log.i(
                MeetingProductMediaShadow.LOG_TAG,
                "PROFILE01_SHADOW_RUNTIME phase=REVERSE_INJECT_STATUS " +
                    "enabled=$enabled activeLease=$activePlayoutLease " +
                    "nativeActiveLease=${TalkbackApmReverseFeed.getActiveReverseLeaseId()} " +
                    "jniCalls=${jniCalls.get()} jniAccepted=${jniAccepted.get()} " +
                    "jniRejectedNative=${jniRejectedNative.get()} " +
                    "rejectedStaleLease=${rejectedStaleLease.get()} " +
                    "rejectedSubmitGate=${rejectedSubmitGate.get()} " +
                    "framingPendingSamples=$framingLength " +
                    "nativeAcceptMetric=jniAccepted",
            )
        }
    }
}