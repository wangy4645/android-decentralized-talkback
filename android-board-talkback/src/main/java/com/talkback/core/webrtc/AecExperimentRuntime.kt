package com.talkback.core.webrtc

import android.os.Build
import com.talkback.BuildConfig
import java.util.Locale

/**
 * Hardware vs software AEC ownership on shared ADM (cold-start only; read in [WebRtcSharedFactory]).
 */
object AecExperimentRuntime {
    const val PROP_USE_HW_AEC = "debug.talkback.aec.use_hw_aec"

    /**
     * Device models whose built-in hardware AEC fails to cancel multicast speaker playback
     * (measured in 5-device field tests: DSJ_A7S leaked -9.6 dBFS with HW AEC vs -inf dBFS
     * with M1 software AEC3 + REVERSE_INJECT). Matched case-insensitively against [Build.MODEL].
     */
    val SOFTWARE_AEC_MODELS: Set<String> = setOf("DSJ-A7S")

    internal fun safeBuildModel(): String? = runCatching { Build.MODEL }.getOrNull()

    internal fun defaultUseHardwareAec(
        echoCandidate: Boolean = BuildConfig.ECHO_AEC_TEAM_CANDIDATE,
        deviceModel: String? = safeBuildModel(),
    ): Boolean {
        if (!echoCandidate) return true
        val normalized =
            deviceModel?.trim()?.uppercase(Locale.US)?.replace('_', '-') ?: return true
        return normalized !in SOFTWARE_AEC_MODELS
    }

    /**
     * Default hardware AEC on for all devices except known [SOFTWARE_AEC_MODELS] on echo candidate
     * builds (which route to M1 software AEC3 + REVERSE_INJECT). Overridable via [PROP_USE_HW_AEC].
     */
    @Volatile
    var useHardwareAcousticEchoCanceler: Boolean = defaultUseHardwareAec()

    fun applyOptionalDebugSystemProperties() {
        useHardwareAcousticEchoCanceler =
            DebugSystemProperties.flagEnabled(
                PROP_USE_HW_AEC,
                defaultWhenUnset = defaultUseHardwareAec(),
            )
    }
}