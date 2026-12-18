package com.talkback.core.ptt

/**
 * Frozen holder identity captured before local [FloorState.release] bumps version/epoch.
 */
data class FloorReleaseBroadcast(
    val ownerKey: String,
    val requesterKey: String,
    val admissionId: String?,
    val floorVersionAfterRelease: Long,
    val floorEpochAfterRelease: Long,
)