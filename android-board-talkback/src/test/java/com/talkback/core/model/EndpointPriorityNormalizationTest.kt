package com.talkback.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class EndpointPriorityNormalizationTest {

    @Test
    fun normalized_mapsEmergencyToDispatch() {
        assertEquals(EndpointPriority.DISPATCH, EndpointPriority.EMERGENCY.normalized())
    }

    @Test
    fun parseEndpointPriority_mapsLegacyAndDefaults() {
        assertEquals(EndpointPriority.NORMAL, parseEndpointPriority("NORMAL"))
        assertEquals(EndpointPriority.DISPATCH, parseEndpointPriority("DISPATCH"))
        assertEquals(EndpointPriority.DISPATCH, parseEndpointPriority("EMERGENCY"))
        assertEquals(EndpointPriority.NORMAL, parseEndpointPriority(""))
        assertEquals(EndpointPriority.NORMAL, parseEndpointPriority("bogus"))
    }
}