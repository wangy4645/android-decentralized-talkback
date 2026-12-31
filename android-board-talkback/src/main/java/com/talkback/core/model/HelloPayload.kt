package com.talkback.core.model

import com.talkback.core.session.gbc.trust.mesh.MeshPeerTrustHelloDigest
import org.json.JSONArray
import org.json.JSONObject

data class RemoteEndpointInfo(
    val endpointId: String,
    val displayName: String,
    val online: Boolean,
    val priority: EndpointPriority = EndpointPriority.NORMAL
) {
    fun encodeJson(): JSONObject = JSONObject()
        .put("endpointId", endpointId)
        .put("displayName", displayName)
        .put("online", online)
        .put("priority", priority.normalized().name)

    companion object {
        fun decodeJson(json: JSONObject): RemoteEndpointInfo = RemoteEndpointInfo(
            endpointId = json.getString("endpointId"),
            displayName = json.optString("displayName", ""),
            online = json.optBoolean("online", false),
            priority = parsePriority(json.optString("priority", "NORMAL"))
        )

        private fun parsePriority(raw: String): EndpointPriority = parseEndpointPriority(raw)
    }
}

/**
 * Authority-published floor snapshot carried in HELLO (replicas omit this field).
 * [ownerKey] null means authority reports no current floor holder.
 */
data class FloorSnapshotDigest(
    val epoch: Long,
    val version: Long,
    val ownerKey: String?,
    val ownerPriority: EndpointPriority = EndpointPriority.NORMAL,
    /** ACTIVE floor admission for the HELLO recipient; omit on legacy senders. */
    val targetAdmissionId: String? = null,
) {
    fun encodeJson(): JSONObject {
        val json = JSONObject()
            .put("epoch", epoch)
            .put("version", version)
        if (ownerKey != null) {
            json.put("ownerKey", ownerKey)
            json.put("ownerPriority", ownerPriority.normalized().name)
        } else {
            json.put("ownerKey", JSONObject.NULL)
        }
        targetAdmissionId?.takeIf { it.isNotBlank() }?.let { json.put("targetAdmissionId", it) }
        return json
    }

    companion object {
        fun decodeJson(json: JSONObject): FloorSnapshotDigest {
            val ownerKey = if (json.has("ownerKey") && !json.isNull("ownerKey")) {
                json.getString("ownerKey").takeIf { it.isNotBlank() }
            } else {
                null
            }
            val priority = parseEndpointPriority(json.optString("ownerPriority", "NORMAL"))
            val targetAdmissionId =
                json.optString("targetAdmissionId", "").takeIf { it.isNotBlank() }
            return FloorSnapshotDigest(
                epoch = json.getLong("epoch"),
                version = json.getLong("version"),
                ownerKey = ownerKey,
                ownerPriority = priority,
                targetAdmissionId = targetAdmissionId,
            )
        }
    }
}

data class StarMediaFactDigest(
    val spokeModuleId: String,
    val usable: Boolean
)

/** Conference-scoped media facts; never inferred from channel-level HELLO primary fields. */
data class ConferenceStarMediaFactsDigest(
    val conferenceId: String,
    val anchorModuleId: String,
    val anchorEpoch: Long,
    val meshGeneration: Long,
    val facts: List<StarMediaFactDigest>
)

