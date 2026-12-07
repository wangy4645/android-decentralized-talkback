package com.talkback.core.webrtc

import android.util.Log
import com.talkback.core.conference.runtime.OpusCodecConstants
import com.talkback.core.conference.session.integration.MeetingProductMediaShadow
import java.util.concurrent.atomic.AtomicLong
import org.webrtc.TalkbackApmReverseFeed

/**
 * Profile01 multicast audible playout → WebRTC APM reverse reference.
 * Must use the same PCM buffer (and order: reverse before [AndroidAudioTrack.write]).
 *
 * Observe-only counters: accepted / rejected reasons / JNI state. No audio behavior change.
 */
object MulticastApmReverseFeed {
    /** Desk-only capture — not field telemetry. */
    @Volatile
    internal var deskTestLastSubmittedPcm: ShortArray? = null

    @Volatile
    var enabled: Boolean = false

    private const val STATUS_INTERVAL_MS = 5_000L
    private val attempts = AtomicLong(0)
    private val accepted = AtomicLong(0)
    private val rejectedDisabledOrEmpty = AtomicLong(0)
    private val rejectedFrameSize = AtomicLong(0)
    private val rejectedByNative = AtomicLong(0)
    private val lastStatusMs = AtomicLong(0)

    fun setSessionActive(active: Boolean) {
        enabled = active
        TalkbackApmReverseFeed.setEnabled(active)
    }

    fun clearDeskTestCapture() {
        deskTestLastSubmittedPcm = null
    }

    fun submitPlayoutPcm(samples: ShortArray): Boolean {
        deskTestLastSubmittedPcm = samples.copyOf()
        attempts.incrementAndGet()
        val result =
            when {
                !enabled || samples.isEmpty() -> {
                    rejectedDisabledOrEmpty.incrementAndGet()
                    false
                }
                samples.size != OpusCodecConstants.FRAME_SAMPLES_20MS -> {
                    rejectedFrameSize.incrementAndGet()
                    false
                }
                else -> {
                    val ok =
                        TalkbackApmReverseFeed.injectPcm16(
                            samples,
                            OpusCodecConstants.SAMPLE_RATE_HZ,
                            1,
                        )
                    if (ok) accepted.incrementAndGet() else rejectedByNative.incrementAndGet()
                    ok
                }
            }
        maybeLogStatus()
        return result
    }

    private fun maybeLogStatus() {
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
                    "enabled=$enabled attempts=${attempts.get()} accepted=${accepted.get()} " +
                    "rejectedDisabledOrEmpty=${rejectedDisabledOrEmpty.get()} " +
                    "rejectedFrameSize=${rejectedFrameSize.get()} " +
                    "rejectedByNative=${rejectedByNative.get()} " +
                    "injectJni=${TalkbackApmReverseFeed.getInjectJniState()} " +
                    "setEnabledJni=${TalkbackApmReverseFeed.getSetEnabledJniState()}",
            )
        }
    }

    /** step3iso: re-bind reverse lease after shared factory recreate; no-op on f8prod. */
    fun onPeerConnectionFactoryCreated() = Unit

    /** step3iso-only API; f8prod no-op so shared playout seam compiles. */
    fun playoutLeaseForWrite(): Long = 0L

    fun submitAcceptedPlayoutPcm(
        pcm: ShortArray,
        writtenSamples: Int,
        writeLease: Long,
        sourceOffset: Int = 0,
    ): Boolean = false
}
