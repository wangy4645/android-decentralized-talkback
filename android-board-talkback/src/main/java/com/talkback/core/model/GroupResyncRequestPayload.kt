package com.talkback.core.model

import org.json.JSONObject

data class GroupResyncRequestPayload(
    val channelId: String,
    val requesterRosterEpoch: Long,
    /** Optional. Authority may reconcile from this id; it must not register it as ACTIVE. */
    val requesterAdmissionId: String? = null,
) {
    fun encode(): String {
        val json = JSONObject()
            .put("channelId", channelId)
            .put("requesterRosterEpoch", requesterRosterEpoch)
        requesterAdmissionId?.takeIf { it.isNotBlank() }?.let { json.put("requesterAdmissionId", it) }
        return json.toString()
    }

    companion object {
        fun decode(raw: String): GroupResyncRequestPayload? = runCatching {
            val json = JSONObject(raw)
            GroupResyncRequestPayload(
                channelId = json.getString("channelId"),
                requesterRosterEpoch = json.optLong("requesterRosterEpoch", 0L),
                requesterAdmissionId = json.optString("requesterAdmissionId").takeIf { it.isNotBlank() },
            )
        }.getOrNull()
    }
}
