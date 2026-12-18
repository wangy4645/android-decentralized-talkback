package com.talkback.core.ptt

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.ModuleId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorOwnerGrantCommitTest {

    private val m03 = EndpointAddress(ModuleId("M03"), EndpointId("E01"))
    private val identity = FloorOperationIdentity("room", m03.key)
    private val arbitrator = FloorArbitrator()

    @Test
    fun commitGrant_staleEpoch_doesNotConsumeToken() {
        val owner = FloorOwner()
        owner.floor.applySnapshot(null, 2L, 1L)
        owner.beginRequest("room", m03, EndpointPriority.NORMAL, currentFloorEpoch = 1L, requestVersion = 1L)
        val outcome = owner.commitGrant(
            "sess",
            FloorGrantCompletion(
                owner = m03,
                floorVersion = 1L,
                floorEpoch = 0L,
                priority = EndpointPriority.NORMAL,
                requestVersion = 1L
            ),
            requesterIntent = identity
        )
        assertEquals(FloorCommitResult.DISCARDED, outcome.result)
        assertEquals(FloorCommitDiscardReason.STALE_GRANT, outcome.discardReason)
        val token = owner.tokens.lookup(identity)
        assertNotNull(token)
        assertEquals(OperationTokenValidity.VALID, token!!.validity)
        assertNotNull(owner.pendingRequest())
    }

    @Test
    fun commitGrant_alreadyCurrent_completesTokenAndClearsPending() {
        val owner = FloorOwner()
        owner.floor.applySnapshot(m03, 2L, 1L, EndpointPriority.NORMAL)
        owner.beginRequest("room", m03, EndpointPriority.NORMAL, currentFloorEpoch = 1L, requestVersion = 1L)
        val outcome = owner.commitGrant(
            "sess",
            FloorGrantCompletion(
                owner = m03,
                floorVersion = 2L,
                floorEpoch = 1L,
                priority = EndpointPriority.NORMAL,
                requestVersion = 1L
            ),
            requesterIntent = identity
        )
        assertEquals(FloorCommitResult.APPLIED, outcome.result)
        assertEquals(OperationTokenValidity.COMPLETED, owner.tokens.lookup(identity)?.validity)
        assertNull(owner.pendingRequest())
    }

    @Test
    fun arbitrateRequest_resendGrant_afterEffectivePriorityRegistryChanges() {
        val owner = FloorOwner()
        fun send(effective: EndpointPriority): FloorArbitrationOutcome =
            owner.arbitrateRequest(
                sessionId = "room",
                requester = m03,
                canonicalRequester = m03,
                requestVersion = 1L,
                requestEpoch = 0L,
                requestedPriority = EndpointPriority.NORMAL,
                effectivePriority = effective,
                requestTsMs = 1L,
                arbitrator = arbitrator,
                isLocalRequester = false
            )
        assertTrue(send(EndpointPriority.NORMAL) is FloorArbitrationOutcome.FreshGrant)
        assertTrue(send(EndpointPriority.DISPATCH) is FloorArbitrationOutcome.ResendGrant)
    }

    @Test
    fun resetRequesterState_preservesWithdrawalWatermark() {
        val owner = FloorOwner()
        val identity = FloorOperationIdentity("room", m03.key)
        owner.createRequestToken("room", m03, version = 1L)
        owner.recordRequestWithdrawal(identity, version = 1L)
        owner.resetRequesterState("room", m03)
        assertTrue(owner.isRequestWithdrawn(identity, version = 1L))
    }

    @Test
    fun resetRequesterState_allowsFreshRequestAfterRejoinCollision() {
        val owner = FloorOwner()
        val first = owner.arbitrateRequest(
            sessionId = "room",
            requester = m03,
            canonicalRequester = m03,
            requestVersion = 1L,
            requestEpoch = 0L,
            requestedPriority = EndpointPriority.NORMAL,
            effectivePriority = EndpointPriority.NORMAL,
            requestTsMs = 1L,
            arbitrator = arbitrator,
            isLocalRequester = false
        )
        assertTrue(first is FloorArbitrationOutcome.FreshGrant)
        owner.floor.release(m03)
        owner.resetRequesterState("room", m03)
        val retry = owner.arbitrateRequest(
            sessionId = "room",
            requester = m03,
            canonicalRequester = m03,
            requestVersion = 1L,
            requestEpoch = 1L,
            requestedPriority = EndpointPriority.NORMAL,
            effectivePriority = EndpointPriority.NORMAL,
            requestTsMs = 2L,
            arbitrator = arbitrator,
            isLocalRequester = false
        )
        assertTrue(retry is FloorArbitrationOutcome.FreshGrant)
    }
}