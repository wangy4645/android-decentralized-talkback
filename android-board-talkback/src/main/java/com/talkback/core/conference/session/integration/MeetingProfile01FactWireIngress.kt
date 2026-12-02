package com.talkback.core.conference.session.integration

import com.talkback.core.conference.session.ConferenceSessionMediaBridge
import com.talkback.core.conference.session.ConferenceSessionMediaCoordinatorDelegate
import com.talkback.core.conference.session.ControlFactPublishOutcome
import com.talkback.core.conference.session.profile01.Profile01ConferenceMediaFactIngress
import com.talkback.core.conference.session.profile01.Profile01MembershipGeneration
import com.talkback.core.conference.session.profile01.Profile01MembershipIngressResult
import com.talkback.core.conference.session.profile01.Profile01SessionMediaSupplement
import com.talkback.core.conference.session.profile01.Profile01SessionMediaSupplementRegistry
import com.talkback.core.conference.session.profile01.Profile01SignedFactDecodeResult
import com.talkback.core.conference.session.profile01.wire.Profile01WireCborDecoder
import com.talkback.core.conference.session.profile01.wire.Profile01WireConstants
import com.talkback.core.conference.session.profile01.wire.toHexLower
import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Meeting control-plane wire → [Profile01ConferenceMediaFactIngress].
 *
 * No convergence / authority / lifecycle policy — decode, verify, publish only.
 * Failures are shadow-scoped; never propagate to ADR-0056 Meeting path.
 */
