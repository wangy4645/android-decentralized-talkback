package com.talkback.core.model

import com.talkback.core.session.gbc.trust.mesh.MeshPeerTrustHelloDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class HelloPayloadTest {
    @Test
    fun encodeDecode_roundTrip_preservesPriority() {
        val payload = HelloPayload(
            moduleId = "M02",
            endpoints = listOf(
                RemoteEndpointInfo(
                    endpointId = "E01",
                    displayName = "Lead",
                    online = true,
                    priority = EndpointPriority.EMERGENCY
                )
            )
        )
        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded)
        assertEquals(EndpointPriority.DISPATCH, decoded!!.endpoints.single().priority)
    }

    @Test
    fun legacyWireEmergencyEndpoint_normalizesToDispatch() {
        val raw =
            """{"moduleId":"M02","endpoints":[{"endpointId":"E01","displayName":"Lead","online":true,"priority":"EMERGENCY"}]}"""
        val decoded = HelloPayload.decode(raw)
        assertNotNull(decoded)
        assertEquals(EndpointPriority.DISPATCH, decoded!!.endpoints.single().priority)
    }

    @Test
    fun encode_neverPublishesEmergencyPriority_onWire() {
        val payload = HelloPayload(
            moduleId = "M02",
            endpoints = listOf(
                RemoteEndpointInfo("E01", "Lead", true, EndpointPriority.EMERGENCY)
            )
        )
        val raw = payload.encode()
        assertFalse(raw.contains("EMERGENCY"))
        assertTrue(raw.contains("DISPATCH"))
    }

    @Test
    fun decode_missingPriority_defaultsNormal() {
        val raw = """{"moduleId":"M02","endpoints":[{"endpointId":"E01","displayName":"X","online":true}]}"""
        val decoded = HelloPayload.decode(raw)
        assertNotNull(decoded)
        assertEquals(EndpointPriority.NORMAL, decoded!!.endpoints.single().priority)
    }

    @Test
    fun encodeDecode_roundTrip_preservesTopologyDigest() {
        val payload = HelloPayload(
            moduleId = "M01",
            endpoints = emptyList(),
            channelId = "CH-01",
            rosterEpoch = 2L,
            meshGeneration = 0L,
            memberHash = 12345
        )
        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded)
        assertEquals(2L, decoded!!.rosterEpoch)
        assertEquals(12345, decoded.memberHash)
    }

    @Test
    fun encodeDecode_roundTrip_preservesFloorSnapshot() {
        val snapshot = FloorSnapshotDigest(
            epoch = 5L,
            version = 6L,
            ownerKey = "M02-E01",
            ownerPriority = EndpointPriority.EMERGENCY
        )
        val payload = HelloPayload(
            moduleId = "M01",
            endpoints = emptyList(),
            channelId = "CH-01",
            floorSnapshot = snapshot
        )
        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded)
        assertNotNull(decoded!!.floorSnapshot)
        assertEquals(5L, decoded.floorSnapshot!!.epoch)
        assertEquals(6L, decoded.floorSnapshot!!.version)
        assertEquals("M02-E01", decoded.floorSnapshot!!.ownerKey)
        assertEquals(EndpointPriority.DISPATCH, decoded.floorSnapshot!!.ownerPriority)
        assertEquals(null, decoded.floorSnapshot!!.targetAdmissionId)
    }

    @Test
    fun encodeDecode_roundTrip_preservesTargetAdmissionId() {
        val snapshot =
            FloorSnapshotDigest(
                epoch = 1L,
                version = 2L,
                ownerKey = "M01-E01",
                targetAdmissionId = "adm-restart-01",
            )
        val payload =
            HelloPayload(
                moduleId = "M01",
                endpoints = emptyList(),
                floorSnapshot = snapshot,
            )
        val decoded = HelloPayload.decode(payload.encode())!!
        assertEquals("adm-restart-01", decoded.floorSnapshot!!.targetAdmissionId)
    }

    @Test
    fun legacyWireEmergencyFloorSnapshot_normalizesToDispatch() {
        val raw =
            """{"moduleId":"M01","endpoints":[],"channelId":"CH-01","floorSnapshot":{"epoch":5,"version":6,"ownerKey":"M02-E01","ownerPriority":"EMERGENCY"}}"""
        val decoded = HelloPayload.decode(raw)
        assertEquals(EndpointPriority.DISPATCH, decoded!!.floorSnapshot!!.ownerPriority)
    }

    @Test
    fun encode_floorSnapshot_neverPublishesEmergency_onWire() {
        val payload = HelloPayload(
            moduleId = "M01",
            endpoints = emptyList(),
            floorSnapshot = FloorSnapshotDigest(
                epoch = 1L,
                version = 2L,
                ownerKey = "M01-E01",
                ownerPriority = EndpointPriority.EMERGENCY
            )
        )
        val raw = payload.encode()
        assertFalse(raw.contains("EMERGENCY"))
        assertTrue(raw.contains("DISPATCH"))
    }

    @Test
    fun encodeDecode_vacantFloorSnapshot_ownerKeyNull() {
        val snapshot = FloorSnapshotDigest(epoch = 3L, version = 4L, ownerKey = null)
        val payload = HelloPayload(
            moduleId = "M01",
            endpoints = emptyList(),
            channelId = "CH-01",
            floorSnapshot = snapshot
        )
        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded)
        assertNotNull(decoded!!.floorSnapshot)
        assertNull(decoded.floorSnapshot!!.ownerKey)
    }

    @Test
    fun encodeDecode_replicaHello_omitsFloorSnapshot() {
        val payload = HelloPayload(moduleId = "M03", endpoints = emptyList(), channelId = "CH-01")
        val raw = payload.encode()
        assertEquals(null, HelloPayload.decode(raw)!!.floorSnapshot)
    }

    @Test
    fun b1_01_encodeDecode_senderActiveAdmissionId() {
        val payload =
            HelloPayload(
                moduleId = "M03",
                endpoints = emptyList(),
                channelId = "CH-01",
                membershipSessionId = "grp:CH-01",
                membershipSessionType = "GROUP",
                senderActiveAdmissionId = "adm-live-1",
            )
        val raw = payload.encode()
        assertTrue(raw.contains("senderActiveAdmissionId"))
        val decoded = HelloPayload.decode(raw)!!
        assertEquals("adm-live-1", decoded.senderActiveAdmissionId)
        assertTrue(decoded.senderActiveAdmissionFieldPresent)
    }

    @Test
    fun b1_02_encode_omitsSenderActiveAdmissionWhenNull() {
        val raw =
            HelloPayload(
                moduleId = "M02",
                endpoints = emptyList(),
                channelId = "CH-01",
            ).encode()
        assertFalse(raw.contains("senderActiveAdmissionId"))
        val decoded = HelloPayload.decode(raw)!!
        assertFalse(decoded.senderActiveAdmissionFieldPresent)
    }

    @Test
    fun b1_03_legacyWire_hasNoSenderField() {
        val raw = """{"moduleId":"M02","endpoints":[],"channelId":"CH-01"}"""
        val decoded = HelloPayload.decode(raw)!!
        assertNull(decoded.senderActiveAdmissionId)
        assertFalse(decoded.senderActiveAdmissionFieldPresent)
    }

    @Test
    fun encodeDecode_prrTransportEpoch_roundTrips() {
        val payload = HelloPayload(
            moduleId = "M01",
            endpoints = emptyList(),
            transportEpoch = 6L
        )
        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded)
        assertEquals(6L, decoded!!.transportEpoch)
    }

    @Test
    fun encodeDecode_starMediaFacts_roundTrip() {
        val payload = HelloPayload(
            moduleId = "M01",
            endpoints = emptyList(),
            primaryModuleId = "M01",
            starMediaFacts = listOf(
                StarMediaFactDigest(spokeModuleId = "M04", usable = false),
                StarMediaFactDigest(spokeModuleId = "M02", usable = true)
            )
        )
        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded)
        assertEquals(2, decoded!!.starMediaFacts.size)
        assertEquals("M04", decoded.starMediaFacts[0].spokeModuleId)
        assertEquals(false, decoded.starMediaFacts[0].usable)
        assertEquals(true, decoded.starMediaFacts[1].usable)
    }

    @Test
    fun encodeDecode_conferenceStarMediaFactsAreExplicitlyScoped() {
        val payload = HelloPayload(
            moduleId = "M03",
            endpoints = emptyList(),
            channelId = "channel-1",
            primaryModuleId = "M01",
            conferenceStarMediaFacts = ConferenceStarMediaFactsDigest(
                conferenceId = "conference-m03",
                anchorModuleId = "M03",
                anchorEpoch = 101L,
                meshGeneration = 7L,
                facts = listOf(StarMediaFactDigest("M04", true))
            )
        )

        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded)
        val digest = decoded!!.conferenceStarMediaFacts
        assertNotNull(digest)
        assertEquals("conference-m03", digest!!.conferenceId)
        assertEquals("M03", digest.anchorModuleId)
        assertEquals(101L, digest.anchorEpoch)
        assertEquals(7L, digest.meshGeneration)
        assertEquals("M04", digest.facts.single().spokeModuleId)
    }

    @Test
    fun encodeDecode_meshTrust_roundTrip() {
        val digest =
            MeshPeerTrustHelloDigest(
                signingPublicKeySpki = byteArrayOf(1, 2, 3),
                signingKeyVersion = 1L,
                establishmentPublicKeySpki = byteArrayOf(4, 5),
                establishmentKeyVersion = 2L,
            )
        val payload =
            HelloPayload(
                moduleId = "M05",
                endpoints = emptyList(),
                meshTrust = digest,
            )
        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded?.meshTrust)
        assertTrue(decoded!!.meshTrust!!.hasSigningMaterial())
        assertTrue(decoded.meshTrust!!.hasEstablishmentMaterial())
    }

    @Test
    fun encodeDecode_meshTrust_gkeProofRoundTrip() {
        val digest =
            MeshPeerTrustHelloDigest(
                signingPublicKeySpki = byteArrayOf(1),
                signingKeyVersion = 1L,
                establishmentPublicKeySpki = byteArrayOf(2),
                establishmentKeyVersion = 1L,
                gkeNonceHex = "aabbcc",
                gkeProofHex = "deadbeef",
            )
        val payload =
            HelloPayload(
                moduleId = "M05",
                endpoints = emptyList(),
                meshTrust = digest,
            )
        val decoded = HelloPayload.decode(payload.encode())
        assertNotNull(decoded?.meshTrust)
        assertTrue(decoded!!.meshTrust!!.hasGkeEstablishmentProof())
    }
}
