package com.talkback.core.webrtc

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Step A: candidate builds default to remote PCM callback ON (MCU-lite path live).
 * Override with `adb shell setprop debug.talkback.echo.remote_pcm_callback 0` for Step-B replay.
 */
class EchoAecRemotePcmCallbackDefaultTest {

    @Test
    fun candidateFlavor_defaultsRemoteReceivePcmCallbackEnabled() {
        if (!EchoAecCandidateConfig.active) return
        EchoAecCandidateConfig.applyOptionalDebugSystemProperties()
        assertTrue(EchoAecCandidateConfig.remoteReceivePcmCallbackEnabled)
    }
}