class MeetingProfile01FactWireIngress(
    private val ingress: Profile01ConferenceMediaFactIngress,
    private val supplementRegistry: Profile01SessionMediaSupplementRegistry,
    private val sessionIndex: MeetingProfile01ConferenceSessionIndex,
    private val preBindRetention: MeetingProfile01PreBindFactRetention,
    private val incompleteApplyContinuation: MeetingProfile01IncompleteApplyContinuation =
        MeetingProfile01IncompleteApplyContinuation(),
    private val networkInterfaceName: () -> String,
    private val localModuleId: () -> String,
    private val localEstablishmentKeyVersion: () -> Long,
    private val memberBindingMaterializer: Profile01ShadowMemberBindingMaterializer? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val scheduleDelayed: (delayMs: Long, block: () -> Unit) -> Unit = { _, block -> block() },
) {
    val observability: MeetingProfile01FactWireObservability = MeetingProfile01FactWireObservability()

    var peerMembershipWiringReplay: Profile01PeerMembershipWiringReplay? = null

    /** Invoked after remote SOURCE_DECLARATION is wire-applied (peer post-bind consumption eligible). */
    var onPeerSourceDeclarationWireApplied: ((sessionId: String, remoteModuleId: String) -> Unit)? = null

    /** P13 — retained SOURCE drained and binding replay finished at converged mediaKeyEpoch. */
    var onPeerMediaKeyEpochSourceDrainComplete: ((sessionId: String) -> Unit)? = null

    /** P04 — peer membership replay deferred for supplement; host may republish MEDIA_KEY_PACKAGE. */
    var onPeerMembershipReplayDeferredNoSupplement:
        ((sessionId: String, conferenceId: String, mediaKeyEpoch: Long) -> Unit)? = null

    private val pendingMediaKeyAwaitingHead =
        ConcurrentHashMap<String, MutableList<PendingMediaKeyPackage>>()
    private val mediaKeyPendingRetryInFlight = ConcurrentHashMap.newKeySet<String>()
    private val mediaKeyPendingRetryFollowUp = ConcurrentHashMap.newKeySet<String>()
    private val membershipHeadFastRecoveryInFlight = ConcurrentHashMap.newKeySet<String>()
    private val pendingMembershipAwaitingCreation =
        ConcurrentHashMap<String, MutableList<ByteArray>>()
    private val pendingMembershipAwaitingCreationDigests =
        ConcurrentHashMap<String, MutableSet<String>>()
    private val pendingSourceAwaitingMembershipHead =
        ConcurrentHashMap<String, MutableList<PendingSourceDeclaration>>()

    companion object {
        private const val MAX_MEMBERSHIP_HEAD_FAST_RECOVERY_ATTEMPTS = 40
        private const val MEMBERSHIP_HEAD_FAST_RECOVERY_DELAY_MS = 25L
        private const val MAX_PENDING_MEMBERSHIP_AWAITING_CREATION = 16
        private const val MAX_PENDING_MEDIA_KEY_AWAITING_HEAD = 8
        private const val PENDING_MEDIA_KEY_TTL_MS = 60_000L
        private const val MAX_PENDING_SOURCE_AWAITING_HEAD = 16
        private const val PENDING_SOURCE_TTL_MS = 60_000L
        private val MEMBERSHIP_AWAIT_CREATION_REASONS =
            setOf("CREATION_NOT_CONVERGED", "PREDECESSOR_NOT_CURRENT_HEAD")
        private val RECOVERABLE_SOURCE_RETAIN_REASONS =
            setOf("MEMBERSHIP_NOT_CONVERGED", "STALE_MEMBER_CONTEXT")
    }

    private data class PendingMediaKeyPackage(
        val signedBytes: ByteArray,
        val factDigestHex: String,
        val conferenceIdHex: String,
        val retainedAtMs: Long,
    )

    private data class PendingSourceDeclaration(
        val signedBytes: ByteArray,
        val factDigestHex: String,
        val peerModuleId: String,
        val mediaKeyEpoch: Long,
        val membershipVersion: Long,
        val retainedAtMs: Long,
    )

    private enum class RetainPendingSourceOutcome {
        RETAINED,
        DEDUPED,
        REJECTED_BOUNDS,
        EXPIRED,
        NOT_RECOVERABLE,
    }

    fun observeSignedFactIdentity(signal: SignalEnvelope): String {
        val observed = readObserveIdentity(signal)
        return com.talkback.core.util.CoordinatorTaskAttribution.shadowSignedFactIdentity(
            sessionId = signal.sessionId,
            peerModuleId = signal.from.moduleId.value,
            factType = observed?.factType,
            factDigestHex = observed?.factDigestHex,
            conferenceEpoch = observed?.conferenceEpoch,
            membershipVersion = observed?.membershipVersion,
            mediaKeyEpoch = observed?.mediaKeyEpoch,
            headDigestHex = observed?.headDigestHex,
        )
    }

    fun sourceDeclarationObligationKey(
        signal: SignalEnvelope,
    ): SourceDeclarationSameObligationCoalescer.Key? =
        SourceDeclarationSameObligationCoalescer.keyOrNull(
            sessionId = signal.sessionId,
            peerModuleId = signal.from.moduleId.value,
            observed = readObserveIdentity(signal),
        )

    private fun readObserveIdentity(
        signal: SignalEnvelope,
    ): Profile01WireCborDecoder.ObserveIdentity? =
        runCatching {
            decodeSignedFactPayload(signal.payload)?.let { bytes ->
                Profile01WireCborDecoder.readObserveIdentity(bytes)
            }
        }.getOrNull()

    fun onConferenceSignedFact(signal: SignalEnvelope): WireIngressOutcome {
        return com.talkback.core.util.CoordinatorTaskAttribution.scoped(
            com.talkback.core.util.CoordinatorTaskAttribution.Kind.SHADOW,
            observeSignedFactIdentity(signal),
        ) {
            onConferenceSignedFactWork(signal)
        }
    }

    private fun onConferenceSignedFactWork(signal: SignalEnvelope): WireIngressOutcome {
        if (!MeetingProductMediaShadow.enabled) return WireIngressOutcome.SHADOW_DISABLED
        val sessionBinding = sessionIndex.bindingForSession(signal.sessionId)
        if (sessionBinding == null) {
            return handlePreBindSignedFact(signal)
        }
        return applySignedFact(signal, sessionBinding)
    }

    /**
     * Drain retained CREATION facts after Meeting session bridge bind.
     * Detach/consume before re-ingress.
     */
    fun drainRetainedAfterSessionBind(
        sessionId: String,
        onlyFactTypes: Set<Int>? = PRE_BIND_DRAIN_SESSION_BIND_FACT_TYPES,
    ): SessionBindDrainOutcome {
        if (!AcceptBindDrainAttribution.inAcceptBindDrain()) {
            return drainRetainedAfterSessionBindWork(sessionId, onlyFactTypes)
        }
        AcceptBindDrainAttribution.markTopDrainStarting()
        return AcceptBindDrainAttribution.span(
            stage = "DRAIN_PASS",
            detail = "factTypes=${AcceptBindDrainAttribution.formatFactTypes(onlyFactTypes)}",
            obligation = AcceptBindDrainAttribution.Obligation.RETENTION,
        ) {
            drainRetainedAfterSessionBindWork(sessionId, onlyFactTypes)
        }
    }

    private fun drainRetainedAfterSessionBindWork(
        sessionId: String,
        onlyFactTypes: Set<Int>?,
    ): SessionBindDrainOutcome {
        val conferenceIdHex =
            AcceptBindDrainAttribution.ifActive(
                stage = "RESOLVE_CONFERENCE_ID",
                obligation = AcceptBindDrainAttribution.Obligation.STATE_COMMIT,
            ) {
                runCatching { sessionIndex.ensureConferenceIdHex(sessionId) }.getOrNull()
            } ?: return SessionBindDrainOutcome(0, 0, 0)
        val batch =
            AcceptBindDrainAttribution.ifActive(
                stage = "DETACH_BATCH",
                detail = "conferenceId=$conferenceIdHex",
                obligation = AcceptBindDrainAttribution.Obligation.RETENTION,
            ) {
                preBindRetention.detachForDrain(conferenceIdHex, onlyFactTypes)
            } ?: preBindRetention.detachForDrain(conferenceIdHex, onlyFactTypes)
        preBindRetention.observability.logBindDrain(sessionId, conferenceIdHex, batch.size)
        val sessionBinding = sessionIndex.bindingForSession(sessionId)
        var applied = 0
        var rejected = 0
        var fenced = 0
        for ((index, detached) in batch.withIndex()) {
            if (detached.signal.sessionId != sessionId) {
                fenced++
                preBindRetention.observability.logSessionDiscard(
                    sessionId = sessionId,
                    conferenceIdHex = detached.conferenceIdHex,
                    reason = DiscardReason.WRONG_SESSION,
                )
                continue
            }
            if (detached.conferenceIdHex != conferenceIdHex) {
                fenced++
                preBindRetention.observability.logSessionDiscard(
                    sessionId = sessionId,
                    conferenceIdHex = detached.conferenceIdHex,
                    reason = DiscardReason.WRONG_CONFERENCE,
                )
                continue
            }
            if (sessionBinding == null) {
                rejected++
                continue
            }
            val observed =
                decodeSignedFactPayload(detached.signal.payload)?.let { bytes ->
                    Profile01WireCborDecoder.readObserveIdentity(bytes)
                }
            val itemKey =
                if (observed != null) {
                    AcceptBindDrainAttribution.itemKey(
                        factType = observed.factType,
                        factDigestHex = observed.factDigestHex,
                        peerModuleId = detached.signal.from.moduleId.value,
                        membershipVersion = observed.membershipVersion,
                        mediaKeyEpoch = observed.mediaKeyEpoch,
                    )
                } else {
                    "idx=$index peer=${detached.signal.from.moduleId.value} decode=failed"
                }
            AcceptBindDrainAttribution.noteItemKey(itemKey)
            val outcome =
                if (AcceptBindDrainAttribution.inAcceptBindDrain()) {
                    AcceptBindDrainAttribution.span(
                        stage = "ITEM_APPLY",
                        detail = "idx=$index key=$itemKey",
                        obligation = AcceptBindDrainAttribution.Obligation.STATE_COMMIT,
                    ) {
                        applySignedFact(detached.signal, sessionBinding)
                    }
                } else {
                    onConferenceSignedFact(detached.signal)
                }
            when (outcome) {
                WireIngressOutcome.APPLIED -> applied++
                else -> rejected++
            }
        }
        return SessionBindDrainOutcome(applied = applied, rejected = rejected, fenced = fenced)
    }

    fun onSessionUnregistered(sessionId: String) {
        pendingMediaKeyAwaitingHead.remove(sessionId)
        mediaKeyPendingRetryInFlight.remove(sessionId)
        mediaKeyPendingRetryFollowUp.remove(sessionId)
        pendingMembershipAwaitingCreation.remove(sessionId)
        pendingMembershipAwaitingCreationDigests.remove(sessionId)
        pendingSourceAwaitingMembershipHead.remove(sessionId)
        incompleteApplyContinuation.discardForSession(sessionId, IncompleteDiscardReason.SESSION_UNREGISTERED)
        val conferenceIdHex = sessionIndex.conferenceIdForSession(sessionId)
        if (conferenceIdHex != null) {
            fenceConferenceForAuthoritativeCatchUp(conferenceIdHex)
            preBindRetention.discardForConference(conferenceIdHex, DiscardReason.SESSION_UNREGISTERED)
            return
        }
        val derived =
            com.talkback.core.conference.session.profile01.wire.Profile01ConferenceIdAuthority
                .deriveId128Hex(sessionId)
        fenceConferenceForAuthoritativeCatchUp(derived)
        preBindRetention.discardForConference(
            derived,
            DiscardReason.SESSION_UNREGISTERED,
        )
    }

    private fun fenceConferenceForAuthoritativeCatchUp(conferenceIdHex: String) {
        ingress.membershipRegistry().fenceConferenceForAuthoritativeCatchUp(conferenceIdHex)
        ingress.fenceConferenceValidatorForAuthoritativeCatchUp(conferenceIdHex)
    }

    private fun handlePreBindSignedFact(signal: SignalEnvelope): WireIngressOutcome {
        val signedBytes = decodeSignedFactPayload(signal.payload)
        if (signedBytes == null) {
            observability.record(WireIngressOutcome.REJECTED_DECODE, signal.sessionId, null, "MALFORMED_PAYLOAD")
            return WireIngressOutcome.REJECTED_DECODE
        }
        val routing =
            Profile01WireCborDecoder.readRoutingIdentity(signedBytes)
                ?: run {
                    observability.record(WireIngressOutcome.REJECTED_DECODE, signal.sessionId, null, "UNKNOWN_FACT_TYPE")
                    return WireIngressOutcome.REJECTED_DECODE
                }
        if (
            routing.factType != Profile01WireConstants.FACT_TYPE_CREATION &&
            routing.factType != Profile01WireConstants.FACT_TYPE_MEMBERSHIP &&
            routing.factType != Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION &&
            routing.factType != Profile01WireConstants.FACT_TYPE_MEDIA_KEY_PACKAGE
        ) {
            observability.recordPreBindNotRetained(signal.sessionId, routing.factType, "UNAUTHORIZED_FACT_TYPE")
            return WireIngressOutcome.PRE_BIND_NOT_RETAINED
        }
        return when (
            preBindRetention.retain(
                conferenceIdHex = routing.conferenceIdHex,
                factDigestHex = routing.factDigestHex,
                signal = signal,
            )
        ) {
            RetainOutcome.RETAINED,
            RetainOutcome.DEDUPED,
            -> {
                observability.record(
                    WireIngressOutcome.DEFERRED_NO_SESSION_RETAINED,
                    signal.sessionId,
                    routing.factType,
                )
                WireIngressOutcome.DEFERRED_NO_SESSION_RETAINED
            }
            RetainOutcome.REJECTED_BOUNDS -> {
                observability.record(
                    WireIngressOutcome.REJECTED_PUBLISH,
                    signal.sessionId,
                    routing.factType,
                    "RETENTION_BOUNDS",
                )
                WireIngressOutcome.REJECTED_PUBLISH
            }
        }
    }

    private fun applySignedFact(
        signal: SignalEnvelope,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ): WireIngressOutcome {
        val signedBytes =
            AcceptBindDrainAttribution.ifActive(
                stage = "DECODE_PAYLOAD",
                obligation = AcceptBindDrainAttribution.Obligation.STATE_COMMIT,
            ) {
                decodeSignedFactPayload(signal.payload)
            } ?: decodeSignedFactPayload(signal.payload)
        if (signedBytes == null) {
            observability.record(WireIngressOutcome.REJECTED_DECODE, signal.sessionId, null, "MALFORMED_PAYLOAD")
            return WireIngressOutcome.REJECTED_DECODE
        }
        val factType =
            AcceptBindDrainAttribution.ifActive(
                stage = "READ_FACT_TYPE",
                obligation = AcceptBindDrainAttribution.Obligation.STATE_COMMIT,
            ) {
                Profile01WireCborDecoder.readFactType(signedBytes)
            } ?: Profile01WireCborDecoder.readFactType(signedBytes)
                ?: run {
                    observability.record(WireIngressOutcome.REJECTED_DECODE, signal.sessionId, null, "UNKNOWN_FACT_TYPE")
                    return WireIngressOutcome.REJECTED_DECODE
                }
        return try {
            AcceptBindDrainAttribution.ifActive(
                stage = "ROUTE_FACT",
                detail = "factType=$factType",
                obligation = AcceptBindDrainAttribution.Obligation.STATE_COMMIT,
            ) {
                routeFact(factType, signedBytes, signal, sessionBinding)
            } ?: routeFact(factType, signedBytes, signal, sessionBinding)
        } catch (t: Throwable) {
            observability.recordFailed(signal.sessionId, factType, t)
            WireIngressOutcome.SHADOW_FAILED
        }
    }

    private fun routeFact(
        factType: Int,
        signedBytes: ByteArray,
        signal: SignalEnvelope,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ): WireIngressOutcome {
        return when (factType) {
            Profile01WireConstants.FACT_TYPE_MEDIA_KEY_PACKAGE ->
                ingestMediaKeyPackage(signedBytes, signal.sessionId)
            Profile01WireConstants.FACT_TYPE_MEMBERSHIP ->
                ingestMembership(signedBytes, signal, sessionBinding)
            Profile01WireConstants.FACT_TYPE_CREATION ->
                ingestCreation(signedBytes, signal, sessionBinding)
            Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION ->
                ingestSourceDeclaration(signedBytes, signal, sessionBinding)
            else -> {
                observability.record(
                    WireIngressOutcome.REJECTED_UNSUPPORTED,
                    signal.sessionId,
                    factType,
                    "UNSUPPORTED_FACT_TYPE",
                )
                WireIngressOutcome.REJECTED_UNSUPPORTED
            }
        }
    }

    private fun ingestMediaKeyPackage(
        signedBytes: ByteArray,
        sessionId: String,
    ): WireIngressOutcome {
        when (val decoded = Profile01WireCborDecoder.decodeMediaKeyPackage(signedBytes)) {
            is Profile01WireCborDecoder.DecodeResult.Rejected -> Unit
            is Profile01WireCborDecoder.DecodeResult.Ready -> {
                val wire = decoded.value
                val conferenceIdHex = wire.conferenceId.toHexLower()
                val disposition =
                    Profile01MediaKeyPackageHeadAlignment.classifyAgainstHead(
                        wire = wire,
                        current = ingress.currentMembershipGeneration(conferenceIdHex),
                        sessionBoundConferenceIdHex = sessionIndex.conferenceIdForSession(sessionId),
                    )
                when (disposition) {
                    Profile01MediaKeyPackageHeadAlignment.Disposition.MATCH -> Unit
                    Profile01MediaKeyPackageHeadAlignment.Disposition.HEAD_NOT_YET_REACHED,
                    Profile01MediaKeyPackageHeadAlignment.Disposition.AWAIT_CONVERGENCE,
                    -> {
                        val retainReason =
                            if (disposition ==
                                Profile01MediaKeyPackageHeadAlignment.Disposition.AWAIT_CONVERGENCE
                            ) {
                                "MEMBERSHIP_NOT_CONVERGED"
                            } else {
                                "MEMBERSHIP_CONTEXT_MISMATCH"
                            }
                        maybeRetainRecoverableMediaKeyPackage(sessionId, signedBytes, retainReason)
                        observability.record(
                            WireIngressOutcome.REJECTED_VERIFY,
                            sessionId,
                            Profile01WireConstants.FACT_TYPE_MEDIA_KEY_PACKAGE,
                            retainReason,
                        )
                        return WireIngressOutcome.REJECTED_VERIFY
                    }
                    else -> {
                        observability.recordMediaKeyPendingDropped(
                            sessionId,
                            "NOT_RECOVERABLE:$disposition",
                        )
                        observability.record(
                            WireIngressOutcome.REJECTED_VERIFY,
                            sessionId,
                            Profile01WireConstants.FACT_TYPE_MEDIA_KEY_PACKAGE,
                            "HEAD_MISMATCH:$disposition",
                        )
                        return WireIngressOutcome.REJECTED_VERIFY
                    }
                }
            }
        }
        val result =
            ingress.ingestMediaKeyPackageSignedFact(
                signedBytes,
                localModuleId(),
                localEstablishmentKeyVersion(),
            )
        return when (result) {
            is com.talkback.core.conference.session.profile01.Profile01MediaKeyPackageIngressResult.Ready -> {
                drainSatisfiableIncompleteCreations(
                    conferenceIdHex = result.material.conferenceId,
                    triggerMediaKeyEpoch = result.material.mediaKeyEpoch,
                )
                if (isCurrentHeadSupplementInstalled(
                        sessionId,
                        result.material.conferenceId,
                        result.material.mediaKeyEpoch,
                    )
                ) {
                    maybeMaterializeSessionAtMembershipHead(
                        sessionId = sessionId,
                        conferenceIdHex = result.material.conferenceId,
                        sessionBinding = sessionIndex.bindingForSession(sessionId),
                    )
                    peerMembershipWiringReplay?.replayAfterMediaKeyAppliedIfMembershipReady(sessionId)
                    finalizePeerMediaKeyEpochConsumption(sessionId)
                }
                observability.record(WireIngressOutcome.APPLIED, sessionId, Profile01WireConstants.FACT_TYPE_MEDIA_KEY_PACKAGE)
                WireIngressOutcome.APPLIED
            }
            is com.talkback.core.conference.session.profile01.Profile01MediaKeyPackageIngressResult.Rejected -> {
                when (val retain = maybeRetainRecoverableMediaKeyPackage(sessionId, signedBytes, result.reason)) {
                    RetainPendingMediaKeyOutcome.RETAINED,
                    RetainPendingMediaKeyOutcome.DEDUPED,
                    ->
                        observability.recordMediaKeyAwaitingMembership(
                            sessionId = sessionId,
                            reason = retain.reason,
                        )
                    RetainPendingMediaKeyOutcome.REJECTED_BOUNDS ->
                        observability.recordMediaKeyPendingDropped(sessionId, "PENDING_MEDIA_KEY_BOUNDS")
                    RetainPendingMediaKeyOutcome.EXPIRED ->
                        observability.recordMediaKeyPendingDropped(sessionId, "PENDING_MEDIA_KEY_TTL")
                    RetainPendingMediaKeyOutcome.NOT_RECOVERABLE -> Unit
                }
                observability.record(
                    WireIngressOutcome.REJECTED_VERIFY,
                    sessionId,
                    Profile01WireConstants.FACT_TYPE_MEDIA_KEY_PACKAGE,
                    result.reason,
                )
                WireIngressOutcome.REJECTED_VERIFY
            }
        }
    }

    private enum class RetainPendingMembershipOutcome {
        RETAINED,
        DEDUPED,
        REJECTED_BOUNDS,
    }

    private fun retainPendingMembershipAwaitingCreation(
        sessionId: String,
        signedBytes: ByteArray,
    ): RetainPendingMembershipOutcome {
        val routing =
            Profile01WireCborDecoder.readRoutingIdentity(signedBytes)
                ?: return RetainPendingMembershipOutcome.REJECTED_BOUNDS
        val digestHex = routing.factDigestHex
        val digests =
            pendingMembershipAwaitingCreationDigests.getOrPut(sessionId) {
                ConcurrentHashMap.newKeySet()
            }
        if (!digests.add(digestHex)) {
            return RetainPendingMembershipOutcome.DEDUPED
        }
        val list =
            pendingMembershipAwaitingCreation.getOrPut(sessionId) {
                mutableListOf()
            }
        if (list.size >= MAX_PENDING_MEMBERSHIP_AWAITING_CREATION) {
            digests.remove(digestHex)
            return RetainPendingMembershipOutcome.REJECTED_BOUNDS
        }
        list.add(signedBytes.copyOf())
        observability.recordMembershipPendingQueued(sessionId, routing.factType)
        return RetainPendingMembershipOutcome.RETAINED
    }

    private fun replayPendingMembershipAwaitingCreation(
        sessionId: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ) {
        val pending = pendingMembershipAwaitingCreation.remove(sessionId) ?: return
        pendingMembershipAwaitingCreationDigests.remove(sessionId)
        if (pending.isEmpty()) return
        observability.recordMembershipPendingReplay(sessionId, pending.size)
        val sorted =
            pending.sortedBy { bytes ->
                when (val decoded = Profile01WireCborDecoder.decodeMembership(bytes)) {
                    is Profile01WireCborDecoder.DecodeResult.Ready -> decoded.value.membershipVersion
                    is Profile01WireCborDecoder.DecodeResult.Rejected -> Long.MAX_VALUE
                }
            }
        for (bytes in sorted) {
            val signal =
                SignalEnvelope(
                    type = SignalType.CONFERENCE_SIGNED_FACT,
                    from = EndpointAddress(ModuleId("M01"), EndpointId("E01")),
                    to = null,
                    sessionId = sessionId,
                    timestampMs = clock(),
                    payload = Base64.getEncoder().encodeToString(bytes),
                    nonce = "membership-pending-replay",
                    signature = "membership-pending-replay",
                )
            ingestMembership(bytes, signal, sessionBinding)
        }
    }

    private fun advanceMembershipHeadAfterCreationApplied(
        sessionId: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ) {
        val conferenceIdHex = sessionIndex.conferenceIdForSession(sessionId) ?: return
        val generation = ingress.currentMembershipGeneration(conferenceIdHex) ?: return
        if (generation.membershipVersion <= sessionBinding.rosterEpoch) {
            return
        }
        sessionIndex.updateRosterEpoch(sessionId, generation.membershipVersion)
        val updatedBinding = sessionBinding.copy(rosterEpoch = generation.membershipVersion)
        maybeMaterializeSessionAtMembershipHead(
            sessionId = sessionId,
            conferenceIdHex = conferenceIdHex,
            sessionBinding = updatedBinding,
        )
        onMembershipHeadApplied(sessionId, updatedBinding)
    }

    private enum class RetainPendingMediaKeyOutcome(val reason: String) {
        RETAINED("RETAINED"),
        DEDUPED("DEDUPED"),
        REJECTED_BOUNDS("BOUNDS"),
        EXPIRED("TTL"),
        NOT_RECOVERABLE("NOT_RECOVERABLE"),
    }

    private fun maybeRetainRecoverableMediaKeyPackage(
        sessionId: String,
        signedBytes: ByteArray,
        rejectReason: String,
    ): RetainPendingMediaKeyOutcome {
        val decoded = Profile01WireCborDecoder.decodeMediaKeyPackage(signedBytes)
        if (decoded !is Profile01WireCborDecoder.DecodeResult.Ready) {
            return RetainPendingMediaKeyOutcome.NOT_RECOVERABLE
        }
        val wire = decoded.value
        val conferenceIdHex = wire.conferenceId.toHexLower()
        val current = ingress.currentMembershipGeneration(conferenceIdHex)
        val disposition =
            Profile01MediaKeyPackageHeadAlignment.classifyRejectedPackage(
                rejectReason = rejectReason,
                wire = wire,
                current = current,
                sessionBoundConferenceIdHex = sessionIndex.conferenceIdForSession(sessionId),
            )
        if (disposition != Profile01MediaKeyPackageHeadAlignment.Disposition.HEAD_NOT_YET_REACHED &&
            disposition != Profile01MediaKeyPackageHeadAlignment.Disposition.AWAIT_CONVERGENCE
        ) {
            observability.recordMediaKeyPendingDropped(sessionId, "NOT_RECOVERABLE:$disposition:$rejectReason")
            return RetainPendingMediaKeyOutcome.NOT_RECOVERABLE
        }
        val now = clock()
        val digestHex = wire.factDigest.toHexLower()
        val list =
            pendingMediaKeyAwaitingHead.getOrPut(sessionId) {
                mutableListOf()
            }
        synchronized(list) {
            list.removeAll { now - it.retainedAtMs > PENDING_MEDIA_KEY_TTL_MS }
            if (list.any { it.factDigestHex == digestHex }) {
                return RetainPendingMediaKeyOutcome.DEDUPED
            }
            if (list.size >= MAX_PENDING_MEDIA_KEY_AWAITING_HEAD) {
                return RetainPendingMediaKeyOutcome.REJECTED_BOUNDS
            }
            list.add(
                PendingMediaKeyPackage(
                    signedBytes = signedBytes.copyOf(),
                    factDigestHex = digestHex,
                    conferenceIdHex = conferenceIdHex,
                    retainedAtMs = now,
                ),
            )
        }
        return RetainPendingMediaKeyOutcome.RETAINED
    }

    private fun retryPendingMediaKeyAfterMembership(sessionId: String) {
        if (!mediaKeyPendingRetryInFlight.add(sessionId)) {
            mediaKeyPendingRetryFollowUp.add(sessionId)
            return
        }
        try {
            do {
                mediaKeyPendingRetryFollowUp.remove(sessionId)
                drainPendingMediaKeySnapshot(sessionId)
            } while (mediaKeyPendingRetryFollowUp.remove(sessionId))
        } finally {
            mediaKeyPendingRetryInFlight.remove(sessionId)
            if (mediaKeyPendingRetryFollowUp.remove(sessionId)) {
                retryPendingMediaKeyAfterMembership(sessionId)
            }
        }
    }

    private fun drainPendingMediaKeySnapshot(sessionId: String) {
        val list = pendingMediaKeyAwaitingHead[sessionId] ?: return
        val snapshot =
            synchronized(list) {
                list.toList()
            }
        if (snapshot.isEmpty()) {
            pendingMediaKeyAwaitingHead.remove(sessionId)
            return
        }
        val now = clock()
        snapshot.forEach { pending ->
            synchronized(list) {
                list.removeAll { it.factDigestHex == pending.factDigestHex }
            }
            if (now - pending.retainedAtMs > PENDING_MEDIA_KEY_TTL_MS) {
                observability.recordMediaKeyPendingDropped(sessionId, "PENDING_MEDIA_KEY_TTL")
                return@forEach
            }
            when (val decoded = Profile01WireCborDecoder.decodeMediaKeyPackage(pending.signedBytes)) {
                is Profile01WireCborDecoder.DecodeResult.Rejected ->
                    observability.recordMediaKeyPendingDropped(sessionId, "UNREADABLE")
                is Profile01WireCborDecoder.DecodeResult.Ready -> {
                    val wire = decoded.value
                    val current = ingress.currentMembershipGeneration(wire.conferenceId.toHexLower())
                    val disposition =
                        Profile01MediaKeyPackageHeadAlignment.classifyAgainstHead(
                            wire = wire,
                            current = current,
                            sessionBoundConferenceIdHex = sessionIndex.conferenceIdForSession(sessionId),
                        )
                    when (disposition) {
                        Profile01MediaKeyPackageHeadAlignment.Disposition.HEAD_NOT_YET_REACHED,
                        Profile01MediaKeyPackageHeadAlignment.Disposition.AWAIT_CONVERGENCE,
                        -> {
                            maybeRetainRecoverableMediaKeyPackage(
                                sessionId,
                                pending.signedBytes,
                                if (current == null) {
                                    "MEMBERSHIP_NOT_CONVERGED"
                                } else {
                                    "MEMBERSHIP_CONTEXT_MISMATCH"
                                },
                            )
                        }
                        Profile01MediaKeyPackageHeadAlignment.Disposition.MATCH -> {
                            observability.recordMediaKeyPendingRetry(sessionId, 1)
                            when (ingestMediaKeyPackage(pending.signedBytes, sessionId)) {
                                WireIngressOutcome.APPLIED ->
                                    observability.recordMediaKeyPendingApplied(sessionId)
                                else -> Unit
                            }
                        }
                        else -> {
                            observability.recordMediaKeyPendingDropped(sessionId, "NOT_RECOVERABLE:$disposition")
                        }
                    }
                }
            }
        }
        val remaining = pendingMediaKeyAwaitingHead[sessionId]
        if (remaining != null) {
            synchronized(remaining) {
                if (remaining.isEmpty()) {
                    pendingMediaKeyAwaitingHead.remove(sessionId)
                }
            }
        }
    }

    internal fun pendingMediaKeyCountForTest(sessionId: String): Int {
        val list = pendingMediaKeyAwaitingHead[sessionId] ?: return 0
        return synchronized(list) { list.size }
    }

    /** Desk / tests: drain retained packages after a head is installed outside wire ingest. */
    internal fun replayPendingMediaKeyAfterMembershipHead(sessionId: String) {
        retryPendingMediaKeyAfterMembership(sessionId)
        val binding = sessionIndex.bindingForSession(sessionId) ?: return
        val conferenceIdHex = sessionIndex.conferenceIdForSession(sessionId) ?: return
        maybeMaterializeSessionAtMembershipHead(sessionId, conferenceIdHex, binding)
    }

    private fun ingestMembership(
        signedBytes: ByteArray,
        signal: SignalEnvelope,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ): WireIngressOutcome {
        return when (val result = ingress.ingestMembershipSignedFact(signedBytes)) {
            is Profile01MembershipIngressResult.Converged -> {
                sessionIndex.bindConferenceId(signal.sessionId, result.generation.conferenceId)
                sessionIndex.updateRosterEpoch(signal.sessionId, result.generation.membershipVersion)
                Profile01ControlPlaneDiagnosticTrace.recordMembershipIngress(
                    sessionId = signal.sessionId,
                    conferenceIdHex = result.generation.conferenceId,
                    channelId = sessionBinding.channelId,
                    membershipVersion = result.generation.membershipVersion,
                    mediaKeyEpoch = result.generation.mediaKeyEpoch,
                    phase = "Converged",
                )
                observability.record(WireIngressOutcome.APPLIED, signal.sessionId, Profile01WireConstants.FACT_TYPE_MEMBERSHIP)
                val updatedBinding = sessionBinding.copy(rosterEpoch = result.generation.membershipVersion)
                retryPendingMediaKeyAfterMembership(signal.sessionId)
                maybeMaterializeSessionAtMembershipHead(
                    sessionId = signal.sessionId,
                    conferenceIdHex = result.generation.conferenceId,
                    sessionBinding = updatedBinding,
                )
                onMembershipHeadApplied(signal.sessionId, updatedBinding)
                WireIngressOutcome.APPLIED
            }
            is Profile01MembershipIngressResult.Pending -> {
                Profile01ControlPlaneDiagnosticTrace.recordMembershipIngress(
                    sessionId = signal.sessionId,
                    conferenceIdHex = sessionIndex.conferenceIdForSession(signal.sessionId),
                    channelId = sessionBinding.channelId,
                    membershipVersion = null,
                    mediaKeyEpoch = null,
                    phase = "Pending",
                    detail = result.reason,
                )
                if (result.reason in MEMBERSHIP_AWAIT_CREATION_REASONS) {
                    when (retainPendingMembershipAwaitingCreation(signal.sessionId, signedBytes)) {
                        RetainPendingMembershipOutcome.RETAINED,
                        RetainPendingMembershipOutcome.DEDUPED,
                        -> {
                            observability.record(
                                WireIngressOutcome.DEFERRED_NO_SESSION,
                                signal.sessionId,
                                Profile01WireConstants.FACT_TYPE_MEMBERSHIP,
                                result.reason,
                            )
                            return WireIngressOutcome.DEFERRED_NO_SESSION
                        }
                        RetainPendingMembershipOutcome.REJECTED_BOUNDS ->
                            observability.recordMembershipPendingDropped(
                                signal.sessionId,
                                "PENDING_MEMBERSHIP_BOUNDS",
                            )
                    }
                }
                observability.record(
                    WireIngressOutcome.REJECTED_PUBLISH,
                    signal.sessionId,
                    Profile01WireConstants.FACT_TYPE_MEMBERSHIP,
                    result.reason,
                )
                WireIngressOutcome.REJECTED_PUBLISH
            }
            is Profile01MembershipIngressResult.Rejected -> {
                Profile01ControlPlaneDiagnosticTrace.recordMembershipIngress(
                    sessionId = signal.sessionId,
                    conferenceIdHex = sessionIndex.conferenceIdForSession(signal.sessionId),
                    channelId = sessionBinding.channelId,
                    membershipVersion = null,
                    mediaKeyEpoch = null,
                    phase = "Rejected",
                    detail = result.reason,
                )
                observability.record(
                    WireIngressOutcome.REJECTED_VERIFY,
                    signal.sessionId,
                    Profile01WireConstants.FACT_TYPE_MEMBERSHIP,
                    result.reason,
                )
                WireIngressOutcome.REJECTED_VERIFY
            }
        }
    }

    private fun ingestCreation(
        signedBytes: ByteArray,
        signal: SignalEnvelope,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ): WireIngressOutcome {
        val placeholder =
            Profile01SessionMediaSupplement(
                channelId = sessionBinding.channelId,
                masterKey = ByteArray(32),
                masterSalt = ByteArray(12),
                keyContextHint64 = ByteArray(8),
            )
        val result =
            ingress.ingestCreationSignedFact(
                signedBytes,
                placeholder,
                networkInterfaceName(),
            )
        if (result.decode is Profile01SignedFactDecodeResult.Rejected) {
            observability.record(
                WireIngressOutcome.REJECTED_DECODE,
                signal.sessionId,
                Profile01WireConstants.FACT_TYPE_CREATION,
                (result.decode as Profile01SignedFactDecodeResult.Rejected).reason,
            )
            return WireIngressOutcome.REJECTED_DECODE
        }
        val publishOutcome = result.ingress?.publishOutcome
        val validation =
            result.ingress?.validation as? com.talkback.core.conference.session.profile01.Profile01ValidationResult.ReadySession
        val conferenceId = validation?.declaration?.conferenceId
        if (conferenceId != null) {
            sessionIndex.bindConferenceId(signal.sessionId, conferenceId)
        }
        if (
            validation != null &&
                publishOutcome == ControlFactPublishOutcome.REJECTED_INCOMPLETE &&
                isMissingMediaSupplement(
                    conferenceIdHex = validation.declaration.conferenceId,
                    mediaKeyEpoch = validation.declaration.mediaKeyEpoch,
                    declaration = validation.declaration,
                )
        ) {
            val routing =
                Profile01WireCborDecoder.readRoutingIdentity(signedBytes)
                    ?: return WireIngressOutcome.REJECTED_DECODE
            when (
                incompleteApplyContinuation.retainPending(
                    MeetingProfile01IncompleteApplyContinuation.PendingIncompleteCreationApply(
                        sessionId = signal.sessionId,
                        conferenceIdHex = validation.declaration.conferenceId,
                        mediaKeyEpoch = validation.declaration.mediaKeyEpoch,
                        factDigestHex = routing.factDigestHex,
                        signedFactBytes = signedBytes.copyOf(),
                        networkInterfaceName = networkInterfaceName(),
                        channelId = sessionBinding.channelId,
                        retainedAtMs = clock(),
                    ),
                )
            ) {
                RetainPendingOutcome.RETAINED,
                RetainPendingOutcome.DEDUPED,
                -> {
                    observability.record(
                        WireIngressOutcome.INCOMPLETE_PENDING,
                        signal.sessionId,
                        Profile01WireConstants.FACT_TYPE_CREATION,
                        "MISSING_MEDIA_SUPPLEMENT",
                    )
                    // CREATION incomplete: drain retained PACKAGE only; SOURCE after mediaKeyEpoch aligns.
                    drainRetainedAfterSessionBind(
                        signal.sessionId,
                        PRE_BIND_DRAIN_MEMBERSHIP_HEAD_FACT_TYPES,
                    )
                    return WireIngressOutcome.INCOMPLETE_PENDING
                }
                RetainPendingOutcome.REJECTED_BOUNDS ->
                    observability.record(
                        WireIngressOutcome.REJECTED_PUBLISH,
                        signal.sessionId,
                        Profile01WireConstants.FACT_TYPE_CREATION,
                        "INCOMPLETE_BOUNDS",
                    ).let { WireIngressOutcome.REJECTED_PUBLISH }
            }
        }
        return recordPublishAndReplay(
            signal.sessionId,
            Profile01WireConstants.FACT_TYPE_CREATION,
            publishOutcome,
            sessionBinding,
            moduleId = null,
            publishedMembershipVersion = validation?.declaration?.membershipVersion,
        )
    }

    private fun ingestSourceDeclaration(
        signedBytes: ByteArray,
        signal: SignalEnvelope,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ): WireIngressOutcome =
        ingestSourceDeclarationBytes(
            sessionId = signal.sessionId,
            signedBytes = signedBytes,
            sessionBinding = sessionBinding,
            peerModuleId = signal.from.moduleId.value,
            allowRetainPending = true,
        )

    private fun ingestSourceDeclarationBytes(
        sessionId: String,
        signedBytes: ByteArray,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
        peerModuleId: String,
        allowRetainPending: Boolean,
    ): WireIngressOutcome {
        val result = ingress.ingestSourceDeclarationSignedFact(signedBytes)
        if (result.decode is Profile01SignedFactDecodeResult.Rejected) {
            observability.record(
                WireIngressOutcome.REJECTED_DECODE,
                sessionId,
                Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION,
                (result.decode as Profile01SignedFactDecodeResult.Rejected).reason,
            )
            return WireIngressOutcome.REJECTED_DECODE
        }
        val validation = result.ingress?.validation
        val publishOutcome = result.ingress?.publishOutcome
        val published =
            publishOutcome == ControlFactPublishOutcome.ACCEPTED ||
                publishOutcome == ControlFactPublishOutcome.IDEMPOTENT
        if (!published && allowRetainPending) {
            val retainReason = recoverableSourceRetainReason(validation)
            if (retainReason != null) {
                val conferenceIdHex = sessionIndex.conferenceIdForSession(sessionId)
                when (
                    retainPendingSourceAwaitingMembership(
                        sessionId = sessionId,
                        conferenceIdHex = conferenceIdHex,
                        peerModuleId = peerModuleId,
                        signedBytes = signedBytes,
                        retainReason = retainReason,
                    )
                ) {
                    RetainPendingSourceOutcome.RETAINED,
                    RetainPendingSourceOutcome.DEDUPED,
                    -> {
                        observability.record(
                            WireIngressOutcome.INCOMPLETE_PENDING,
                            sessionId,
                            Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION,
                            retainReason,
                        )
                        return WireIngressOutcome.INCOMPLETE_PENDING
                    }
                    RetainPendingSourceOutcome.REJECTED_BOUNDS ->
                        observability.record(
                            WireIngressOutcome.REJECTED_PUBLISH,
                            sessionId,
                            Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION,
                            "PENDING_SOURCE_BOUNDS",
                        )
                    RetainPendingSourceOutcome.EXPIRED ->
                        observability.record(
                            WireIngressOutcome.REJECTED_PUBLISH,
                            sessionId,
                            Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION,
                            "PENDING_SOURCE_TTL",
                        )
                    RetainPendingSourceOutcome.NOT_RECOVERABLE -> Unit
                }
            }
        }
        val moduleId =
            (validation as? com.talkback.core.conference.session.profile01.Profile01ValidationResult.ReadyMember)
                ?.declaration
                ?.moduleId
        return recordPublishAndReplay(
            sessionId,
            Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION,
            publishOutcome,
            sessionBinding,
            moduleId = moduleId,
        )
    }

    private fun recoverableSourceRetainReason(
        validation: com.talkback.core.conference.session.profile01.Profile01ValidationResult?,
    ): String? =
        when (validation) {
            is com.talkback.core.conference.session.profile01.Profile01ValidationResult.Invalid ->
                validation.reason.takeIf { it in RECOVERABLE_SOURCE_RETAIN_REASONS }
            is com.talkback.core.conference.session.profile01.Profile01ValidationResult.NotPublished ->
                validation.reason.takeIf { it in RECOVERABLE_SOURCE_RETAIN_REASONS }
            else -> null
        }

    private fun retainPendingSourceAwaitingMembership(
        sessionId: String,
        conferenceIdHex: String?,
        peerModuleId: String,
        signedBytes: ByteArray,
        retainReason: String,
    ): RetainPendingSourceOutcome {
        if (retainReason !in RECOVERABLE_SOURCE_RETAIN_REASONS) {
            return RetainPendingSourceOutcome.NOT_RECOVERABLE
        }
        if (
            conferenceIdHex != null &&
            !shouldRetainSourcePendingAtCurrentHead(
                conferenceIdHex = conferenceIdHex,
                signedBytes = signedBytes,
                retainReason = retainReason,
            )
        ) {
            return RetainPendingSourceOutcome.NOT_RECOVERABLE
        }
        val routing =
            Profile01WireCborDecoder.readRoutingIdentity(signedBytes)
                ?: return RetainPendingSourceOutcome.NOT_RECOVERABLE
        val observed =
            Profile01WireCborDecoder.readObserveIdentity(signedBytes)
                ?: return RetainPendingSourceOutcome.NOT_RECOVERABLE
        val mediaKeyEpoch = observed.mediaKeyEpoch ?: return RetainPendingSourceOutcome.NOT_RECOVERABLE
        val membershipVersion = observed.membershipVersion ?: return RetainPendingSourceOutcome.NOT_RECOVERABLE
        val now = clock()
        val list =
            pendingSourceAwaitingMembershipHead.getOrPut(sessionId) {
                mutableListOf()
            }
        synchronized(list) {
            list.removeAll { now - it.retainedAtMs > PENDING_SOURCE_TTL_MS }
            if (list.any { it.factDigestHex == routing.factDigestHex }) {
                return RetainPendingSourceOutcome.DEDUPED
            }
            if (list.size >= MAX_PENDING_SOURCE_AWAITING_HEAD) {
                return RetainPendingSourceOutcome.REJECTED_BOUNDS
            }
            list.add(
                PendingSourceDeclaration(
                    signedBytes = signedBytes,
                    factDigestHex = routing.factDigestHex,
                    peerModuleId = peerModuleId,
                    mediaKeyEpoch = mediaKeyEpoch,
                    membershipVersion = membershipVersion,
                    retainedAtMs = now,
                ),
            )
        }
        return RetainPendingSourceOutcome.RETAINED
    }

    private fun shouldRetainSourcePendingAtCurrentHead(
        conferenceIdHex: String,
        signedBytes: ByteArray,
        retainReason: String,
    ): Boolean {
        if (retainReason == "MEMBERSHIP_NOT_CONVERGED") {
            return ingress.currentMembershipGeneration(conferenceIdHex) == null
        }
        val head = ingress.currentMembershipGeneration(conferenceIdHex) ?: return true
        val observed =
            Profile01WireCborDecoder.readObserveIdentity(signedBytes)
                ?: return false
        val wireMembershipVersion = observed.membershipVersion ?: return false
        val wireMediaKeyEpoch = observed.mediaKeyEpoch ?: return false
        return isWireMembershipHeadStrictlyAhead(
            wireConferenceEpoch = observed.conferenceEpoch,
            wireMembershipVersion = wireMembershipVersion,
            wireMediaKeyEpoch = wireMediaKeyEpoch,
            head = head,
        )
    }

    private fun isWireMembershipHeadStrictlyAhead(
        wireConferenceEpoch: Long?,
        wireMembershipVersion: Long,
        wireMediaKeyEpoch: Long,
        head: Profile01MembershipGeneration,
    ): Boolean {
        val conferenceEpoch = wireConferenceEpoch ?: return true
        if (conferenceEpoch < head.conferenceEpoch) return false
        if (conferenceEpoch > head.conferenceEpoch) return true
        if (wireMembershipVersion > head.membershipVersion) return true
        if (wireMembershipVersion < head.membershipVersion) return false
        return wireMediaKeyEpoch > head.mediaKeyEpoch
    }

    private fun purgeStalePendingSourceBehindHead(
        sessionId: String,
        conferenceIdHex: String,
        head: Profile01MembershipGeneration?,
    ) {
        if (head == null) return
        val list = pendingSourceAwaitingMembershipHead[sessionId] ?: return
        synchronized(list) {
            list.removeAll { pending ->
                isWireMembershipHeadStrictlyBehind(
                    wireConferenceEpoch = null,
                    wireMembershipVersion = pending.membershipVersion,
                    wireMediaKeyEpoch = pending.mediaKeyEpoch,
                    head = head,
                )
            }
        }
    }

    private fun isWireMembershipHeadStrictlyBehind(
        wireConferenceEpoch: Long?,
        wireMembershipVersion: Long,
        wireMediaKeyEpoch: Long,
        head: Profile01MembershipGeneration,
    ): Boolean {
        val conferenceEpoch = wireConferenceEpoch ?: head.conferenceEpoch
        if (conferenceEpoch < head.conferenceEpoch) return true
        if (conferenceEpoch > head.conferenceEpoch) return false
        if (wireMembershipVersion < head.membershipVersion) return true
        if (wireMembershipVersion > head.membershipVersion) return false
        return wireMediaKeyEpoch < head.mediaKeyEpoch
    }

    private fun retryPendingSourceAfterMembership(sessionId: String) {
        val list = pendingSourceAwaitingMembershipHead[sessionId] ?: return
        val sessionBinding = sessionIndex.bindingForSession(sessionId) ?: return
        val conferenceIdHex = sessionIndex.conferenceIdForSession(sessionId) ?: return
        val head = ingress.currentMembershipGeneration(conferenceIdHex)
        purgeStalePendingSourceBehindHead(sessionId, conferenceIdHex, head)
        val toReplay: List<PendingSourceDeclaration>
        synchronized(list) {
            val now = clock()
            list.removeAll { now - it.retainedAtMs > PENDING_SOURCE_TTL_MS }
            val matched =
                list.filter { item ->
                    head != null &&
                        head.mediaKeyEpoch == item.mediaKeyEpoch &&
                        head.membershipVersion == item.membershipVersion
                }
            val matchedDigests = matched.map { it.factDigestHex }.toSet()
            list.removeAll { it.factDigestHex in matchedDigests }
            toReplay = matched
        }
        if (toReplay.isEmpty()) {
            synchronized(list) {
                if (list.isEmpty()) {
                    pendingSourceAwaitingMembershipHead.remove(sessionId)
                }
            }
            return
        }
        for (item in toReplay) {
            try {
                ingestSourceDeclarationBytes(
                    sessionId = sessionId,
                    signedBytes = item.signedBytes,
                    sessionBinding = sessionBinding,
                    peerModuleId = item.peerModuleId,
                    allowRetainPending = false,
                )
            } catch (t: Throwable) {
                observability.recordFailed(
                    sessionId,
                    Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION,
                    t,
                )
            }
        }
        synchronized(list) {
            if (list.isEmpty()) {
                pendingSourceAwaitingMembershipHead.remove(sessionId)
            }
        }
    }

    internal fun pendingSourceCountForTest(sessionId: String): Int {
        val list = pendingSourceAwaitingMembershipHead[sessionId] ?: return 0
        return synchronized(list) { list.size }
    }

    internal fun retryPendingSourceAfterMembershipForTest(sessionId: String) {
        retryPendingSourceAfterMembership(sessionId)
    }

    private fun isMissingMediaSupplement(
        conferenceIdHex: String,
        mediaKeyEpoch: Long,
        declaration: com.talkback.core.conference.session.gbc.AuthoritativeConferenceMediaSessionDeclaration,
    ): Boolean {
        if (supplementRegistry.lookup(conferenceIdHex, mediaKeyEpoch) != null) return false
        return !com.talkback.core.conference.session.gbc.ConferenceSessionMediaGbcPublisherBridge
            .validateSessionComplete(declaration)
    }

    internal fun drainIncompleteAfterSupplementReadyForTest(
        conferenceIdHex: String,
        mediaKeyEpoch: Long,
    ) {
        drainSatisfiableIncompleteCreations(conferenceIdHex, mediaKeyEpoch)
    }

    fun drainSatisfiableIncompleteCreations(
        conferenceIdHex: String,
        triggerMediaKeyEpoch: Long,
    ) {
        val detached =
            incompleteApplyContinuation.detachSatisfiable(
                conferenceIdHex = conferenceIdHex,
                hasSupplementAtEpoch = { epoch ->
                    supplementRegistry.lookup(conferenceIdHex, epoch) != null
                },
                triggerMediaKeyEpoch = triggerMediaKeyEpoch,
            )
        for (entry in detached) {
            reapplyDetachedIncompleteCreation(entry.pending)
        }
    }

    /** RCA4b — supplement-ready continuation: drain satisfiable CREATION + membership-head materialize. */
    fun onSupplementReadyForConference(
        conferenceIdHex: String,
        triggerMediaKeyEpoch: Long,
    ) {
        drainSatisfiableIncompleteCreations(conferenceIdHex, triggerMediaKeyEpoch)
        val sessionId = sessionIndex.sessionIdForConference(conferenceIdHex) ?: return
        retryPendingMediaKeyAfterMembership(sessionId)
        if (!isCurrentHeadSupplementInstalled(sessionId, conferenceIdHex, triggerMediaKeyEpoch)) {
            return
        }
        maybeMaterializeSessionAtMembershipHead(
            sessionId = sessionId,
            conferenceIdHex = conferenceIdHex,
            sessionBinding = sessionIndex.bindingForSession(sessionId),
        )
        peerMembershipWiringReplay?.replayAfterMediaKeyAppliedIfMembershipReady(sessionId)
        retryPendingSourceAfterMembership(sessionId)
    }

    private fun maybeMaterializeSessionAtMembershipHead(
        sessionId: String,
        conferenceIdHex: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding?,
    ) {
        if (sessionBinding == null) return
        val pendingBytes =
            incompleteApplyContinuation.peekNewestPending(conferenceIdHex)?.signedFactBytes
        val outcome =
            ingress.tryMaterializeSessionAtMembershipHead(
                conferenceId = conferenceIdHex,
                channelId = sessionBinding.channelId,
                networkInterfaceName = networkInterfaceName(),
                creationSignedBytesForEndpoint = pendingBytes,
            )
        Profile01ControlPlaneDiagnosticTrace.recordMaterializeHead(
            sessionId = sessionId,
            conferenceIdHex = conferenceIdHex,
            channelId = sessionBinding.channelId,
            outcome = outcome.name,
        )
        if (outcome == com.talkback.core.conference.session.profile01.MembershipHeadMaterializationOutcome.APPLIED) {
            val generation = ingress.currentMembershipGeneration(conferenceIdHex)
            if (generation != null) {
                incompleteApplyContinuation.discardBelowMediaKeyEpoch(
                    conferenceIdHex = conferenceIdHex,
                    mediaKeyEpoch = generation.mediaKeyEpoch,
                    reason = IncompleteDiscardReason.GENERATION_FENCE,
                )
                sessionIndex.updateRosterEpoch(sessionId, generation.membershipVersion)
                // Registry published at membership head — must replay shadow SESSION_STARTED
                // (same as CREATION APPLIED path); otherwise SHADOW_SESSION_STARTED never fires.
                replaySessionStarted(
                    sessionId,
                    sessionBinding.copy(rosterEpoch = generation.membershipVersion),
                    generation.membershipVersion,
                )
            }
            finalizePeerMediaKeyEpochConsumption(sessionId)
            memberBindingMaterializer?.onCreationWireApplied(sessionId)
        }
    }

    /**
     * P12 — drain retained SOURCE only after membership head and wiring mediaKeyEpoch converge.
     * Must run before authoritative binding replay at the new epoch.
     */
    private fun finalizePeerMediaKeyEpochConsumption(sessionId: String) {
        drainRetainedSourceAfterMediaKeyEpochAligned(sessionId)
        peerMembershipWiringReplay?.replayMemberBindingsAfterMediaKeyEpochRotated(sessionId)
        onPeerMediaKeyEpochSourceDrainComplete?.invoke(sessionId)
    }

    private fun drainRetainedSourceAfterMediaKeyEpochAligned(sessionId: String) {
        if (ConferenceSessionMediaBridge.wiring == null) return
        val sessionBinding = sessionIndex.bindingForSession(sessionId) ?: return
        val conferenceIdHex =
            sessionBinding.conferenceId
                ?: sessionIndex.conferenceIdForSession(sessionId)
                ?: return
        val generation = ingress.currentMembershipGeneration(conferenceIdHex) ?: return
        val wiringEpoch = ConferenceSessionMediaBridge.currentMediaKeyEpoch(sessionId) ?: return
        if (wiringEpoch != generation.mediaKeyEpoch) return
        drainRetainedAfterSessionBind(sessionId, PRE_BIND_DRAIN_SOURCE_FACT_TYPES)
        retryPendingSourceAfterMembership(sessionId)
    }

    private fun reapplyDetachedIncompleteCreation(
        pending: MeetingProfile01IncompleteApplyContinuation.PendingIncompleteCreationApply,
    ) {
        val binding = sessionIndex.bindingForSession(pending.sessionId)
        if (binding == null) {
            incompleteApplyContinuation.observability.logDiscarded(pending, IncompleteDiscardReason.WRONG_SESSION)
            return
        }
        if (binding.conferenceId != null && binding.conferenceId != pending.conferenceIdHex) {
            incompleteApplyContinuation.observability.logDiscarded(pending, IncompleteDiscardReason.WRONG_CONFERENCE)
            return
        }
        if (binding.channelId != pending.channelId) {
            incompleteApplyContinuation.observability.logDiscarded(pending, IncompleteDiscardReason.GENERATION_FENCE)
            return
        }
        val signal =
            SignalEnvelope(
                type = SignalType.CONFERENCE_SIGNED_FACT,
                from = EndpointAddress(ModuleId("M01"), EndpointId("E01")),
                to = null,
                sessionId = pending.sessionId,
                timestampMs = clock(),
                payload = java.util.Base64.getEncoder().encodeToString(pending.signedFactBytes),
                nonce = "incomplete-drain-nonce",
                signature = "incomplete-drain-signature",
            )
        ingestCreation(pending.signedFactBytes, signal, binding)
    }

    private fun recordPublishAndReplay(
        sessionId: String,
        factType: Int,
        publishOutcome: ControlFactPublishOutcome?,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
        moduleId: String?,
        publishedMembershipVersion: Long? = null,
    ): WireIngressOutcome {
        val applied =
            publishOutcome == ControlFactPublishOutcome.ACCEPTED ||
                publishOutcome == ControlFactPublishOutcome.IDEMPOTENT
        if (!applied) {
            val reason = publishOutcome?.name ?: "NOT_PUBLISHED"
            observability.record(
                when (publishOutcome) {
                    ControlFactPublishOutcome.REJECTED_STALE,
                    ControlFactPublishOutcome.REJECTED_SUPERSEDED,
                    -> WireIngressOutcome.REJECTED_STALE
                    else -> WireIngressOutcome.REJECTED_PUBLISH
                },
                sessionId,
                factType,
                reason,
            )
            return when (publishOutcome) {
                ControlFactPublishOutcome.REJECTED_STALE,
                ControlFactPublishOutcome.REJECTED_SUPERSEDED,
                -> WireIngressOutcome.REJECTED_STALE
                else -> WireIngressOutcome.REJECTED_PUBLISH
            }
        }
        observability.record(WireIngressOutcome.APPLIED, sessionId, factType)
        AcceptBindDrainAttribution.ifActive(
            stage = "REPLAY_AFTER_PUBLISH",
            detail = "factType=$factType",
            obligation = AcceptBindDrainAttribution.Obligation.PROJECTION,
        ) {
            replayAfterPublish(
                sessionId,
                factType,
                sessionBinding,
                moduleId,
                publishedMembershipVersion,
                publishOutcome,
            )
        } ?: replayAfterPublish(
            sessionId,
            factType,
            sessionBinding,
            moduleId,
            publishedMembershipVersion,
            publishOutcome,
        )
        return WireIngressOutcome.APPLIED
    }

    /** P05 — pending ingest before replay; bounded fast recovery before P04 channel fallback. */
    private fun onMembershipHeadApplied(
        sessionId: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ) {
        AcceptBindDrainAttribution.ifActive(
            stage = "ON_MEMBERSHIP_HEAD_APPLIED",
            obligation = AcceptBindDrainAttribution.Obligation.STATE_COMMIT,
        ) {
            onMembershipHeadAppliedWork(sessionId, sessionBinding)
        } ?: onMembershipHeadAppliedWork(sessionId, sessionBinding)
    }

    private fun onMembershipHeadAppliedWork(
        sessionId: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
    ) {
        // Field RCA P07: package retained pre-bind must drain here when CREATION was incomplete.
        drainRetainedAfterSessionBind(sessionId, PRE_BIND_DRAIN_MEMBERSHIP_HEAD_FACT_TYPES)
        retryPendingMediaKeyAfterMembership(sessionId)
        val initialOutcome = attemptPeerMembershipWiringReplay(sessionId)
        if (initialOutcome == PeerMembershipWiringReplayOutcome.DEFERRED_NO_SUPPLEMENT) {
            scheduleMembershipHeadFastRecovery(sessionId, sessionBinding, attempt = 1)
        } else {
            finalizeMembershipReplay(sessionId, sessionBinding, initialOutcome, notifyDeferredNoSupplement = false)
        }
        retryPendingSourceAfterMembership(sessionId)
    }

    private fun scheduleMembershipHeadFastRecovery(
        sessionId: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
        attempt: Int,
    ) {
        if (!membershipHeadFastRecoveryInFlight.add(sessionId)) {
            return
        }
        observability.recordMembershipHeadFastRecoveryScheduled(sessionId, attempt)
        scheduleDelayed(MEMBERSHIP_HEAD_FAST_RECOVERY_DELAY_MS) {
            runMembershipHeadFastRecoveryTick(sessionId, sessionBinding, attempt)
        }
    }

    private fun runMembershipHeadFastRecoveryTick(
        sessionId: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
        attempt: Int,
    ) {
        if (!membershipHeadFastRecoveryInFlight.contains(sessionId)) {
            return
        }
        observability.recordMembershipHeadFastRecoveryTick(sessionId, attempt)
        drainRetainedAfterSessionBind(sessionId, PRE_BIND_DRAIN_MEMBERSHIP_HEAD_FACT_TYPES)
        retryPendingMediaKeyAfterMembership(sessionId)
        peerMembershipWiringReplay?.replayAfterMediaKeyAppliedIfMembershipReady(sessionId)
        val outcome = attemptPeerMembershipWiringReplay(sessionId)
        when {
            outcome != PeerMembershipWiringReplayOutcome.DEFERRED_NO_SUPPLEMENT -> {
                membershipHeadFastRecoveryInFlight.remove(sessionId)
                finalizeMembershipReplay(sessionId, sessionBinding, outcome, notifyDeferredNoSupplement = false)
                retryPendingSourceAfterMembership(sessionId)
            }
            attempt >= MAX_MEMBERSHIP_HEAD_FAST_RECOVERY_ATTEMPTS -> {
                membershipHeadFastRecoveryInFlight.remove(sessionId)
                finalizeMembershipReplay(
                    sessionId,
                    sessionBinding,
                    outcome,
                    notifyDeferredNoSupplement = true,
                )
                retryPendingSourceAfterMembership(sessionId)
            }
            else ->
                scheduleDelayed(MEMBERSHIP_HEAD_FAST_RECOVERY_DELAY_MS) {
                    runMembershipHeadFastRecoveryTick(sessionId, sessionBinding, attempt + 1)
                }
        }
    }

    private fun attemptPeerMembershipWiringReplay(sessionId: String): PeerMembershipWiringReplayOutcome? =
        peerMembershipWiringReplay?.replayAfterMembershipWireApplied(sessionId)

    private fun finalizeMembershipReplay(
        sessionId: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
        replayOutcome: PeerMembershipWiringReplayOutcome?,
        notifyDeferredNoSupplement: Boolean,
    ) {
        val conferenceIdHex = sessionIndex.conferenceIdForSession(sessionId)
        if (replayOutcome != null) {
            Profile01ControlPlaneDiagnosticTrace.recordPeerReplay(
                sessionId = sessionId,
                conferenceIdHex = conferenceIdHex,
                outcome = replayOutcome.name,
            )
        }
        if (notifyDeferredNoSupplement && replayOutcome == PeerMembershipWiringReplayOutcome.DEFERRED_NO_SUPPLEMENT) {
            val conferenceId = sessionIndex.conferenceIdForSession(sessionId)
            val mediaKeyEpoch = conferenceId?.let { ingress.currentMembershipGeneration(it)?.mediaKeyEpoch }
            if (conferenceId != null && mediaKeyEpoch != null) {
                observability.recordPeerReplayDeferredNoSupplement(sessionId, mediaKeyEpoch)
                onPeerMembershipReplayDeferredNoSupplement?.invoke(sessionId, conferenceId, mediaKeyEpoch)
            }
        }
        when (replayOutcome) {
            PeerMembershipWiringReplayOutcome.APPLIED,
            PeerMembershipWiringReplayOutcome.DEFERRED_NO_SUPPLEMENT,
            null,
            -> Unit
            else -> {
                replaySessionStarted(sessionId, sessionBinding, sessionBinding.rosterEpoch)
                sessionBinding.mediaConnectedModules.forEach { moduleId ->
                    memberBindingMaterializer?.onSourceDeclarationWireApplied(sessionId, moduleId)
                        ?: ConferenceSessionMediaCoordinatorDelegate.onConferenceMemberMediaReady(
                            sessionId,
                            moduleId,
                        )
                }
                memberBindingMaterializer?.materializeLocalIfReady(sessionId)
            }
        }
    }

    private fun replayAfterPublish(
        sessionId: String,
        factType: Int,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
        moduleId: String?,
        publishedMembershipVersion: Long? = null,
        publishOutcome: ControlFactPublishOutcome? = null,
    ) {
        when (factType) {
            Profile01WireConstants.FACT_TYPE_CREATION -> {
                val membershipVersionForRead =
                    publishedMembershipVersion
                        ?: error("CREATION replay requires published membershipVersion")
                AcceptBindDrainAttribution.ifActive(
                    stage = "REPLAY_SESSION_STARTED",
                    obligation = AcceptBindDrainAttribution.Obligation.PROJECTION,
                ) {
                    replaySessionStarted(sessionId, sessionBinding, membershipVersionForRead)
                } ?: replaySessionStarted(sessionId, sessionBinding, membershipVersionForRead)
                AcceptBindDrainAttribution.ifActive(
                    stage = "REPLAY_PENDING_MEMBERSHIP",
                    obligation = AcceptBindDrainAttribution.Obligation.STATE_COMMIT,
                ) {
                    replayPendingMembershipAwaitingCreation(sessionId, sessionBinding)
                } ?: replayPendingMembershipAwaitingCreation(sessionId, sessionBinding)
                AcceptBindDrainAttribution.ifActive(
                    stage = "ADVANCE_MEMBERSHIP_HEAD",
                    obligation = AcceptBindDrainAttribution.Obligation.STATE_COMMIT,
                ) {
                    advanceMembershipHeadAfterCreationApplied(sessionId, sessionBinding)
                } ?: advanceMembershipHeadAfterCreationApplied(sessionId, sessionBinding)
                AcceptBindDrainAttribution.ifActive(
                    stage = "NESTED_DRAIN_MEDIA_KEY",
                    obligation = AcceptBindDrainAttribution.Obligation.MEDIA_WIRING,
                ) {
                    drainRetainedAfterSessionBind(sessionId, PRE_BIND_DRAIN_MEMBERSHIP_HEAD_FACT_TYPES)
                } ?: drainRetainedAfterSessionBind(sessionId, PRE_BIND_DRAIN_MEMBERSHIP_HEAD_FACT_TYPES)
                AcceptBindDrainAttribution.ifActive(
                    stage = "FINALIZE_PEER_MEDIA_KEY_EPOCH",
                    obligation = AcceptBindDrainAttribution.Obligation.MEDIA_WIRING,
                ) {
                    finalizePeerMediaKeyEpochConsumption(sessionId)
                } ?: finalizePeerMediaKeyEpochConsumption(sessionId)
                AcceptBindDrainAttribution.ifActive(
                    stage = "CREATION_WIRE_APPLIED",
                    obligation = AcceptBindDrainAttribution.Obligation.MEDIA_WIRING,
                ) {
                    memberBindingMaterializer?.onCreationWireApplied(sessionId)
                } ?: memberBindingMaterializer?.onCreationWireApplied(sessionId)
            }
            Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION ->
                moduleId?.let { id ->
                    ConferenceSessionMediaCoordinatorDelegate.onConferenceMemberReplaced(sessionId, id)
                    memberBindingMaterializer?.onSourceDeclarationWireApplied(sessionId, id)
                        ?: if (id in sessionBinding.mediaConnectedModules) {
                            ConferenceSessionMediaCoordinatorDelegate.onConferenceMemberMediaReady(sessionId, id)
                        } else {
                            Unit
                        }
                    if (
                        id != localModuleId() &&
                        publishOutcome == ControlFactPublishOutcome.ACCEPTED
                    ) {
                        onPeerSourceDeclarationWireApplied?.invoke(sessionId, id)
                    }
                }
        }
    }

    private fun replaySessionStarted(
        sessionId: String,
        sessionBinding: MeetingProfile01ConferenceSessionIndex.Binding,
        membershipVersionForRead: Long,
    ) {
        Profile01ShadowSessionReplay.replaySessionStarted(
            sessionId = sessionId,
            channelId = sessionBinding.channelId,
            membershipVersionForRead = membershipVersionForRead,
        )
    }

    private fun decodeSignedFactPayload(payload: String): ByteArray? =
        runCatching {
            val trimmed = payload.trim()
            if (trimmed.isEmpty()) return null
            val bytes = Base64.getDecoder().decode(trimmed)
            if (bytes.isEmpty() || bytes.size > Profile01WireConstants.MAX_SIGNED_FACT_BYTES) null else bytes
        }.getOrNull()

    fun currentMembershipGenerationForSession(sessionId: String): Profile01MembershipGeneration? {
        val conferenceId = sessionIndex.conferenceIdForSession(sessionId) ?: return null
        return ingress.currentMembershipGeneration(conferenceId)
    }

    fun isCurrentHeadSupplementInstalled(
        sessionId: String,
        conferenceIdHex: String? = sessionIndex.conferenceIdForSession(sessionId),
        expectedMediaKeyEpoch: Long? = null,
    ): Boolean {
        val conferenceId = conferenceIdHex ?: return false
        val generation = ingress.currentMembershipGeneration(conferenceId) ?: return false
        if (expectedMediaKeyEpoch != null && generation.mediaKeyEpoch != expectedMediaKeyEpoch) {
            return false
        }
        val bound = sessionIndex.conferenceIdForSession(sessionId)
        if (bound != null && bound != conferenceId) {
            return false
        }
        return supplementRegistry.lookup(generation.conferenceId, generation.mediaKeyEpoch) != null
    }

}

