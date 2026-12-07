package com.talkback.core.webrtc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AecExperimentRuntimeDeskTest {
    @Test
    fun default_hwAec_true_when_no_system_property() {
        assertTrue(AecExperimentRuntime.useHardwareAcousticEchoCanceler)
    }

    @Test
    fun candidate_model_policy_disables_hw_aec_only_for_software_aec_models() {
        assertFalse(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = true, deviceModel = "DSJ-A7S"))
        assertFalse(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = true, deviceModel = "DSJ_A7S"))
        assertFalse(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = true, deviceModel = " dsj-a7s "))
        assertTrue(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = true, deviceModel = "RMX3946"))
        assertTrue(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = true, deviceModel = "ELS-AN00"))
        assertTrue(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = true, deviceModel = "MLD-AL10"))
        assertTrue(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = true, deviceModel = "g80l_221_v1_fhd"))
        assertTrue(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = true, deviceModel = null))
        assertTrue(AecExperimentRuntime.defaultUseHardwareAec(echoCandidate = false, deviceModel = "DSJ-A7S"))
    }
}