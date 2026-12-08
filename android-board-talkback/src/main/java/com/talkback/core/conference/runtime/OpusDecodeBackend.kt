package com.talkback.core.conference.runtime

import com.talkback.core.webrtc.DebugSystemProperties

/**
 * Downlink decoder choice for one meeting. Read once at assembly; the result stays fixed for that session.
 */
internal data class OpusDecodeAssembly(
    val seam: ProductOpusDecoderSeam,
    val requested: String,
    val actual: String,
    val reason: String,
)

internal object OpusDecodeBackend {
    const val PROP_NATIVE: String = "debug.talkback.opus.native_decode"
    const val BACKEND_CONCENTUS: String = "CONCENTUS"
    const val BACKEND_NATIVE: String = "NATIVE"

    fun actualBackend(requestedNative: Boolean, nativeLoaded: Boolean): String =
        if (requestedNative && nativeLoaded) BACKEND_NATIVE else BACKEND_CONCENTUS

    fun create(payloadStore: OpusPayloadStore): OpusDecodeAssembly {
        val requestedNative =
            DebugSystemProperties.flagEnabled(
                PROP_NATIVE,
                defaultWhenUnset = false,
            )
        if (!requestedNative) {
            return OpusDecodeAssembly(
                seam = ConcentusOpusDecoderSeam(payloadStore),
                requested = BACKEND_CONCENTUS,
                actual = BACKEND_CONCENTUS,
                reason = "default",
            )
        }
        return try {
            NativeOpusJni.ensureLoaded()
            OpusDecodeAssembly(
                seam = NativeOpusDecoderSeam(payloadStore),
                requested = BACKEND_NATIVE,
                actual = actualBackend(requestedNative = true, nativeLoaded = true),
                reason = "prop",
            )
        } catch (error: Throwable) {
            OpusDecodeAssembly(
                seam = ConcentusOpusDecoderSeam(payloadStore),
                requested = BACKEND_NATIVE,
                actual = BACKEND_CONCENTUS,
                reason = "fallback:${error.javaClass.simpleName}",
            )
        }
    }
}