data class HelloPayload(
    val moduleId: String,
    val endpoints: List<RemoteEndpointInfo>,
    val charging: Boolean = false,
    val batteryPercent: Int = 100,
    val onlineSinceMs: Long = 0L,
    val anchorEpoch: Long = 0L,
    val primaryModuleId: String? = null,
    val backupModuleId: String? = null,
    /** Exact GROUP session owning primary/backup/anchorEpoch. */
    val anchorSessionId: String? = null,
    val channelId: String? = null,
    /** Exact session scope for roster digest fields; absent legacy HELLO is never bound to a CONFERENCE by channel alone. */
    val membershipSessionId: String? = null,
    val membershipSessionType: String? = null,
    val rosterEpoch: Long = 0L,
    val meshGeneration: Long = 0L,
    val memberHash: Int = 0,
    val floorSnapshot: FloorSnapshotDigest? = null,
    /** PRR re-announce only: local transport epoch at send time. */
    val transportEpoch: Long = 0L,
    /** CPP per-edge media facts; producer is [moduleId], edge is (primary, spoke). */
    val starMediaFacts: List<StarMediaFactDigest> = emptyList(),
    /** Explicitly scoped meeting facts. Legacy [starMediaFacts] are not authoritative for conferences. */
    val conferenceStarMediaFacts: ConferenceStarMediaFactsDigest? = null,
    /** Optional Profile01 signing / establishment SPKI for late mesh peers. */
    val meshTrust: MeshPeerTrustHelloDigest? = null,
    /** Sender declares an ACTIVE floor admission id for the scoped GROUP session (B1). */
    val senderActiveAdmissionId: String? = null,
    /** Populated by [decode]; true when JSON contained senderActiveAdmissionId. */
    val senderActiveAdmissionFieldPresent: Boolean = false,
) {
    fun encode(): String {
        val arr = JSONArray()
        endpoints.forEach { ep -> arr.put(ep.encodeJson()) }
        val json = JSONObject()
            .put("moduleId", moduleId)
            .put("endpoints", arr)
            .put("charging", charging)
            .put("batteryPercent", batteryPercent.coerceIn(0, 100))
        if (onlineSinceMs > 0L) {
            json.put("onlineSinceMs", onlineSinceMs)
        }
        if (anchorEpoch > 0L) {
            json.put("anchorEpoch", anchorEpoch)
        }
        if (!primaryModuleId.isNullOrBlank()) {
            json.put("primaryModuleId", primaryModuleId)
        }
        if (!backupModuleId.isNullOrBlank()) {
            json.put("backupModuleId", backupModuleId)
        }
        if (!anchorSessionId.isNullOrBlank()) {
            json.put("anchorSessionId", anchorSessionId)
        }
        if (!channelId.isNullOrBlank()) {
            json.put("channelId", channelId)
        }
        if (!membershipSessionId.isNullOrBlank() && !membershipSessionType.isNullOrBlank()) {
            json.put("membershipSessionId", membershipSessionId)
            json.put("membershipSessionType", membershipSessionType)
        }
        if (rosterEpoch > 0L) {
            json.put("rosterEpoch", rosterEpoch)
        }
        if (meshGeneration > 0L) {
            json.put("meshGeneration", meshGeneration)
        }
        if (memberHash != 0) {
            json.put("memberHash", memberHash)
        }
        if (floorSnapshot != null) {
            json.put("floorSnapshot", floorSnapshot.encodeJson())
        }
        if (transportEpoch > 0L) {
            json.put("transportEpoch", transportEpoch)
        }
        if (starMediaFacts.isNotEmpty()) {
            val arrFacts = JSONArray()
            starMediaFacts.forEach { fact ->
                arrFacts.put(
                    JSONObject()
                        .put("spoke", fact.spokeModuleId)
                        .put("usable", fact.usable)
                )
            }
            json.put("starMediaFacts", arrFacts)
        }
        conferenceStarMediaFacts?.let { digest ->
            val arrFacts = JSONArray()
            digest.facts.forEach { fact ->
                arrFacts.put(JSONObject().put("spoke", fact.spokeModuleId).put("usable", fact.usable))
            }
            json.put(
                "conferenceStarMediaFacts",
                JSONObject()
                    .put("conferenceId", digest.conferenceId)
                    .put("anchorModuleId", digest.anchorModuleId)
                    .put("anchorEpoch", digest.anchorEpoch)
                    .put("meshGeneration", digest.meshGeneration)
                    .put("facts", arrFacts)
            )
        }
        meshTrust?.let { json.put("meshTrust", it.encodeJson()) }
        if (senderActiveAdmissionFieldPresent) {
            if (!senderActiveAdmissionId.isNullOrBlank()) {
                json.put("senderActiveAdmissionId", senderActiveAdmissionId)
            } else {
                json.put("senderActiveAdmissionId", JSONObject.NULL)
            }
        } else {
            senderActiveAdmissionId?.takeIf { it.isNotBlank() }?.let {
                json.put("senderActiveAdmissionId", it)
            }
        }
        return json.toString()
    }

    companion object {
        fun decode(raw: String): HelloPayload? = runCatching {
            val json = JSONObject(raw)
            val arr = json.getJSONArray("endpoints")
            val list = (0 until arr.length()).map { i ->
                RemoteEndpointInfo.decodeJson(arr.getJSONObject(i))
            }
            HelloPayload(
                moduleId = json.getString("moduleId"),
                endpoints = list,
                charging = json.optBoolean("charging", false),
                batteryPercent = json.optInt("batteryPercent", 100),
                onlineSinceMs = json.optLong("onlineSinceMs", 0L),
                anchorEpoch = json.optLong("anchorEpoch", 0L),
                primaryModuleId = json.optString("primaryModuleId").takeIf { it.isNotBlank() },
                backupModuleId = json.optString("backupModuleId").takeIf { it.isNotBlank() },
                anchorSessionId = json.optString("anchorSessionId").takeIf { it.isNotBlank() },
                channelId = json.optString("channelId").takeIf { it.isNotBlank() },
                membershipSessionId = json.optString("membershipSessionId").takeIf { it.isNotBlank() },
                membershipSessionType = json.optString("membershipSessionType").takeIf { it.isNotBlank() },
                rosterEpoch = json.optLong("rosterEpoch", 0L),
                meshGeneration = json.optLong("meshGeneration", 0L),
                memberHash = json.optInt("memberHash", 0),
                floorSnapshot = json.optJSONObject("floorSnapshot")?.let {
                    FloorSnapshotDigest.decodeJson(it)
                },
                transportEpoch = json.optLong("transportEpoch", 0L),
                starMediaFacts = decodeStarMediaFacts(json.optJSONArray("starMediaFacts")),
                conferenceStarMediaFacts = decodeConferenceStarMediaFacts(
                    json.optJSONObject("conferenceStarMediaFacts")
                ),
                meshTrust = MeshPeerTrustHelloDigest.decodeJson(json.optJSONObject("meshTrust")),
                senderActiveAdmissionId =
                    if (json.has("senderActiveAdmissionId") && !json.isNull("senderActiveAdmissionId")) {
                        json.optString("senderActiveAdmissionId").takeIf { it.isNotBlank() }
                    } else {
                        null
                    },
                senderActiveAdmissionFieldPresent = json.has("senderActiveAdmissionId"),
            )
        }.getOrNull()

        private fun decodeStarMediaFacts(arr: JSONArray?): List<StarMediaFactDigest> {
            if (arr == null || arr.length() == 0) return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val spoke = obj.optString("spoke").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                StarMediaFactDigest(spokeModuleId = spoke, usable = obj.optBoolean("usable", false))
            }
        }

        private fun decodeConferenceStarMediaFacts(json: JSONObject?): ConferenceStarMediaFactsDigest? {
            if (json == null) return null
            val conferenceId = json.optString("conferenceId").takeIf { it.isNotBlank() } ?: return null
            val anchorModuleId = json.optString("anchorModuleId").takeIf { it.isNotBlank() } ?: return null
            val anchorEpoch = json.optLong("anchorEpoch", 0L).takeIf { it > 0L } ?: return null
            val facts = decodeStarMediaFacts(json.optJSONArray("facts"))
            return ConferenceStarMediaFactsDigest(
                conferenceId = conferenceId,
                anchorModuleId = anchorModuleId,
                anchorEpoch = anchorEpoch,
                meshGeneration = json.optLong("meshGeneration", 0L),
                facts = facts
            )
        }
    }
}