private val PRE_BIND_DRAIN_SESSION_BIND_FACT_TYPES: Set<Int> =
    setOf(
        Profile01WireConstants.FACT_TYPE_CREATION,
        Profile01WireConstants.FACT_TYPE_MEMBERSHIP,
    )

private val PRE_BIND_DRAIN_MEMBERSHIP_HEAD_FACT_TYPES: Set<Int> =
    setOf(Profile01WireConstants.FACT_TYPE_MEDIA_KEY_PACKAGE)

private val PRE_BIND_DRAIN_SOURCE_FACT_TYPES: Set<Int> =
    setOf(Profile01WireConstants.FACT_TYPE_SOURCE_DECLARATION)

enum class WireIngressOutcome {
    APPLIED,
    INCOMPLETE_PENDING,
    REJECTED_DECODE,
    REJECTED_VERIFY,
    REJECTED_PUBLISH,
    REJECTED_STALE,
    REJECTED_UNSUPPORTED,
    DEFERRED_NO_SESSION,
    DEFERRED_NO_SESSION_RETAINED,
    PRE_BIND_NOT_RETAINED,
    SHADOW_DISABLED,
    SHADOW_FAILED,
}

data class SessionBindDrainOutcome(
    val applied: Int,
    val rejected: Int,
    val fenced: Int,
)

