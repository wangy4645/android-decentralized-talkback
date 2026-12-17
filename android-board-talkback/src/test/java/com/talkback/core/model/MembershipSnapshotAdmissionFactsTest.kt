package com.talkback.core.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MembershipSnapshotAdmissionFactsTest {

    @Test
    fun roundTrip_floorAdmissionFacts() {
        val snapshot = MembershipSnapshot(
            rosterEpoch = 2L,
            anchorEpoch = 0L,
            members = listOf("M01-E01", "M03-E01"),
            floorAdmissionFactsByModuleId = mapOf("M03" to "admission-uuid"),
        )
        val decoded = MembershipSnapshot.decode(snapshot.encode())!!
        assertEquals(mapOf("M03" to "admission-uuid"), decoded.floorAdmissionFactsByModuleId)
    }

    @Test
    fun decode_omitsFactsWhenAbsent() {
        val json = JSONObject()
            .put("rosterEpoch", 1L)
            .put("anchorEpoch", 0L)
            .put("members", org.json.JSONArray().put("M01-E01"))
        val decoded = MembershipSnapshot.decode(json)!!
        assertEquals(emptyMap<String, String>(), decoded.floorAdmissionFactsByModuleId)
    }
}