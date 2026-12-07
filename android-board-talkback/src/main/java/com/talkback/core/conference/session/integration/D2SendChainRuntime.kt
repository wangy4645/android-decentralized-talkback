package com.talkback.core.conference.session.integration

import com.talkback.BuildConfig
import com.talkback.core.webrtc.DebugSystemProperties

/**
 * D2 gates. Production: Pre-APM [ProcessLocalMicFrameSource], no mux, no capture observe.
 * Echo team candidate: POST mux on + lite TX path telemetry; full APM_IN/OUT observe still opt-in.
 */
object D2SendChainRuntime {
    const val PROP_POST_APM_MUX = "debug.talkback.d2.post_apm_mux"
    const val PROP_CAPTURE_OBSERVE = "debug.talkback.d2.capture_observe"
    const val PROP_TX_PATH_TELEMETRY = "debug.talkback.d2.tx_path_telemetry"
    const val PROP_SEND_HEADROOM = "debug.talkback.d2.send_headroom"

    /** Post-APM mux with Pre-APM fallback when POST stream stale (150 ms). */
    @Volatile
    var postApmMuxEnabled: Boolean = BuildConfig.ECHO_AEC_TEAM_CANDIDATE

    /** APM_IN/APM_OUT (A12) + S2 per-second rollup — diagnostic only. */
    @Volatile
    var captureChainObserveEnabled: Boolean = false

    /**
     * Per-second [D2TxPathTelemetry] / D2_TX_PATH_SECOND without full capture observe.
     * Candidate default on so POST vs PRE fallback is visible when capture_observe=0.
     */
    @Volatile
    var txPathTelemetryEnabled: Boolean = BuildConfig.ECHO_AEC_TEAM_CANDIDATE

    @Volatile
    var sendHeadroomEnabled: Boolean = false

    fun applyOptionalDebugSystemProperties() {
        val candidate = BuildConfig.ECHO_AEC_TEAM_CANDIDATE
        postApmMuxEnabled =
            DebugSystemProperties.flagEnabled(PROP_POST_APM_MUX, defaultWhenUnset = candidate)
        captureChainObserveEnabled =
            DebugSystemProperties.flagEnabled(PROP_CAPTURE_OBSERVE, defaultWhenUnset = false)
        txPathTelemetryEnabled =
            DebugSystemProperties.flagEnabled(PROP_TX_PATH_TELEMETRY, defaultWhenUnset = candidate) ||
                captureChainObserveEnabled
        sendHeadroomEnabled =
            DebugSystemProperties.flagEnabled(PROP_SEND_HEADROOM, defaultWhenUnset = false)
    }
}
