package com.talkback.core.ptt

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.ModuleId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorOwnerArbitrationTest {

    private val sessionId = "sess-group-1"
    private val m01 = EndpointAddress(ModuleId("M01"), EndpointId("E01"))
    private val m02 = EndpointAddress(ModuleId("M02"), EndpointId("E01"))
    private val arbitrator = FloorArbitrator()

    @Test
    fun beginRequest_doesNotBumpFloorVersion() {
        val owner = FloorOwner()
        assertEquals(0L, owner.floor.version())
        owner.beginRequest(sessionId, m01, EndpointPriority.NORMAL, currentFloorEpoch = 0L, requestVersion = 1L)
        assertEquals(0L, owner.floor.version())
    }

    @Test
    fun beginRequest_incrementsLocalRequestVersionOnly() {
        val owner = FloorOwner()
        val first = owner.beginRequest(sessionId, m01, EndpointPriority.NORMAL, 0L, requestVersion = 1L)
        val second = owner.beginRequest(sessionId, m01, EndpointPriority.NORMAL, 0L, requestVersion = 2L)
        assertEquals(1L, first.requestVersion)
        assertEquals(2L, second.requestVersion)
        assertEquals(2L, owner.pendingRequest()?.requestVersion)
    }

    @Test
    fun duplicateRequest_doesNotIncreaseFloorVersion() {
        val owner = FloorOwner()
        val versionBefore = owner.floor.version()
        repeat(3) { attempt ->
            val outcome = owner.arbitrateRequest(
                sessionId = sessionId,
                requester = m02,
                canonicalRequester = m02,
                requestVersion = 5L,
                requestEpoch = 0L,
                requestedPriority = EndpointPriority.NORMAL,
                effectivePriority = EndpointPriority.NORMAL,
                requestTsMs = 100L + attempt,
                arbitrator = arbitrator,
                isLocalRequester = false
            )
            if (attempt == 0) {
                assertTrue(outcome is FloorArbitrationOutcome.FreshGrant)
            } else {
                assertTrue(outcome is FloorArbitrationOutcome.ResendGrant)
            }
        }
        assertEquals(versionBefore + 1, owner.floor.version())
    }

    @Test
    fun commitGrant_matchesRequestVersionNotFloorVersion() {
        val owner = FloorOwner()
        owner.beginRequest(sessionId, m02, EndpointPriority.NORMAL, 0L, requestVersion = 1L)
        val identity = FloorOperationIdentity(sessionId, m02.key)
        val tokenVersion = owner.tokens.validTokenFor(identity)!!.version
        val outcome = owner.commitGrant(
            "sess",
            FloorGrantCompletion(
                owner = m02,
                floorVersion = 8L,
                floorEpoch = 0L,
                priority = EndpointPriority.NORMAL,
                requestVersion = tokenVersion
            ),
            requesterIntent = identity
        )
        assertEquals(FloorCommitResult.APPLIED, outcome.result)
        assertEquals(8L, owner.floor.version())
    }

    @Test
    fun commitGrant_discardsStaleGrantRequestVersion() {
        val owner = FloorOwner()
        owner.beginRequest(sessionId, m02, EndpointPriority.NORMAL, 0L, requestVersion = 1L)
        owner.beginRequest(sessionId, m02, EndpointPriority.NORMAL, 0L, requestVersion = 2L)
        val identity = FloorOperationIdentity(sessionId, m02.key)
        val outcome = owner.commitGrant(
            "sess",
            FloorGrantCompletion(
                owner = m02,
                floorVersion = 8L,
                floorEpoch = 0L,
                priority = EndpointPriority.NORMAL,
                requestVersion = 1L
            ),
            requesterIntent = identity
        )
        assertEquals(FloorCommitResult.DISCARDED, outcome.result)
        assertEquals(FloorCommitDiscardReason.VERSION_MISMATCH, outcome.discardReason)
    }
}