package com.talkback.core.webrtc

data class MediaContinuitySnapshot(
    val ice: String = "UNKNOWN",
    val pc: String = "UNKNOWN",
    val capturing: Boolean = false,
    val muted: Boolean = false,
    val micTrackEnabled: Boolean = false,
    val remoteTrackEnabled: Boolean = false,
    val micTrackId: String = "none",
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val txPackets: Long = 0L,
    val rxPackets: Long = 0L,
    val localAudioLevel: Float = 0f,
    val remoteAudioLevel: Float = 0f,
    val txAudioEnergy: Double = 0.0,
    val rxAudioEnergy: Double = 0.0,
)
