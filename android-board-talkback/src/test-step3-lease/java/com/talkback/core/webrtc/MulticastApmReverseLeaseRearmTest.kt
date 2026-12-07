package com.talkback.core.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MulticastApmReverseLeaseRearmTest {
    @Test
    fun playoutActive_factoryRecreated_nativeLeaseCleared_shouldRearm() {
        assertTrue(MulticastApmReverseLeaseRearm.shouldRearm(true, kotlinLease = 1L, nativeLease = 0L))
    }

    @Test
    fun playoutActive_leasesAligned_shouldSkipRearm() {
        assertFalse(MulticastApmReverseLeaseRearm.shouldRearm(true, kotlinLease = 2L, nativeLease = 2L))
    }

    @Test
    fun sessionEnded_lateFactoryCreate_shouldNotRearm() {
        assertFalse(MulticastApmReverseLeaseRearm.shouldRearm(false, kotlinLease = 1L, nativeLease = 0L))
    }

    @Test
    fun factoryCreateWhenSessionAlreadyInactive_doesNotReEnable() {
        MulticastApmReverseFeed.enabled = true
        MulticastApmReverseFeed.enabled = false
        MulticastApmReverseFeed.onPeerConnectionFactoryCreated()
        assertFalse(MulticastApmReverseFeed.enabled)
        assertEquals(0L, MulticastApmReverseFeed.activePlayoutLeaseForDeskTest())
    }
}