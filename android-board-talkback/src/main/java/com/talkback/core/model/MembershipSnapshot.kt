package com.talkback.core.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Authority-pushed membership view for RESYNC / snapshot-only GROUP_INVITE.
 * Does not carry media; receivers apply via [com.talkback.core.session.GroupMembershipSupport.applyMembershipSnapshot].
 */
data class MembershipSnapshot(
    val rosterEpoch: Long,
    val anchorEpoch: Long,
    val members: List<String>,
    /** moduleId → active floor admissionId (PR3-B). */
    val floorAdmissionFactsByModuleId: Map<String, String> = emptyMap(),
) {
    fun encode(): JSONObject {
        val arr = JSONArray()
        members.forEach { arr.put(it) }
        val json = JSONObject()
            .put("rosterEpoch", rosterEpoch)
            .put("anchorEpoch", anchorEpoch)
            .put("members", arr)
        if (floorAdmissionFactsByModuleId.isNotEmpty()) {
            val facts = JSONObject()
            floorAdmissionFactsByModuleId.forEach { (moduleId, admissionId) ->
                facts.put(moduleId, admissionId)
            }
            json.put("floorAdmissionFacts", facts)
        }
        return json
    }

    companion object {
        fun decode(json: JSONObject): MembershipSnapshot? = runCatching {
            val membersArr = json.optJSONArray("members") ?: JSONArray()
            val members = buildList {
                for (i in 0 until membersArr.length()) {
                    add(membersArr.getString(i))
                }
            }
            val factsJson = json.optJSONObject("floorAdmissionFacts")
            val admissionFacts = buildMap {
                if (factsJson != null) {
                    factsJson.keys().forEach { key ->
                        val value = factsJson.optString(key).takeIf { it.isNotBlank() } ?: return@forEach
                        put(key, value)
                    }
                }
            }
            MembershipSnapshot(
                rosterEpoch = json.getLong("rosterEpoch"),
                anchorEpoch = json.optLong("anchorEpoch", 0L),
                members = members,
                floorAdmissionFactsByModuleId = admissionFacts,
            )
        }.getOrNull()
    }
}
