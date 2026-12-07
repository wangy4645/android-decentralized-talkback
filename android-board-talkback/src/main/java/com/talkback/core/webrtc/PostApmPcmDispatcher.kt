package com.talkback.core.webrtc

import android.media.AudioFormat
import android.os.SystemClock
import android.util.Log
import com.talkback.core.conference.session.integration.MeetingProductMediaShadow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.webrtc.TalkbackApmPcmDiagnostic
import org.webrtc.TalkbackApmPcmProduction

/**
 * POST_SOFTWARE_APM_PRE_ENCODER PCM delivery to [LocalOutboundPcmSink] consumers.
 *
 * Observe-only APM_OUT status: native callbacks count and JNI state (no audio behavior change).
 */
internal object PostApmPcmDispatcher {
    private val sinks = CopyOnWriteArrayList<LocalOutboundPcmSink>()
    private val sinkRefCount = AtomicInteger(0)
    private val observeRefCount = AtomicInteger(0)

    private const val STATUS_INTERVAL_MS = 5_000L
    private val nativeCallbacks = AtomicLong(0)
    private val nativeCallbacksRejected = AtomicLong(0)
    private val sinkDeliveries = AtomicLong(0)
    private val lastStatusMs = AtomicLong(0)

    fun acquire(sink: LocalOutboundPcmSink): () -> Unit {
        sinks.add(sink)
        if (sinkRefCount.incrementAndGet() == 1) {
            updateNativeDeliveryEnabled()
        }
        return {
            sinks.remove(sink)
            if (sinkRefCount.decrementAndGet() == 0) {
                updateNativeDeliveryEnabled()
            }
        }
    }

    /** Observe-only: JNI delivery for APM_OUT window stats without a production sink. */
    fun enableObserveApmOutTap() {
        if (observeRefCount.incrementAndGet() == 1) {
            updateNativeDeliveryEnabled()
        }
    }

    fun disableObserveApmOutTap() {
        if (observeRefCount.get() <= 0) return
        if (observeRefCount.decrementAndGet() == 0) {
            updateNativeDeliveryEnabled()
        }
    }

    private fun updateNativeDeliveryEnabled() {
        val on = sinkRefCount.get() > 0 || observeRefCount.get() > 0
        runCatching { TalkbackApmPcmProduction.setDeliveryEnabled(on) }
    }

    @JvmStatic
    fun onNativePcm16Frame(
        audioData: ByteArray,
        sampleRateHz: Int,
        channels: Int,
        frames: Int,
    ) {
        onNativePcm16FrameAt(audioData, sampleRateHz, channels, frames, SystemClock.elapsedRealtime())
    }

    internal fun onNativePcm16FrameAt(
        audioData: ByteArray,
        sampleRateHz: Int,
        channels: Int,
        frames: Int,
        nowMs: Long,
    ) {
        nativeCallbacks.incrementAndGet()
        maybeLogStatus(nowMs)
        if (sampleRateHz <= 0 || channels <= 0 || frames <= 0) {
            nativeCallbacksRejected.incrementAndGet()
            return
        }
        val bytesPerFrame = 2 * channels
        if (audioData.size < frames * bytesPerFrame) {
            nativeCallbacksRejected.incrementAndGet()
            return
        }
        val buffer = ByteBuffer.wrap(audioData).order(ByteOrder.LITTLE_ENDIAN)
        if (CapturePcmLevelDiagnostic.enabled) {
            CapturePcmLevelDiagnostic.onPostApmPcm16Samples(
                buffer = buffer.duplicate(),
                bitsPerSample = 16,
                sampleRateHz = sampleRateHz,
                channels = channels,
                frames = frames,
                nowMs = nowMs,
            )
        }
        if (sinks.isEmpty()) return
        sinks.forEach { sink ->
            sinkDeliveries.incrementAndGet()
            sink.onPcm(buffer.duplicate(), 16, sampleRateHz, channels, frames)
        }
    }

    /** Desk/harness injection when native delivery is unavailable (unit tests). */
    internal fun dispatchHarnessPcm(
        audioData: ByteBuffer,
        bitsPerSample: Int,
        sampleRateHz: Int,
        channels: Int,
        frames: Int,
    ) {
        if (bitsPerSample != AudioFormat.ENCODING_PCM_16BIT) return
        if (CapturePcmLevelDiagnostic.enabled) {
            CapturePcmLevelDiagnostic.onPostApmPcm16Samples(
                buffer = audioData.duplicate(),
                bitsPerSample = bitsPerSample,
                sampleRateHz = sampleRateHz,
                channels = channels,
                frames = frames,
            )
        }
        if (sinks.isEmpty()) return
        sinks.forEach { sink ->
            sink.onPcm(audioData.duplicate(), bitsPerSample, sampleRateHz, channels, frames)
        }
    }

    private fun maybeLogStatus(nowMs: Long) {
        if (observeRefCount.get() <= 0 && sinkRefCount.get() <= 0) return
        val last = lastStatusMs.get()
        if (last == 0L) {
            lastStatusMs.compareAndSet(0L, nowMs)
            return
        }
        if (nowMs - last < STATUS_INTERVAL_MS) return
        if (!lastStatusMs.compareAndSet(last, nowMs)) return
        runCatching {
            Log.i(
                MeetingProductMediaShadow.LOG_TAG,
                "PROFILE01_SHADOW_RUNTIME phase=APM_OUT_TAP_STATUS " +
                    "observeRef=${observeRefCount.get()} sinkRef=${sinkRefCount.get()} " +
                    "nativeCallbacks=${nativeCallbacks.get()} " +
                    "nativeCallbacksRejected=${nativeCallbacksRejected.get()} " +
                    "sinkDeliveries=${sinkDeliveries.get()} " +
                    "deliveryJni=${jniStateOrNa(TalkbackApmPcmProduction::class.java, "getDeliveryJniState")} " +
                    "diagJni=${jniStateOrNa(TalkbackApmPcmDiagnostic::class.java, "getJniState")} " +
                    "captureDiagEnabled=${CapturePcmLevelDiagnostic.enabled}",
            )
        }
    }

    private fun jniStateOrNa(type: Class<*>, methodName: String): String =
        runCatching {
            type.getMethod(methodName).invoke(null) as String
        }.getOrElse { "n/a" }
}
