package com.talkback.core.ptt

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointPriority

data class PendingFloorRequest(
    val sessionId: String,
    val requester: EndpointAddress,
    val requestVersion: Long,
    val requestEpoch: Long,
    val priority: EndpointPriority,
    val token: FloorOperationToken,
    val admissionId: String? = null,
)

data class FloorRequestDecision(
    val requesterKey: String,
    val requestVersion: Long,
    val requestEpoch: Long,
    val admissionId: String? = null,
    val result: FloorGrantResult,
    val floorVersion: Long,
    val floorEpoch: Long,
    /** Priority carried on the original REQUEST (retry consistency). */
    val requestedPriority: EndpointPriority,
    /** Priority used for the first arbitration (HELLO-registered effective). */
    val effectivePriority: EndpointPriority,
    val ownerKey: String?,
    val canonicalOwner: EndpointAddress?
)

enum class FloorArbitrationDropReason {
    WITHDRAWN,
    STALE_REQUEST,
    INCONSISTENT_RETRY,
    NO_VALID_INTENT,
    GRANT_NO_LONGER_VALID
}

sealed class FloorArbitrationOutcome {
    data class Dropped(val reason: FloorArbitrationDropReason) : FloorArbitrationOutcome()

    data class FreshGrant(
        val decision: FloorRequestDecision,
        val grantResult: FloorGrantResult,
        val previousOwner: EndpointAddress?,
        val preemptedGrant: FloorRequestDecision? = null,
    ) : FloorArbitrationOutcome()

    data class ResendGrant(val decision: FloorRequestDecision) : FloorArbitrationOutcome()

    data class FreshDeny(val decision: FloorRequestDecision) : FloorArbitrationOutcome()

    data class ResendDeny(val decision: FloorRequestDecision) : FloorArbitrationOutcome()
}