class MeetingProfile01FactWireObservability {
    private val outcomeCounts = java.util.concurrent.ConcurrentHashMap<String, AtomicLong>()
    private val lastEvents = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val failures = AtomicLong()

    fun record(
        outcome: WireIngressOutcome,
        sessionId: String,
        factType: Int?,
        detail: String? = null,
    ) {
        outcomeCounts.getOrPut(outcome.name) { AtomicLong() }.incrementAndGet()
        val key = "$sessionId:${factType ?: "-"}"
        lastEvents[key] =
            if (detail != null) {
                "${outcome.name}:$detail"
            } else {
                outcome.name
            }
        logInfo("WIRE_INGRESS session=$sessionId factType=$factType outcome=$outcome detail=$detail")
    }

    fun recordMediaKeyAwaitingMembership(
        sessionId: String,
        reason: String,
    ) {
        logInfo(
            "PROFILE01_MEDIA_KEY_PENDING_QUEUED session=$sessionId reason=$reason",
        )
    }

    fun recordMediaKeyPendingRetry(
        sessionId: String,
        attempt: Int,
    ) {
        logInfo("PROFILE01_MEDIA_KEY_PENDING_RETRY session=$sessionId attempt=$attempt")
    }

    fun recordMediaKeyPendingApplied(sessionId: String) {
        logInfo("PROFILE01_MEDIA_KEY_PENDING_APPLIED session=$sessionId")
    }

