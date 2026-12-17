package com.talkback.core.ptt

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.normalized

enum class FloorCommitResult {
    APPLIED,
    DISCARDED
}

data class FloorCommitOutcome(
    val result: FloorCommitResult,
    val discardReason: FloorCommitDiscardReason? = null
)

data class FloorGrantCompletion(
    val owner: EndpointAddress,
    val floorVersion: Long,
    val floorEpoch: Long,
    val priority: EndpointPriority,
    val requestVersion: Long? = null,
    val alreadyGranted: Boolean = false,
    val token: FloorOperationToken? = null
)

/**
 * Floor Fact Owner (ADR-0007 R31/R32). [commitGrant] is the single mutation entry for grants.
 */
class FloorOwner(
    val floor: FloorState = FloorState(),
    val tokens: FloorOperationTokenRegistry = FloorOperationTokenRegistry()
) {
    private var pendingRequest: PendingFloorRequest? = null
    private val lastDecisionByRequester = linkedMapOf<String, FloorRequestDecision>()
    private var activeGrant: FloorRequestDecision? = null

    @Synchronized
    fun beginRequest(
        sessionId: String,
        requester: EndpointAddress,
        priority: EndpointPriority,
        currentFloorEpoch: Long,
        requestVersion: Long
    ): PendingFloorRequest {
        val identity = FloorOperationIdentity(sessionId, requester.key)
        val token = tokens.create(identity, requestVersion)
        val normalizedPriority = priority.normalized()
        val pending = PendingFloorRequest(
            sessionId = sessionId,
            requester = requester,
            requestVersion = requestVersion,
            requestEpoch = currentFloorEpoch,
            priority = normalizedPriority,
            token = token
        )
        pendingRequest = pending
        return pending
    }

    @Synchronized
    fun pendingRequest(): PendingFloorRequest? = pendingRequest

    @Synchronized
    fun isCurrent(request: PendingFloorRequest): Boolean {
        val current = pendingRequest ?: return false
        return current.requestVersion == request.requestVersion && current.token === request.token
    }

    @Synchronized
    fun clearPendingRequest() {
        pendingRequest = null
    }

    @Synchronized
    fun invalidatePendingRequest() {
        pendingRequest?.let { tokens.invalidate(it.token) }
        pendingRequest = null
    }

    @Synchronized
    fun resetRequesterState(sessionId: String, requester: EndpointAddress) {
        lastDecisionByRequester.remove(requester.key)
        tokens.clearTokensOnly(FloorOperationIdentity(sessionId, requester.key))
        if (activeGrant?.requesterKey == requester.key) {
            activeGrant = null
        }
    }

    fun createRequestToken(
        sessionId: String,
        requester: EndpointAddress,
        version: Long
    ): FloorOperationToken =
        tokens.create(FloorOperationIdentity(sessionId, requester.key), version)

    fun invalidateRequestToken(identity: FloorOperationIdentity): Boolean =
        tokens.invalidate(identity)

    fun recordRequestWithdrawal(identity: FloorOperationIdentity, version: Long) {
        tokens.recordWithdrawal(identity, version)
    }

    fun isRequestWithdrawn(identity: FloorOperationIdentity, version: Long): Boolean =
        tokens.isWithdrawn(identity, version)

    @Synchronized
    fun onFloorReleased(owner: EndpointAddress) {
        if (activeGrant?.ownerKey == owner.key) {
            activeGrant = null
        }
    }

    @Synchronized
    fun arbitrateRequest(
        sessionId: String,
        requester: EndpointAddress,
        canonicalRequester: EndpointAddress,
        requestVersion: Long,
        requestEpoch: Long,
        requestedPriority: EndpointPriority,
        effectivePriority: EndpointPriority,
        requestTsMs: Long,
        arbitrator: FloorArbitrator,
        isLocalRequester: Boolean
    ): FloorArbitrationOutcome {
        val identity = FloorOperationIdentity(sessionId, requester.key)
        val wirePriority = requestedPriority.normalized()
        val grantPriority = effectivePriority.normalized()
        if (isRequestWithdrawn(identity, requestVersion)) {
            return FloorArbitrationOutcome.Dropped(FloorArbitrationDropReason.WITHDRAWN)
        }
        val last = lastDecisionByRequester[requester.key]
        if (last != null && requestVersion < last.requestVersion) {
            return FloorArbitrationOutcome.Dropped(FloorArbitrationDropReason.STALE_REQUEST)
        }
        if (last != null && requestVersion == last.requestVersion) {
            if (last.requestEpoch != requestEpoch || last.requestedPriority != wirePriority) {
                return FloorArbitrationOutcome.Dropped(FloorArbitrationDropReason.INCONSISTENT_RETRY)
            }
            return when (last.result) {
                FloorGrantResult.GRANTED, FloorGrantResult.PREEMPTED -> {
                    if (isGrantDecisionStillValid(last, canonicalRequester)) {
                        FloorArbitrationOutcome.ResendGrant(last)
                    } else {
                        FloorArbitrationOutcome.Dropped(FloorArbitrationDropReason.GRANT_NO_LONGER_VALID)
                    }
                }
                FloorGrantResult.DENIED, FloorGrantResult.STALE_VERSION -> {
                    FloorArbitrationOutcome.ResendDeny(last)
                }
            }
        }
        if (isLocalRequester && !validateLocalIntentBeforeArbitration(identity, requestVersion)) {
            return FloorArbitrationOutcome.Dropped(FloorArbitrationDropReason.NO_VALID_INTENT)
        }
        val previousOwner = floor.owner()
        val result = floor.tryGrant(
            requester = canonicalRequester,
            requestVersion = requestVersion,
            requestEpoch = requestEpoch,
            priority = grantPriority,
            requestTsMs = requestTsMs,
            arbitrator = arbitrator
        )
        if (result == FloorGrantResult.GRANTED || result == FloorGrantResult.PREEMPTED) {
            if (isRequestWithdrawn(identity, requestVersion)) {
                if (floor.owner() == canonicalRequester) {
                    floor.release(canonicalRequester)
                }
                return FloorArbitrationOutcome.Dropped(FloorArbitrationDropReason.WITHDRAWN)
            }
            val decision = newDecision(
                requester = requester,
                canonicalRequester = canonicalRequester,
                requestVersion = requestVersion,
                requestEpoch = requestEpoch,
                requestedPriority = wirePriority,
                effectivePriority = grantPriority,
                result = result
            )
            rememberDecision(decision)
            return FloorArbitrationOutcome.FreshGrant(decision, result, previousOwner)
        }
        val decision = newDecision(
            requester = requester,
            canonicalRequester = canonicalRequester,
            requestVersion = requestVersion,
            requestEpoch = requestEpoch,
            requestedPriority = wirePriority,
            effectivePriority = grantPriority,
            result = result,
            ownerKeyOverride = floor.owner()?.key
        )
        rememberDecision(decision)
        return FloorArbitrationOutcome.FreshDeny(decision)
    }

    fun commitGrant(
        completion: FloorGrantCompletion,
        requesterIntent: FloorOperationIdentity? = null
    ): FloorCommitOutcome {
        if (requesterIntent != null) {
            validateRequesterIntent(requesterIntent, completion)?.let { reason ->
                return FloorCommitOutcome(FloorCommitResult.DISCARDED, reason)
            }
        }
        if (!completion.alreadyGranted) {
            when (
                floor.applyGrant(
                    completion.owner,
                    completion.floorVersion,
                    completion.floorEpoch,
                    completion.priority
                )
            ) {
                GrantApplyResult.STALE ->
                    return FloorCommitOutcome(FloorCommitResult.DISCARDED, FloorCommitDiscardReason.STALE_GRANT)
                GrantApplyResult.CONFLICT ->
                    return FloorCommitOutcome(FloorCommitResult.DISCARDED, FloorCommitDiscardReason.GRANT_CONFLICT)
                GrantApplyResult.APPLIED, GrantApplyResult.ALREADY_CURRENT -> Unit
            }
        }
        if (requesterIntent != null) {
            tokens.lookup(requesterIntent)?.let { tokens.complete(it) }
            clearPendingRequestIfMatched(completion.requestVersion)
        }
        return FloorCommitOutcome(FloorCommitResult.APPLIED)
    }

    private fun validateRequesterIntent(
        identity: FloorOperationIdentity,
        completion: FloorGrantCompletion
    ): FloorCommitDiscardReason? {
        val token = tokens.lookup(identity) ?: return FloorCommitDiscardReason.NO_TOKEN
        if (token.validity != OperationTokenValidity.VALID) {
            return FloorCommitDiscardReason.TOKEN_INVALID
        }
        val grantRequestVersion = completion.requestVersion
        if (grantRequestVersion != null) {
            if (grantRequestVersion != token.version) {
                return FloorCommitDiscardReason.VERSION_MISMATCH
            }
        } else {
            val pending = pendingRequest
            if (pending != null && pending.requestVersion != token.version) {
                return FloorCommitDiscardReason.VERSION_MISMATCH
            }
        }
        return null
    }

    @Synchronized
    private fun validateLocalIntentBeforeArbitration(
        identity: FloorOperationIdentity,
        requestVersion: Long
    ): Boolean {
        val pending = pendingRequest ?: return false
        if (pending.requestVersion != requestVersion) return false
        val token = tokens.validTokenFor(identity) ?: return false
        if (token.version != requestVersion) return false
        return !isRequestWithdrawn(identity, requestVersion)
    }

    @Synchronized
    private fun isGrantDecisionStillValid(
        decision: FloorRequestDecision,
        canonicalRequester: EndpointAddress
    ): Boolean {
        val owner = floor.owner() ?: return false
        if (owner != canonicalRequester) return false
        return floor.version() == decision.floorVersion && floor.epoch() == decision.floorEpoch
    }

    @Synchronized
    private fun newDecision(
        requester: EndpointAddress,
        canonicalRequester: EndpointAddress,
        requestVersion: Long,
        requestEpoch: Long,
        requestedPriority: EndpointPriority,
        effectivePriority: EndpointPriority,
        result: FloorGrantResult,
        ownerKeyOverride: String? = null
    ): FloorRequestDecision {
        val ownerKey = ownerKeyOverride ?: canonicalRequester.key
        return FloorRequestDecision(
            requesterKey = requester.key,
            requestVersion = requestVersion,
            requestEpoch = requestEpoch,
            result = result,
            floorVersion = floor.version(),
            floorEpoch = floor.epoch(),
            requestedPriority = requestedPriority,
            effectivePriority = effectivePriority,
            ownerKey = ownerKey,
            canonicalOwner = if (result == FloorGrantResult.GRANTED || result == FloorGrantResult.PREEMPTED) {
                canonicalRequester
            } else {
                null
            }
        )
    }

    @Synchronized
    private fun rememberDecision(decision: FloorRequestDecision) {
        lastDecisionByRequester[decision.requesterKey] = decision
        if (decision.result == FloorGrantResult.GRANTED || decision.result == FloorGrantResult.PREEMPTED) {
            activeGrant = decision
        }
    }

    @Synchronized
    private fun clearPendingRequestIfMatched(requestVersion: Long?) {
        val pending = pendingRequest ?: return
        if (requestVersion == null || pending.requestVersion == requestVersion) {
            pendingRequest = null
        }
    }
}