package com.talkback.core.conference.session.integration

import com.talkback.core.conference.session.ConferenceSessionMediaBridge
import com.talkback.core.conference.session.ConferenceSessionMediaCoordinatorDelegate
import com.talkback.core.conference.session.ConferenceSessionMediaControlFactRegistry
import com.talkback.core.conference.session.ConferenceSessionMediaWiring
import com.talkback.core.conference.session.gbc.ConferenceSessionMediaGbcPublisherBridge
import com.talkback.core.conference.session.profile01.Profile01ConferenceMediaFactIngress
import com.talkback.core.conference.session.profile01.Profile01ConferenceMediaFactValidator
import com.talkback.core.conference.session.profile01.Profile01DirectedWireFixtures
import com.talkback.core.conference.session.profile01.wire.Profile01MediaKeyPackageDecryptResult
import com.talkback.core.conference.session.profile01.wire.Profile01MediaKeyPackageDecryptSeam
import com.talkback.core.conference.session.profile01.wire.Profile01Q5EmbeddedVectors
import com.talkback.core.conference.session.profile01.wire.Profile01Q5TestRecipientKeyEstablishmentSeam
import com.talkback.core.conference.session.profile01.wire.Profile01WireConstants
import com.talkback.core.conference.transport.Slice4MulticastNetworkConstants
import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** P0-2 — post-bind SOURCE pending queue + membership-head retry must not break wire ingress. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MeetingProfile01PendingSourceAwaitingMembershipDeskTest {
    private val sessionId = "pending-source-membership-session"
    private val channelId = Profile01DirectedWireFixtures.CHANNEL_ID
    private val conferenceId = Profile01DirectedWireFixtures.CONFERENCE_ID
    private val registry = ConferenceSessionMediaControlFactRegistry()
    private val supplementRegistry =
        com.talkback.core.conference.session.profile01.Profile01SessionMediaSupplementRegistry()
    private val sessionIndex = MeetingProfile01ConferenceSessionIndex()
    private val preBindRetention = MeetingProfile01PreBindFactRetention()
    private val ingress =
        Profile01ConferenceMediaFactIngress(
            validator =
                Profile01ConferenceMediaFactValidator(
                    Profile01DirectedWireFixtures.goldenVectorTrustBoundary(),
                ),
            publisherBridge = ConferenceSessionMediaGbcPublisherBridge(registry),
            mediaKeyDecrypt =
                Profile01MediaKeyPackageDecryptSeam(
                    Profile01Q5TestRecipientKeyEstablishmentSeam.defaultSeam(),
                ),
            supplementRegistry = supplementRegistry,
        )
    private lateinit var wireIngress: MeetingProfile01FactWireIngress

    @Before
    fun setUp() {
        MeetingProductMediaShadow.enabled = true
        ConferenceSessionMediaBridge.wiring = ConferenceSessionMediaWiring.forHarness()
        ConferenceSessionMediaCoordinatorDelegate.factPort =
            MeetingProfile01AwareConferenceSessionMediaFactPort(registry, sessionIndex)
        sessionIndex.registerSession(sessionId, channelId, rosterEpoch = 0L)
        sessionIndex.bindConferenceId(sessionId, conferenceId)
        wireIngress = newWireIngress()
        seedQ5Material()
        assertEquals(
            WireIngressOutcome.APPLIED,
            wireIngress.onConferenceSignedFact(
                signedFactEnvelope(Profile01DirectedWireFixtures.creationSignedFactBytes),
            ),
        )
        assertEquals(
            WireIngressOutcome.APPLIED,
            wireIngress.onConferenceSignedFact(
                signedFactEnvelope(Profile01DirectedWireFixtures.membershipSignedFactBytes),
            ),
        )
    }

    @After
    fun tearDown() {
        ConferenceSessionMediaCoordinatorDelegate.factPort = null
        ConferenceSessionMediaBridge.wiring = null
        MeetingProductMediaShadow.enabled = false
    }

    @Test
    fun staleSourceAtMembershipHead_isNotQueuedAsPostBindPending() {
        assertEquals(
            WireIngressOutcome.REJECTED_PUBLISH,
            wireIngress.onConferenceSignedFact(
                signedFactEnvelope(Profile01DirectedWireFixtures.staleSourceDeclarationSignedFactBytes),
            ),
        )
        assertEquals(0, wireIngress.pendingSourceCountForTest(sessionId))
    }

    @Test
    fun retryPendingSourceAfterMembership_doesNotIncrementWireIngressFailureCount() {
        val failuresBefore =
            (wireIngress.observability.snapshot()["failureCount"] as Number).toLong()
        wireIngress.retryPendingSourceAfterMembershipForTest(sessionId)
        val failuresAfter =
            (wireIngress.observability.snapshot()["failureCount"] as Number).toLong()
        assertEquals(failuresBefore, failuresAfter)
    }

    private fun newWireIngress(): MeetingProfile01FactWireIngress =
        MeetingProfile01FactWireIngress(
            ingress = ingress,
            supplementRegistry = supplementRegistry,
            sessionIndex = sessionIndex,
            preBindRetention = preBindRetention,
            networkInterfaceName = { Slice4MulticastNetworkConstants.DEFAULT_IFACE },
            localModuleId = { Profile01Q5EmbeddedVectors.RECIPIENT_MODULE_ID },
            localEstablishmentKeyVersion = { Profile01Q5EmbeddedVectors.RECIPIENT_KEY_VERSION },
        )

    private fun seedQ5Material() {
        val decrypt =
            Profile01MediaKeyPackageDecryptSeam(Profile01Q5TestRecipientKeyEstablishmentSeam.defaultSeam())
        val decrypted =
            decrypt.decrypt(
                Profile01Q5EmbeddedVectors.wirePackage(),
                Profile01Q5EmbeddedVectors.RECIPIENT_MODULE_ID,
                Profile01Q5EmbeddedVectors.RECIPIENT_KEY_VERSION,
            )
        require(decrypted is Profile01MediaKeyPackageDecryptResult.Ready)
        supplementRegistry.put(
            decrypted.material.copy(
                conferenceId = conferenceId,
                conferenceEpoch = 7L,
                membershipVersion = 0L,
                mediaKeyEpoch = 1L,
            ),
        )
    }

    private fun signedFactEnvelope(bytes: ByteArray): SignalEnvelope =
        SignalEnvelope(
            type = SignalType.CONFERENCE_SIGNED_FACT,
            from = EndpointAddress(ModuleId("M02"), EndpointId("E01")),
            to = null,
            sessionId = sessionId,
            timestampMs = 1L,
            payload = Base64.getEncoder().encodeToString(bytes),
            nonce = "pending-source-nonce",
            signature = "pending-source-signature",
        )
}