    fun recordMediaKeyPendingDropped(
        sessionId: String,
        reason: String,
    ) {
        logInfo("PROFILE01_MEDIA_KEY_PENDING_DROPPED session=$sessionId reason=$reason")
    }

    fun recordMembershipPendingQueued(
        sessionId: String,
        factType: Int,
    ) {
        logInfo(
            "PROFILE01_MEMBERSHIP_PENDING_QUEUED session=$sessionId factType=$factType " +
                "reason=AWAIT_CREATION",
        )
    }

    fun recordMembershipPendingReplay(
        sessionId: String,
        count: Int,
    ) {
        logInfo("PROFILE01_MEMBERSHIP_PENDING_REPLAY session=$sessionId count=$count")
    }

    fun recordMembershipPendingDropped(
        sessionId: String,
        reason: String,
    ) {
        logInfo("PROFILE01_MEMBERSHIP_PENDING_DROPPED session=$sessionId reason=$reason")
    }

    fun recordPeerReplayDeferredNoSupplement(
        sessionId: String,
        mediaKeyEpoch: Long,
    ) {
        logInfo(
            "PROFILE01_PEER_REPLAY_DEFERRED_NO_SUPPLEMENT session=$sessionId mediaKeyEpoch=$mediaKeyEpoch",
        )
    }

