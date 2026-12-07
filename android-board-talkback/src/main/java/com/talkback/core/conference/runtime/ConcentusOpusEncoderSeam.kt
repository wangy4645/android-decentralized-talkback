package com.talkback.core.conference.runtime

import android.util.Log
import com.talkback.core.conference.session.integration.MeetingProductMediaShadow
import com.talkback.core.conference.wire.ConferenceWireConstants
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusBandwidth
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal

/**
 * Production TX Opus encode seam. One encoder per source incarnation.
 * Recreate only on [release], [sourceGeneration] change, or fatal internal encoder error
 * (e.g. Concentus AssertionError) — never per 20 ms frame.
 */
class ConcentusOpusEncoderSeam internal constructor(
    private val encoderFactory: () -> OpusEncoder,
    private val encodeOp: (OpusEncoder, ShortArray, ByteArray) -> Int,
) {
    constructor() : this(
        encoderFactory = { newProductionEncoder() },
        encodeOp = { live, pcm, packet ->
            live.encode(
                pcm,
                0,
                OpusCodecConstants.FRAME_SAMPLES_20MS,
                packet,
                0,
                packet.size,
            )
        },
    )

    private var encoder: OpusEncoder? = null
    private var boundSourceGeneration: Long? = null
    private var recoveryCountInternal: Long = 0L

    val boundGenerationForHarness: Long?
        get() = boundSourceGeneration

    val recoveryCountForHarness: Long
        get() = recoveryCountInternal

    fun encode(
        pcm: ShortArray,
        sourceGeneration: Long,
    ): ByteArray {
        require(pcm.size == OpusCodecConstants.FRAME_SAMPLES_20MS)
        if (encoder == null ||
            (boundSourceGeneration != null && boundSourceGeneration != sourceGeneration)
        ) {
            encoder = encoderFactory()
        }
        boundSourceGeneration = sourceGeneration
        val live = encoder ?: error("encoder")
        return try {
            encodeFrameWith(live, pcm)
        } catch (t: Throwable) {
            // Concentus can throw AssertionError internally and leave the encoder instance permanently
            // corrupted for all subsequent 20 ms frames. Reset and retry once with a fresh instance.
            recoveryCountInternal += 1L
            val topFrame = t.stackTrace.firstOrNull()?.toString() ?: "none"
            runCatching {
                Log.w(
                    MeetingProductMediaShadow.LOG_TAG,
                    "PROFILE01_SHADOW_RUNTIME phase=SHADOW_TX_ENCODER_RECOVER " +
                        "recoveryCount=$recoveryCountInternal " +
                        "sourceGeneration=$sourceGeneration " +
                        "reason=${t.javaClass.simpleName} " +
                        "detail=${t.message ?: "null"} " +
                        "at=$topFrame",
                )
            }
            val fresh = encoderFactory()
            encoder = fresh
            try {
                encodeFrameWith(fresh, pcm)
            } catch (retryError: Throwable) {
                encoder = null
                throw retryError
            }
        }
    }

    private fun encodeFrameWith(
        live: OpusEncoder,
        pcm: ShortArray,
    ): ByteArray {
        val packet = ByteArray(OpusCodecConstants.MAX_PACKET_BYTES)
        val encoded = encodeOp(live, pcm, packet)
        require(encoded > 0) { "opus encode failed" }
        require(encoded <= ConferenceWireConstants.MAX_OPUS_PAYLOAD_OCTETS) {
            "opus payload $encoded B exceeds wire max ${ConferenceWireConstants.MAX_OPUS_PAYLOAD_OCTETS} B"
        }
        return packet.copyOf(encoded)
    }

    /** Create encoder and run one discarded silence frame. Does not bind generation or emit audio. */
    fun warmUp() {
        if (encoder == null) {
            encoder = encoderFactory()
        }
        val live = encoder ?: return
        val packet = ByteArray(OpusCodecConstants.MAX_PACKET_BYTES)
        runCatching {
            encodeOp(live, ShortArray(OpusCodecConstants.FRAME_SAMPLES_20MS), packet)
        }
    }

    fun release() {
        encoder = null
        boundSourceGeneration = null
    }

    companion object {
        fun newProductionEncoder(): OpusEncoder {
            val encoder =
                OpusEncoder(
                    OpusCodecConstants.SAMPLE_RATE_HZ,
                    OpusCodecConstants.CHANNELS,
                    OpusApplication.OPUS_APPLICATION_VOIP,
                )
            encoder.setSignalType(OpusSignal.OPUS_SIGNAL_VOICE)
            encoder.bitrate = OpusCodecConstants.TX_BITRATE_BPS
            encoder.complexity = OpusCodecConstants.TX_COMPLEXITY
            // Hybrid mode needs SWB/FB; AUTO at 24 kbps may fall back to SILK-WB (8 kHz cut).
            encoder.setMaxBandwidth(OpusBandwidth.OPUS_BANDWIDTH_FULLBAND)
            encoder.setBandwidth(OpusBandwidth.OPUS_BANDWIDTH_SUPERWIDEBAND)
            encoder.setUseVBR(!OpusCodecConstants.TX_USE_CBR)
            encoder.setUseInbandFEC(false)
            encoder.setUseDTX(false)
            return encoder
        }
    }
}
