package com.talkback.core.webrtc

/**
 * Pure policy for lease re-arm after a new [PeerConnectionFactory] is created.
 * Native may invalidate the active reverse lease when shared APM is re-registered.
 */
internal object MulticastApmReverseLeaseRearm {
    fun shouldRearm(
        productionPlayoutSessionActive: Boolean,
        kotlinLease: Long,
        nativeLease: Long,
    ): Boolean {
        if (!productionPlayoutSessionActive) return false
        if (kotlinLease == 0L) return true
        if (nativeLease == 0L) return true
        if (kotlinLease != nativeLease) return true
        return false
    }
}