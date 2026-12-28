package com.talkback.core.ptt

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.normalized

data class FloorArbitrationRollbackSnapshot(
    val floor: FloorSnapshot,
    val ownerPriority: EndpointPriority,
    val activeGrant: FloorRequestDecision?,
    val decisionIdentity: FloorOperationIdentity? = null,
    val previousDecision: FloorRequestDecision? = null,
)

enum class FloorCommitResult {
    APPLIED,
    DISCARDED
}

enum class InboundPreemptedAction {
    IGNORE,
    LOSE_HOLDER,
    REVOKE_PENDING,
    EMIT_NOTICE_ONLY,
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
    val admissionId: String? = null,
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
    private val lastDecisionByIdentity = linkedMapOf<FloorOperationIdentity, FloorRequestDecision>()
    private var activeGrant: FloorRequestDecision? = null

    @Synchronized
    fun beginRequest(
        sessionId: String,
        requester: EndpointAddress,
        priority: EndpointPriority,
        currentFloorEpoch: Long,
        requestVersion: Long,
        admissionId: String? = null,
    ): PendingFloorRequest {
        val identity = FloorOperationIdentity(sessionId, requester.key, admissionId)
        val token = tokens.create(identity, requestVersion)
        val normalizedPriority = priority.normalized()
        val pending = PendingFloorRequest(
            sessionId = sessionId,
            requester = requester,
            requestVersion = requestVersion,
            requestEpoch = currentFloorEpoch,
            priority = normalizedPriority,
            token = token,
            admissionId = admissionId,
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
        val keys = lastDecisionByIdentity.keys.filter {
            it.sessionId == sessionId && it.requesterKey == requester.key
        }
        keys.forEach { key ->
            lastDecisionByIdentity.remove(key)
            tokens.clearTokensOnly(key)
        }
        if (activeGrant?.requesterKey == requester.key) {
            activeGrant = null
        }
    }

    /** Floor authority handover: requests and grants decided under the previous authority are void. */
    @Synchronized
    fun resetForAuthorityHandover() {
        tokens.invalidateAll()
        pendingRequest = null
        lastDecisionByIdentity.clear()
        activeGrant = null
    }

    fun createRequestToken(
        sessionId: String,
        requester: EndpointAddress,
        version: Long,
        admissionId: String? = null,
    ): FloorOperationToken =
        tokens.create(FloorOperationIdentity(sessionId, requester.key, admissionId), version)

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
        isLocalRequester: Boolean,
        admissionId: String? = null,
    ): FloorArbitrationOutcome {
        val identity = FloorOperationIdentity(sessionId, requester.key, admissionId)
        val wirePriority = requestedPriority.normalized()
        val grantPriority = effectivePriority.normalized()
        if (isRequestWithdrawn(identity, requestVersion)) {
            return FloorArbitrationOutcome.Dropped(FloorArbitrationDropReason.WITHDRAWN)
        }
        val last = lastDecisionByIdentity[identity]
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
        val rollbackSnapshot = captureArbitrationRollbackSnapshot(identity)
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
                rollbackArbitration(rollbackSnapshot)
                return FloorArbitrationOutcome.Dropped(FloorArbitrationDropReason.WITHDRAWN)
            }
            val preemptedGrant =
                if (result == FloorGrantResult.PREEMPTED && previousOwner != null) {
                    activeGrant?.takeIf { it.ownerKey == previousOwner.key }
                } else {
                    null
                }
            val decision = newDecision(
                requester = requester,
                canonicalRequester = canonicalRequester,
                requestVersion = requestVersion,
                requestEpoch = requestEpoch,
                admissionId = admissionId,
                requestedPriority = wirePriority,
                effectivePriority = grantPriority,
                result = result
            )
            rememberDecision(sessionId, decision)
            return FloorArbitrationOutcome.FreshGrant(decision, result, previousOwner, preemptedGrant)
        }
        val decision = newDecision(
            requester = requester,
            canonicalRequester = canonicalRequester,
            requestVersion = requestVersion,
            requestEpoch = requestEpoch,
            admissionId = admissionId,
            requestedPriority = wirePriority,
            effectivePriority = grantPriority,
            result = result,
            ownerKeyOverride = floor.owner()?.key
        )
        rememberDecision(sessionId, decision)
        return FloorArbitrationOutcome.FreshDeny(decision)
    }

    @Synchronized
    fun captureArbitrationRollbackSnapshot(
        identity: FloorOperationIdentity? = null,
    ): FloorArbitrationRollbackSnapshot =
        FloorArbitrationRollbackSnapshot(
            floor = floor.snapshot(),
            ownerPriority = floor.ownerPriority(),
            activeGrant = activeGrant,
            decisionIdentity = identity,
            previousDecision = identity?.let { lastDecisionByIdentity[it] },
        )

    @Synchronized
    fun rollbackArbitration(snapshot: FloorArbitrationRollbackSnapshot) {
        floor.restore(snapshot.floor, snapshot.ownerPriority)
        activeGrant = snapshot.activeGrant
        val identity = snapshot.decisionIdentity ?: return
        val previous = snapshot.previousDecision
        if (previous == null) {
            lastDecisionByIdentity.remove(identity)
        } else {
            lastDecisionByIdentity[identity] = previous
        }
    }

    @Synchronized
    fun matchesActiveGrant(identity: FloorOperationIdentity, requestVersion: Long): Boolean {
        val grant = activeGrant ?: return false
        if (grant.requesterKey != identity.requesterKey) return false
        if (grant.requestVersion != requestVersion) return false
        if (grant.admissionId != identity.admissionId) return false
        return true
    }

    @Synchronized
    fun shouldReleaseFloorForCancel(
        identity: FloorOperationIdentity,
        requestVersion: Long,
        requester: EndpointAddress,
    ): Boolean {
        if (!matchesActiveGrant(identity, requestVersion)) return false
        return floor.owner()?.key == requester.key
    }

    @Synchronized
    fun prepareLocalFloorRelease(owner: EndpointAddress): FloorReleaseBroadcast? {
        if (floor.owner()?.key != owner.key) return null
        val grant = activeGrant
        val admissionId = grant?.admissionId
        val requesterKey = grant?.requesterKey ?: owner.key
        if (!floor.release(owner)) return null
        if (activeGrant?.ownerKey == owner.key) {
            activeGrant = null
        }
        return FloorReleaseBroadcast(
            ownerKey = owner.key,
            requesterKey = requesterKey,
            admissionId = admissionId,
            floorVersionAfterRelease = floor.version(),
            floorEpochAfterRelease = floor.epoch(),
        )
    }

    @Synchronized
    fun applyInboundDeny(identity: FloorOperationIdentity, requestVersion: Long?): Boolean {
        if (!shouldApplyInboundDeny(identity, requestVersion)) return false
        invalidatePendingRequest()
        return true
    }

    @Synchronized
    fun shouldApplyInboundDeny(identity: FloorOperationIdentity, requestVersion: Long?): Boolean {
        if (requestVersion == null) return false
        val pending = pendingRequest ?: return false
        if (pending.admissionId != identity.admissionId) return false
        if (pending.requestVersion != requestVersion) return false
        return pending.token.identity == identity
    }

    @Synchronized
    fun inboundPreemptedAction(
        identity: FloorOperationIdentity,
        requestVersion: Long?,
        targetRequesterKey: String,
    ): InboundPreemptedAction {
        if (identity.admissionId.isNullOrBlank() || requestVersion == null) {
            return InboundPreemptedAction.IGNORE
        }
        fun matchesGrant(decision: FloorRequestDecision): Boolean {
            if (decision.requesterKey != targetRequesterKey) return false
            if (decision.admissionId != identity.admissionId) return false
            if (decision.requestVersion != requestVersion) return false
            return true
        }
        val pending = pendingRequest
        if (pending != null) {
            if (pending.requestVersion > requestVersion) {
                return InboundPreemptedAction.IGNORE
            }
            if (pending.requestVersion == requestVersion &&
                pending.admissionId == identity.admissionId &&
                pending.token.identity == identity
            ) {
                return InboundPreemptedAction.REVOKE_PENDING
            }
        }
        val grant = activeGrant
        if (grant != null && matchesGrant(grant) && floor.owner()?.key == targetRequesterKey) {
            return InboundPreemptedAction.LOSE_HOLDER
        }
        if (grant != null && grant.requesterKey != targetRequesterKey) {
            val cached = lastDecisionByIdentity[identity]
            if (cached != null && matchesGrant(cached)) {
                return InboundPreemptedAction.EMIT_NOTICE_ONLY
            }
        }
        return InboundPreemptedAction.IGNORE
    }

    @Synchronized
    fun revokePendingRequestForPreempt(
        identity: FloorOperationIdentity,
        requestVersion: Long,
    ): Boolean {
        val pending = pendingRequest ?: return false
        if (pending.requestVersion != requestVersion) return false
        if (pending.admissionId != identity.admissionId) return false
        if (pending.token.identity != identity) return false
        tokens.invalidate(pending.token)
        pendingRequest = null
        return true
    }

    @Synchronized
    fun shouldApplyInboundRelease(
        identity: FloorOperationIdentity,
        holderKey: String,
        signalFromKey: String,
        authorityProxyRelease: Boolean,
        floorVersion: Long,
        floorEpoch: Long,
    ): Boolean {
        val currentOwner = floor.owner() ?: return false
        if (currentOwner.key != holderKey) return false
        if (!authorityProxyRelease && signalFromKey != holderKey) return false
        if (authorityProxyRelease && signalFromKey == holderKey) return false
        val grant = activeGrant
        if (grant != null) {
            if (grant.ownerKey != holderKey) return false
            if (grant.admissionId != null) {
                if (identity.admissionId == null || grant.admissionId != identity.admissionId) {
                    return false
                }
            }
        }
        return floorVersion == floor.version() + 1L && floorEpoch == floor.epoch() + 1L
    }

    fun commitGrant(
        sessionId: String,
        completion: FloorGrantCompletion,
        requesterIntent: FloorOperationIdentity? = null,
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
        if (!completion.alreadyGranted) {
            recordGrantCompletion(sessionId, completion)
        }
        return FloorCommitOutcome(FloorCommitResult.APPLIED)
    }

    @Synchronized
    private fun recordGrantCompletion(sessionId: String, completion: FloorGrantCompletion) {
        val requestVersion = completion.requestVersion ?: return
        val decision =
            FloorRequestDecision(
                requesterKey = completion.owner.key,
                requestVersion = requestVersion,
                requestEpoch = completion.floorEpoch,
                admissionId = completion.admissionId,
                result = FloorGrantResult.GRANTED,
                floorVersion = completion.floorVersion,
                floorEpoch = completion.floorEpoch,
                requestedPriority = completion.priority,
                effectivePriority = completion.priority,
                ownerKey = completion.owner.key,
                canonicalOwner = completion.owner,
            )
        rememberDecision(sessionId, decision)
    }

    private fun validateRequesterIntent(
        identity: FloorOperationIdentity,
        completion: FloorGrantCompletion
    ): FloorCommitDiscardReason? {
        val token = tokens.lookup(identity) ?: return FloorCommitDiscardReason.NO_TOKEN
        if (token.validity != OperationTokenValidity.VALID) {
            return FloorCommitDiscardReason.TOKEN_INVALID
        }
        if (completion.admissionId != null && completion.admissionId != identity.admissionId) {
            return FloorCommitDiscardReason.ADMISSION_MISMATCH
        }
        val grantRequestVersion = completion.requestVersion
            ?: return FloorCommitDiscardReason.VERSION_MISMATCH
        if (grantRequestVersion != token.version) {
            return FloorCommitDiscardReason.VERSION_MISMATCH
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
        admissionId: String?,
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
            admissionId = admissionId,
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
    private fun rememberDecision(sessionId: String, decision: FloorRequestDecision) {
        val identity =
            FloorOperationIdentity(
                sessionId = sessionId,
                requesterKey = decision.requesterKey,
                admissionId = decision.admissionId,
            )
        lastDecisionByIdentity[identity] = decision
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