    fun recordMembershipHeadFastRecoveryScheduled(
        sessionId: String,
        attempt: Int,
    ) {
        logInfo(
            "PROFILE01_MEMBERSHIP_HEAD_FAST_RECOVERY_SCHEDULED session=$sessionId attempt=$attempt",
        )
    }

    fun recordMembershipHeadFastRecoveryTick(
        sessionId: String,
        attempt: Int,
    ) {
        logInfo(
            "PROFILE01_MEMBERSHIP_HEAD_FAST_RECOVERY_TICK session=$sessionId attempt=$attempt",
        )
    }

    fun recordPreBindNotRetained(
        sessionId: String,
        factType: Int,
        reason: String,
    ) {
        outcomeCounts.getOrPut(WireIngressOutcome.PRE_BIND_NOT_RETAINED.name) { AtomicLong() }.incrementAndGet()
        val key = "$sessionId:$factType"
        lastEvents[key] = "${WireIngressOutcome.PRE_BIND_NOT_RETAINED.name}:$reason"
        logInfo("PRE_BIND_NOT_RETAINED session=$sessionId factType=$factType reason=$reason")
    }

    fun recordFailed(
        sessionId: String,
        factType: Int,
        error: Throwable,
    ) {
        failures.incrementAndGet()
        lastEvents["$sessionId:$factType"] = "SHADOW_FAILED:${error.javaClass.simpleName}"
        logWarn("WIRE_INGRESS_FAILED session=$sessionId factType=$factType: ${error.message}", error)
    }

    fun snapshot(): Map<String, Any> =
        mapOf(
            "evidenceScope" to MeetingProductMediaShadow.EVIDENCE_SCOPE,
            "outcomeCounts" to outcomeCounts.mapValues { it.value.get() },
            "failureCount" to failures.get(),
            "recentEvents" to lastEvents.toMap(),
        )

    private fun logInfo(message: String) {
        try {
            android.util.Log.i(MeetingProductMediaShadow.LOG_TAG, message)
        } catch (_: Throwable) {
        }
    }

    private fun logWarn(
        message: String,
        error: Throwable? = null,
    ) {
        try {
            if (error != null) {
                android.util.Log.w(MeetingProductMediaShadow.LOG_TAG, message, error)
            } else {
                android.util.Log.w(MeetingProductMediaShadow.LOG_TAG, message)
            }
        } catch (_: Throwable) {
        }
    }
}
