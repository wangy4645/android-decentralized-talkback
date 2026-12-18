package com.talkback.core.model

import org.json.JSONObject

/**
 * JSON payload for floor control messages (FLOOR_REQUEST / FLOOR_GRANTED / FLOOR_DENY / FLOOR_RELEASE).
 */
data class FloorPayload(
    val floorVersion: Long,
    val floorEpoch: Long,
    val priority: EndpointPriority = EndpointPriority.NORMAL,
    val requesterKey: String = "",
    /** Observability-only correlation id; does not affect floor semantics. */
    val traceId: Long = 0L,
    /** Original PTT request sequence; present on GRANTED/DENY responses when supported. */
    val requestVersion: Long? = null,
    val admissionId: String? = null,
) {
    fun encode(): String {
        val json = JSONObject()
            .put("floorVersion", floorVersion)
            .put("floorEpoch", floorEpoch)
            .put("priority", priority.normalized().name)
            .put("requesterKey", requesterKey)
        if (traceId > 0L) {
            json.put("traceId", traceId)
        }
        if (requestVersion != null) {
            json.put("requestVersion", requestVersion)
        }
        if (!admissionId.isNullOrBlank()) {
            json.put("admissionId", admissionId)
        }
        return json.toString()
    }

    companion object {
        fun decode(raw: String): FloorPayload {
            if (raw.isBlank()) return FloorPayload(0, 0)
            return runCatching {
                val json = JSONObject(raw)
                val requestVersion = if (json.has("requestVersion")) {
                    json.optLong("requestVersion")
                } else {
                    null
                }
                val admissionId = json.optString("admissionId", "").takeIf { it.isNotBlank() }
                FloorPayload(
                    floorVersion = json.optLong("floorVersion", 0),
                    floorEpoch = json.optLong("floorEpoch", 0),
                    priority = parseEndpointPriority(json.optString("priority", "NORMAL")),
                    requesterKey = json.optString("requesterKey", ""),
                    traceId = json.optLong("traceId", 0L),
                    requestVersion = requestVersion,
                    admissionId = admissionId,
                )
            }.getOrDefault(FloorPayload(0, 0))
        }

        fun forRequest(
            requester: EndpointAddress,
            floorVersion: Long,
            floorEpoch: Long,
            priority: EndpointPriority,
            traceId: Long = 0L,
            admissionId: String? = null,
        ): FloorPayload = FloorPayload(
            floorVersion = floorVersion,
            floorEpoch = floorEpoch,
            priority = priority.normalized(),
            requesterKey = requester.key,
            traceId = traceId,
            admissionId = admissionId,
        )
    }
}
