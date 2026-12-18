package com.talkback.core.ptt

data class FloorPreemptionNotice(
    val requesterKey: String,
    val admissionId: String,
    val requestVersion: Long,
) {
    fun noticeKey(): String = "$admissionId|$requestVersion"
}