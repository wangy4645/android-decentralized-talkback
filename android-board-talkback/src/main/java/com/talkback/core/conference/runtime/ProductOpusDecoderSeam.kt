package com.talkback.core.conference.runtime

/**
 * Production downlink decoder used by [com.talkback.core.conference.transport.ConferenceMulticastRealMediaAssembly].
 * Covers decode, pool lifetime, and the teardown/stat reads the session wiring already makes.
 */
interface ProductOpusDecoderSeam : OpusDecodeSeam, OpusDecoderLifecycleSeam {
    val decodeSuccessCount: Long
}
