package com.talkback.core.media

import com.talkback.core.qos.IceConnectivity
import com.talkback.core.webrtc.FactoryHit
import com.talkback.core.webrtc.MediaBearerScope
import com.talkback.core.webrtc.ModuleMediaEngineFactory
import com.talkback.core.webrtc.WebRtcAudioEngine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * RO-M2a: session-bound mesh media lifecycle. Generation names one PC identity, not a
 * monotonic counter of requestEngine calls.
 * GROUP → GROUP and CONFERENCE → CONFERENCE reuse a live PC without a generation bump.
 * GROUP → CONFERENCE must not reuse a live GROUP PeerConnection (ADR-0017 / KPI MEDIA_SESSION_REUSE=0).
 * CONFERENCE → CONFERENCE also covers CONNECTED/CHECKING/DISCONNECTED/FAILED (ADR-0018).
 */
class MediaSessionManager(
    private val factory: ModuleMediaEngineFactory,
    private val onScopedMeshIce: ((MediaBearerScope, String, String) -> Unit)? = null,
    private val closedWaitTimeoutMs: Long = 3_000L,
    private val pollIntervalMs: Long = 10L,
    private val sleeper: (Long) -> Unit = { ms -> if (ms > 0) Thread.sleep(ms) },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val engineOwnershipGate: EngineOwnershipGate = EngineOwnershipGate(),
    private val releaseWatchdogCompleteMs: Long = 8_000L,
    private val releaseWatchdogScheduler: ReleaseWatchdogScheduler = DEFAULT_RELEASE_WATCHDOG_SCHEDULER
) {
    private data class Entry(
        val moduleId: String,
        val engine: WebRtcAudioEngine,
        val scope: MediaBearerScope,
        var lifecycle: MediaLifecycle,
        var iceState: String,
        val generation: Long,
        val sessionId: String? = null,
    )

    /**
     * Identity of one native release, assigned when that release is queued and never reused.
     * A conference close binds its transaction to this operation instead of to the peer.
     */
    private class PhysicalReleaseOperation(
        val operationId: Long,
        val physicalOrigin: String,
    ) {
        @Volatile var closeGeneration: Long? = null
        @Volatile var retired: Boolean = false
    }

    private data class PendingEngineRequest(
        val scope: MediaBearerScope,
        val origin: String,
        val sessionId: String?,
        val intent: EngineRequestIntent,
        val onReady: (WebRtcAudioEngine) -> Unit,
        val onFailed: (() -> Unit)? = null,
        val acceptTicket: Long? = null,
        val groupStillNeeded: (() -> Boolean)? = null,
        val terminal: java.util.concurrent.atomic.AtomicBoolean =
            java.util.concurrent.atomic.AtomicBoolean(false),
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val generationByModule = ConcurrentHashMap<String, Long>()
    private val deliveredEngineCounts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val pendingClosed = ConcurrentHashMap.newKeySet<String>()
    private val releaseInFlight = ConcurrentHashMap.newKeySet<String>()
    private val releaseOriginByModule = ConcurrentHashMap<String, String>()
    private val pendingEngineRequests = ConcurrentHashMap<String, MutableList<PendingEngineRequest>>()
    private val pendingReleaseCompletions = ConcurrentHashMap<String, MutableList<() -> Unit>>()
    private val nextReleaseOperationId = java.util.concurrent.atomic.AtomicLong(1L)
    private val releaseOperations = ConcurrentHashMap<Long, PhysicalReleaseOperation>()
    private val inFlightOperationId = ConcurrentHashMap<String, Long>()
    private val releaseTransactions = ConcurrentHashMap<String, ReleaseTransactionLatch>()
    private val releaseWatchdogGeneration = ConcurrentHashMap<String, Long>()
    @Volatile
    private var asyncRelease: MeshMediaAsyncRelease? = null
    @Volatile
    private var coordinatorDeferral: MeshMediaCoordinatorDeferral? = null
    @Volatile
    private var activeHangupBarrier: HangupMediaBarrier? = null
    @Volatile
    private var createContinuationEligibility: CreateContinuationEligibility? = null
    @Volatile
    private var acceptContinuationEligibility: AcceptContinuationEligibility? = null
    @Volatile
    private var reuseViolations = 0
    @Volatile
    private var holdDeferredContinuationProvisionForTest = false
    private val heldDeferredContinuationProvisions = java.util.ArrayDeque<() -> Unit>()

    fun installCreateContinuationEligibility(eligibility: CreateContinuationEligibility) {
        createContinuationEligibility = eligibility
    }

    fun installAcceptContinuationEligibility(eligibility: AcceptContinuationEligibility) {
        acceptContinuationEligibility = eligibility
    }

    fun installAsyncMeshMediaRelease(release: MeshMediaAsyncRelease) {
        asyncRelease = release
    }

    fun installMeshMediaCoordinatorDeferral(deferral: MeshMediaCoordinatorDeferral) {
        coordinatorDeferral = deferral
    }

    fun registerHangupMediaBarrier(moduleIds: Collection<String>, onComplete: (allSucceeded: Boolean) -> Unit) {
        if (moduleIds.isEmpty()) {
            val complete = { onComplete(true) }
            val deferral = coordinatorDeferral
            if (deferral != null) {
                deferral.afterCurrentCoordinatorTurn(complete)
            } else {
                complete()
            }
            return
        }
        activeHangupBarrier = HangupMediaBarrier(moduleIds, onComplete)
    }

    fun create(moduleId: String, scope: MediaBearerScope): WebRtcAudioEngine {
        var ready: WebRtcAudioEngine? = null
        requestEngine(moduleId, scope, sessionId = null, onReady = { engine -> ready = engine })
        return ready ?: error("Synchronous mesh engine create pending async release for $moduleId")
    }

    fun requestEngine(
        moduleId: String,
        scope: MediaBearerScope,
        sessionId: String?,
        onReady: (WebRtcAudioEngine) -> Unit,
        onFailed: (() -> Unit)? = null,
        intent: EngineRequestIntent = EngineRequestIntent.DEFAULT,
        acceptTicket: Long? = null,
        groupStillNeeded: (() -> Boolean)? = null,
    ) {
        val existing = entries[moduleId]
        if (scope == MediaBearerScope.VIDEO) {
            onFailed?.invoke()
            return
        }
        if (existing != null && shouldReuseLivePeerConnection(existing, scope)) {
            onReady(existing.engine)
            return
        }
        if (existing != null && !IceConnectivity.isClosed(existing.iceState)) {
            reuseViolations++
            MediaObservabilityLog.mediaSessionReuse(
                moduleId = moduleId,
                previousScope = existing.scope,
                requestedScope = scope,
                generation = existing.generation
            )
            val conferenceEntry = existing.scope == MediaBearerScope.CONFERENCE
            if (!engineOwnershipGate.mayGroupMutateEngine(moduleId, conferenceEntry)) {
                queuePendingEngineRequest(
                    moduleId, scope, sessionId, intent, onReady, "mediaSessionReuse", onFailed, acceptTicket, groupStillNeeded
                )
                logOwnershipDeferred(moduleId, "mediaSessionReuse")
                engineOwnershipGate.deferGroupAction(moduleId) {
                    entries.remove(moduleId)
                    startGroupReuseRelease(moduleId, sessionId, scope, onReady)
                }
                return
            }
            entries.remove(moduleId)
            if (asyncRelease != null) {
                queuePendingEngineRequest(
                    moduleId, scope, sessionId, intent, onReady, "mediaSessionReuse", onFailed, acceptTicket, groupStillNeeded
                )
                startGroupReuseRelease(moduleId, sessionId, scope, onReady)
                return
            }
            closeSync(moduleId, existing)
            awaitClosed(setOf(moduleId))
            factory.release(moduleId)
            deliverProvisionedEngine(
                moduleId, scope, "mediaSessionReuse", sessionId, onReady, intent, acceptTicket, onFailed
            )
            return
        }
        if (releaseInFlight.contains(moduleId)) {
            queuePendingEngineRequest(
                moduleId, scope, sessionId, intent, onReady, "releaseInFlight", onFailed, acceptTicket, groupStillNeeded
            )
            return
        }
        if (scope == MediaBearerScope.GROUP &&
            !engineOwnershipGate.mayGroupMutateEngine(moduleId, hasActiveConferenceEntry = false)
        ) {
            queuePendingEngineRequest(
                moduleId, scope, sessionId, intent, onReady, "ownershipBarrier", onFailed, acceptTicket, groupStillNeeded
            )
            logOwnershipDeferred(moduleId, "requestEngine")
            engineOwnershipGate.deferGroupAction(moduleId) {
                if (asyncRelease != null) {
                    beginAsyncFactoryRelease(moduleId, sessionId, "mediaSessionProvision") { }
                } else {
                    factory.release(moduleId)
                    deliverProvisionedEngine(
                        moduleId, scope, "requestEngine", sessionId, onReady, intent, acceptTicket, onFailed
                    )
                }
            }
            return
        }
        if (asyncRelease != null) {
            queuePendingEngineRequest(
                moduleId, scope, sessionId, intent, onReady, "requestEngine", onFailed, acceptTicket, groupStillNeeded
            )
            beginAsyncFactoryRelease(moduleId, sessionId, "mediaSessionProvision") { }
            return
        }
        factory.release(moduleId)
        deliverProvisionedEngine(
            moduleId, scope, "requestEngine", sessionId, onReady, intent, acceptTicket, onFailed
        )
    }

    fun close(moduleId: String, sessionId: String? = null) {
        val entry = entries.remove(moduleId)
        if (entry?.scope == MediaBearerScope.CONFERENCE) {
            engineOwnershipGate.beginConferenceRelease(moduleId)
        }
        if (asyncRelease != null) {
            beginAsyncFactoryRelease(moduleId, sessionId, "mediaSessionClose") {
                entry?.let {
                    logLifecycle(it.copy(iceState = "CLOSED", lifecycle = MediaLifecycle.IDLE))
                }
            }
            return
        }
        closeSync(moduleId, entry)
    }

    /**
     * A0.4 Release Admission: submit conference release transaction immediately on coordinator.
     */
    fun admitConferenceRelease(moduleId: String, sessionId: String?, origin: String) {
        MediaObservabilityLog.mediaReleaseRequested(moduleId, origin)
        val entry = entries[moduleId]
        if (entry?.scope == MediaBearerScope.CONFERENCE) {
            entries.remove(moduleId)
            engineOwnershipGate.beginConferenceRelease(moduleId)
        } else if (entry != null) {
            entries.remove(moduleId)
            engineOwnershipGate.beginConferenceRelease(moduleId)
        } else {
            engineOwnershipGate.beginConferenceRelease(moduleId)
        }
        if (asyncRelease != null) {
            beginAsyncFactoryRelease(moduleId, sessionId, "mediaSessionClose") { }
            return
        }
        closeSync(moduleId, entry)
    }

    fun resetAll(moduleIds: Collection<String>, channelId: String? = null): MediaBarrierResult {
        val targets = moduleIds.toSet()
        targets.forEach { close(it) }
        val unresolved = if (asyncRelease != null) {
            targets.filter { releaseInFlight.contains(it) || pendingClosed.contains(it) }
        } else {
            awaitClosed(targets)
        }
        MediaObservabilityLog.mediaBarrierComplete(
            moduleCount = targets.size,
            unresolvedCount = unresolved.size,
            channelId = channelId
        )
        return MediaBarrierResult(targets.size, unresolved)
    }

    fun getState(moduleId: String): MediaSessionState? {
        val entry = entries[moduleId] ?: return null
        return MediaSessionState(
            moduleId = moduleId,
            scope = entry.scope,
            lifecycle = entry.lifecycle,
            iceState = entry.iceState,
            generation = entry.generation
        )
    }

    fun getEngine(moduleId: String): WebRtcAudioEngine? = entries[moduleId]?.engine

    fun abortPendingNegotiation() {
        entries.values.forEach { it.engine.abortPendingNegotiation() }
    }

    /** Abort only the listed peer engines; leave others (e.g. a newer admission) untouched. */
    fun abortPendingNegotiation(moduleIds: Collection<String>) {
        if (moduleIds.isEmpty()) return
        moduleIds.forEach { id -> entries[id]?.engine?.abortPendingNegotiation() }
    }

    /** Native ICE may arrive during release or wait in the queue across PC replacement. */
    internal fun onEngineIceStateChanged(moduleId: String, iceState: String, source: WebRtcAudioEngine) {
        val origin = entries[moduleId] ?: return
        if (origin.engine !== source) return
        runOnCoordinatorTurn {
            if (entries[moduleId] !== origin) return@runOnCoordinatorTurn
            onIceStateChanged(moduleId, iceState)
        }
    }

    fun onIceStateChanged(moduleId: String, iceState: String) {
        val entry = entries[moduleId] ?: run {
            if (IceConnectivity.isClosed(iceState)) {
                pendingClosed.remove(moduleId)
            }
            return
        }
        entry.iceState = iceState
        entry.lifecycle = lifecycleFromIce(iceState, entry.lifecycle)
        if (IceConnectivity.isClosed(iceState)) {
            pendingClosed.remove(moduleId)
        }
        logLifecycle(entry)
        onScopedMeshIce?.invoke(entry.scope, moduleId, iceState)
    }

    fun mediaSessionReuseCount(): Int = reuseViolations

    fun activeModuleIds(): Set<String> = entries.keys.toSet()

    fun closeAll() {
        entries.keys.toList().forEach { close(it) }
        if (asyncRelease == null) {
            factory.releaseAll()
        }
    }

    internal fun pendingClosedModules(): Set<String> = pendingClosed.toSet()

    internal fun releaseInFlightModules(): Set<String> = releaseInFlight.toSet()

    /** Desk gate: fail the in-flight release the same way the 8s watchdog does, without sleeping. */
    internal fun testFireReleaseWatchdog(moduleId: String): Boolean {
        val generation = releaseWatchdogGeneration[moduleId] ?: return false
        if (!releaseInFlight.contains(moduleId)) return false
        val operation = inFlightOperationId[moduleId]?.let { releaseOperations[it] }
        val origin = when {
            operation?.closeGeneration == generation -> "mediaSessionClose"
            else -> releaseOriginByModule[moduleId] ?: return false
        }
        preemptHungRelease(moduleId, origin, generation)
        return true
    }

    internal fun testHoldDeferredContinuationProvision(hold: Boolean) {
        holdDeferredContinuationProvisionForTest = hold
    }

    internal fun testHeldDeferredContinuationCount(): Int = heldDeferredContinuationProvisions.size

    internal fun testReleaseNextDeferredContinuation(): Boolean {
        val next = heldDeferredContinuationProvisions.pollFirst() ?: return false
        next()
        return true
    }

    internal fun testReleaseWatchdogGeneration(moduleId: String): Long? =
        releaseWatchdogGeneration[moduleId]

    internal fun testDeliveredEngineCount(moduleId: String): Int =
        deliveredEngineCounts[moduleId]?.get() ?: 0

    fun conferenceEntrySessionId(moduleId: String): String? =
        entries[moduleId]?.takeIf { it.scope == MediaBearerScope.CONFERENCE }?.sessionId

    fun recoverFailedConferenceOwnership(moduleId: String): Long? =
        engineOwnershipGate.recoverFailedForNewAttempt(moduleId)

    internal fun engineOwnershipGateForTest(): EngineOwnershipGate = engineOwnershipGate

    private fun startGroupReuseRelease(
        moduleId: String,
        sessionId: String?,
        scope: MediaBearerScope,
        onReady: (WebRtcAudioEngine) -> Unit
    ) {
        beginAsyncFactoryRelease(moduleId, sessionId, "mediaSessionReuse") { }
    }

    private fun closeSync(moduleId: String, entry: Entry?) {
        pendingClosed.add(moduleId)
        factory.release(moduleId)
        if (entry == null || IceConnectivity.isClosed(entry.engine.iceConnectionState())) {
            pendingClosed.remove(moduleId)
        }
        entry?.let {
            logLifecycle(it.copy(iceState = "CLOSED", lifecycle = MediaLifecycle.IDLE))
        }
    }

    private fun beginAsyncFactoryRelease(
        moduleId: String,
        sessionId: String?,
        origin: String,
        onComplete: () -> Unit
    ) {
        if (origin == "mediaSessionReuse" &&
            !engineOwnershipGate.mayGroupMutateEngine(moduleId, hasActiveConferenceEntry = false)
        ) {
            logOwnershipDeferred(moduleId, origin)
            engineOwnershipGate.deferGroupAction(moduleId) {
                beginAsyncFactoryRelease(moduleId, sessionId, origin, onComplete)
            }
            return
        }
        val ownedEngine = factory.get(moduleId)
        val release = asyncRelease ?: run {
            if (origin == "mediaSessionClose") {
                engineOwnershipGate.beginConferenceRelease(moduleId)
            }
            factory.releaseIfSame(moduleId, ownedEngine)
            completeReleaseTerminal(moduleId, origin, success = true)
            onComplete()
            return
        }
        if (!releaseInFlight.add(moduleId)) {
            if (origin == "mediaSessionClose") {
                ensureCloseTransactionForInFlightRelease(moduleId)
            }
            queueReleaseCompletion(moduleId, onComplete)
            return
        }
        releaseOriginByModule[moduleId] = origin
        pendingClosed.add(moduleId)
        MediaObservabilityLog.mediaReleaseScheduled(moduleId, origin)
        val operation = PhysicalReleaseOperation(
            operationId = nextReleaseOperationId.getAndIncrement(),
            physicalOrigin = origin,
        )
        releaseOperations[operation.operationId] = operation
        inFlightOperationId[moduleId] = operation.operationId
        if (origin == "mediaSessionClose") {
            bindCloseTransaction(moduleId, operation)
        }
        release.release(
            moduleId = moduleId,
            sessionId = sessionId,
            origin = origin,
            releaseAction = { factory.releaseIfSame(moduleId, ownedEngine) },
            onReleased = { success ->
                handlePhysicalReleaseCallback(moduleId, operation.operationId, success, onComplete)
            }
        )
    }

    private fun beginConferenceReleaseTransaction(moduleId: String, origin: String): Long {
        val generation = (releaseWatchdogGeneration[moduleId] ?: 0L) + 1L
        releaseWatchdogGeneration[moduleId] = generation
        releaseTransactions[moduleId] = ReleaseTransactionLatch(generation)
        engineOwnershipGate.assignReleaseGeneration(moduleId, generation)
        releaseWatchdogScheduler.schedule(releaseWatchdogCompleteMs) {
            runOnCoordinatorTurn {
                maybePreemptHungRelease(moduleId, origin, generation)
            }
        }
        return generation
    }

    /**
     * A conference close that arrives while a physical release is in flight does not start a second
     * native release. The close transaction is bound to that release's operation id. The callback
     * captured the same id when the release was queued, so a later close on this peer cannot be
     * claimed by the older callback.
     */
    private fun ensureCloseTransactionForInFlightRelease(moduleId: String) {
        val operationId = inFlightOperationId[moduleId] ?: return
        val operation = releaseOperations[operationId] ?: return
        bindCloseTransaction(moduleId, operation)
    }

    private fun bindCloseTransaction(moduleId: String, operation: PhysicalReleaseOperation) {
        if (operation.retired || operation.closeGeneration != null) return
        if (engineOwnershipGate.stateSnapshot(moduleId)?.second != EngineOwnershipGate.State.RELEASING) {
            engineOwnershipGate.beginConferenceRelease(moduleId)
        }
        operation.closeGeneration = beginConferenceReleaseTransaction(moduleId, "mediaSessionClose")
    }

    private fun maybePreemptHungRelease(moduleId: String, origin: String, generation: Long) {
        if (releaseWatchdogGeneration[moduleId] != generation) return
        val latch = releaseTransactions[moduleId] ?: return
        if (!latch.isRunning()) return
        if (latch.generation != generation) return
        if (!releaseInFlight.contains(moduleId)) return
        preemptHungRelease(moduleId, origin, generation)
    }

    private fun preemptHungRelease(moduleId: String, origin: String, generation: Long) {
        if (releaseWatchdogGeneration[moduleId] != generation) return
        val latch = releaseTransactions[moduleId] ?: return
        if (latch.generation != generation) return
        if (!latch.markFailedIfRunning()) return
        invalidateReleaseWatchdog(moduleId)
        MediaObservabilityLog.mediaReleaseFailed(
            moduleId,
            origin,
            ReleaseWatchdogContracts.CAUSE_HUNG_RUNTIME
        )
        failQueuedAcceptContinuations(moduleId)
        val currentOperation = inFlightOperationId[moduleId]?.let { releaseOperations[it] }
        if (currentOperation != null && currentOperation.closeGeneration == generation) {
            retirePhysicalRelease(moduleId, currentOperation)
        }
        clearReleaseRuntimeState(moduleId)
        completeReleaseTerminal(moduleId, origin, success = false)
        pendingReleaseCompletions.remove(moduleId)?.forEach { it() }
    }

    /**
     * The callback carries the operation id captured when the physical release was queued.
     * Ownership is checked before any gate, queue, or successor transaction is touched.
     * After the watchdog retires an operation, that id can never terminalize a later release.
     */
    private fun handlePhysicalReleaseCallback(
        moduleId: String,
        operationId: Long,
        success: Boolean,
        onComplete: () -> Unit,
    ) {
        val operation = releaseOperations[operationId]
        if (!callbackOwnsPhysicalRelease(moduleId, operationId, operation)) {
            if (operation != null) {
                operation.retired = true
                releaseOperations.remove(operationId)
            }
            MediaObservabilityLog.mediaReleaseLateCompletion(
                moduleId,
                operation?.physicalOrigin ?: "released",
            )
            onComplete()
            return
        }
        val closeGeneration = operation!!.closeGeneration
        if (closeGeneration != null) {
            handleBoundCloseCallback(moduleId, operation, closeGeneration, success, onComplete)
            return
        }
        retirePhysicalRelease(moduleId, operation)
        if (success) {
            MediaObservabilityLog.mediaReleased(moduleId, operation.physicalOrigin)
            completeAsyncFactoryRelease(moduleId, operation.physicalOrigin, onComplete)
        } else {
            MediaObservabilityLog.mediaReleaseFailed(moduleId, operation.physicalOrigin)
            completeAsyncFactoryReleaseFailed(moduleId, operation.physicalOrigin, onComplete)
        }
    }

    private fun callbackOwnsPhysicalRelease(
        moduleId: String,
        operationId: Long,
        operation: PhysicalReleaseOperation?,
    ): Boolean {
        if (operation == null || operation.retired) return false
        if (inFlightOperationId[moduleId] != operationId) return false
        return releaseInFlight.contains(moduleId)
    }

    private fun handleBoundCloseCallback(
        moduleId: String,
        operation: PhysicalReleaseOperation,
        closeGeneration: Long,
        success: Boolean,
        onComplete: () -> Unit,
    ) {
        val latch = releaseTransactions[moduleId]
        if (latch == null || latch.generation != closeGeneration || !latch.isRunning()) {
            MediaObservabilityLog.mediaReleaseLateCompletion(moduleId, "mediaSessionClose")
            onComplete()
            return
        }
        if (success) {
            if (!latch.markReleasedIfRunning()) {
                MediaObservabilityLog.mediaReleaseLateCompletion(moduleId, "mediaSessionClose")
                onComplete()
                return
            }
        } else if (!latch.markFailedIfRunning()) {
            MediaObservabilityLog.mediaReleaseLateCompletion(moduleId, "mediaSessionClose")
            onComplete()
            return
        }
        retirePhysicalRelease(moduleId, operation)
        invalidateReleaseWatchdog(moduleId)
        releaseTransactions.remove(moduleId, latch)
        if (success) {
            MediaObservabilityLog.mediaReleased(moduleId, "mediaSessionClose")
            completeAsyncFactoryRelease(moduleId, "mediaSessionClose", onComplete)
        } else {
            MediaObservabilityLog.mediaReleaseFailed(moduleId, "mediaSessionClose")
            completeAsyncFactoryReleaseFailed(moduleId, "mediaSessionClose", onComplete)
        }
    }

    private fun retirePhysicalRelease(moduleId: String, operation: PhysicalReleaseOperation) {
        operation.retired = true
        releaseOperations.remove(operation.operationId)
        inFlightOperationId.remove(moduleId, operation.operationId)
    }

    private fun clearReleaseRuntimeState(moduleId: String) {
        releaseInFlight.remove(moduleId)
        releaseOriginByModule.remove(moduleId)
        pendingClosed.remove(moduleId)
    }

    private fun invalidateReleaseWatchdog(moduleId: String) {
        releaseWatchdogGeneration.computeIfPresent(moduleId) { _, generation -> generation + 1L }
    }

    private fun runOnCoordinatorTurn(block: () -> Unit) {
        val deferral = coordinatorDeferral
        if (deferral != null) {
            deferral.afterCurrentCoordinatorTurn(block)
        } else {
            block()
        }
    }

    private fun queueReleaseCompletion(moduleId: String, onComplete: () -> Unit) {
        pendingReleaseCompletions.computeIfAbsent(moduleId) { mutableListOf() }.add(onComplete)
    }

    private fun completeAsyncFactoryRelease(moduleId: String, origin: String, onComplete: () -> Unit) {
        releaseInFlight.remove(moduleId)
        releaseOriginByModule.remove(moduleId)
        pendingClosed.remove(moduleId)
        completeReleaseTerminal(moduleId, origin, success = true)
        onComplete()
        val completions = pendingReleaseCompletions.remove(moduleId).orEmpty()
        completions.forEach { it() }
        if (origin != "mediaSessionClose") {
            scheduleDeferredProvision(moduleId)
        } else {
            scheduleGroupReleaseInFlightPendingDrainAfterClose(moduleId)
            scheduleCreateContinuationDrainAfterClose(moduleId)
            scheduleAcceptContinuationDrainAfterClose(moduleId)
        }
    }

    private fun completeAsyncFactoryReleaseFailed(moduleId: String, origin: String, onComplete: () -> Unit) {
        releaseInFlight.remove(moduleId)
        releaseOriginByModule.remove(moduleId)
        pendingClosed.remove(moduleId)
        completeReleaseTerminal(moduleId, origin, success = false)
        onComplete()
        pendingReleaseCompletions.remove(moduleId)?.forEach { it() }
        val pending = pendingEngineRequests.remove(moduleId).orEmpty()
        pending.forEach { request ->
            MediaObservabilityLog.mediaProvisionFailed(
                moduleId,
                request.scope,
                request.origin
            )
            request.onFailed?.invoke()
        }
    }

    private fun completeReleaseTerminal(moduleId: String, origin: String, success: Boolean) {
        if (origin == "mediaSessionClose") {
            engineOwnershipGate.completeConferenceRelease(moduleId, success)
            activeHangupBarrier?.onModuleTerminal(moduleId, success)
        }
    }

    private fun scheduleDeferredProvision(moduleId: String) {
        if (!engineOwnershipGate.mayProvisionAfterRelease(moduleId)) return
        val pending = pendingEngineRequests.remove(moduleId).orEmpty()
        if (pending.isEmpty()) return
        MediaObservabilityLog.mediaPendingDrain(
            moduleId,
            pending.map { it.scope to it.origin }
        )
        engineOwnershipGate.consumeReleaseBarrier(moduleId)
        runDeferredProvision(moduleId, pending)
    }

    /**
     * After [mediaSessionClose], drain only GROUP requests queued while release was in flight.
     * Preserves hangup stacking for CONFERENCE pending (see m03-host-pc-generation RCA).
     */
    private fun scheduleGroupReleaseInFlightPendingDrainAfterClose(moduleId: String) {
        if (!engineOwnershipGate.mayProvisionAfterRelease(moduleId)) return
        val pending = pendingEngineRequests[moduleId] ?: return
        val drainable =
            pending.filter {
                it.origin == "releaseInFlight" && it.scope == MediaBearerScope.GROUP
            }
        if (drainable.isEmpty()) return
        pending.removeAll { it.origin == "releaseInFlight" && it.scope == MediaBearerScope.GROUP }
        if (pending.isEmpty()) {
            pendingEngineRequests.remove(moduleId)
        }
        MediaObservabilityLog.mediaPendingDrain(
            moduleId,
            drainable.map { it.scope to it.origin }
        )
        engineOwnershipGate.consumeReleaseBarrier(moduleId)
        runDeferredProvision(moduleId, drainable)
    }

    private fun runDeferredProvision(
        moduleId: String,
        pending: List<PendingEngineRequest>,
    ) {
        val (toProvision, supersededConference) = coalesceConferenceProvisionPending(pending)
        if (supersededConference.isNotEmpty()) {
            MediaObservabilityLog.mediaConferenceProvisionSuperseded(
                moduleId = moduleId,
                supersededCount = supersededConference.size,
                winnerOrigin = toProvision.lastOrNull { it.scope == MediaBearerScope.CONFERENCE }?.origin
                    ?: "NONE",
            )
            supersededConference.forEach { request ->
                MediaObservabilityLog.mediaProvisionFailed(
                    moduleId,
                    request.scope,
                    request.origin,
                )
                request.onFailed?.invoke()
            }
        }
        val provision = {
            deliverCoalescedProvisions(moduleId, toProvision)
        }
        val deferral = coordinatorDeferral
        if (deferral != null) {
            deferral.afterCurrentCoordinatorTurn(provision)
        } else {
            provision()
        }
    }

    private fun continuationStillEligible(moduleId: String, request: PendingEngineRequest): Boolean {
        val sessionId = request.sessionId
        return when (request.intent) {
            EngineRequestIntent.ACCEPT_CONTINUATION ->
                acceptContinuationEligibility?.isEligible(sessionId, moduleId, request.acceptTicket) == true
            EngineRequestIntent.CREATE_CONTINUATION ->
                createContinuationEligibility?.isEligible(sessionId, moduleId) == true
            EngineRequestIntent.DEFAULT -> true
        }
    }

    private fun failQueuedAcceptContinuations(moduleId: String) {
        val pending = pendingEngineRequests[moduleId] ?: return
        val accept = pending.filter { it.intent == EngineRequestIntent.ACCEPT_CONTINUATION }
        if (accept.isEmpty()) return
        pending.removeAll(accept.toSet())
        if (pending.isEmpty()) {
            pendingEngineRequests.remove(moduleId)
        }
        accept.forEach { request -> notifyAcceptContinuationFailed(moduleId, request) }
    }

    private fun notifyAcceptContinuationFailed(moduleId: String, request: PendingEngineRequest) {
        if (!request.terminal.compareAndSet(false, true)) return
        MediaObservabilityLog.mediaProvisionFailed(moduleId, request.scope, request.origin)
        request.onFailed?.invoke()
    }

    private fun runCreateContinuationProvision(
        moduleId: String,
        pending: List<PendingEngineRequest>,
    ) {
        val provision = {
            pending.forEach { request ->
                if (request.intent != EngineRequestIntent.ACCEPT_CONTINUATION) {
                    if (!request.terminal.compareAndSet(false, true)) return@forEach
                    if (!continuationStillEligible(moduleId, request)) {
                        MediaObservabilityLog.mediaProvisionFailed(moduleId, request.scope, request.origin)
                        request.onFailed?.invoke()
                        return@forEach
                    }
                }
                val created = deliverProvisionedEngine(
                    moduleId,
                    request.scope,
                    request.origin,
                    request.sessionId,
                    request.onReady,
                    request.intent,
                    request.acceptTicket,
                    request.onFailed,
                    request.terminal,
                )
                if (created) {
                    MediaObservabilityLog.mediaCreateContinuationResumed(moduleId, request.sessionId)
                }
            }
        }
        if (
            holdDeferredContinuationProvisionForTest &&
            pending.any { it.intent == EngineRequestIntent.ACCEPT_CONTINUATION }
        ) {
            heldDeferredContinuationProvisions.addLast(provision)
            return
        }
        val deferral = coordinatorDeferral
        if (deferral != null) {
            deferral.afterCurrentCoordinatorTurn(provision)
        } else {
            provision()
        }
    }

    /**
     * ADR-0061: after [mediaSessionClose], drain CREATE_CONTINUATION only.
     * Fence → consume pending → RESUMED or DISCARDED → exactly one terminal callback.
     */
    private fun scheduleCreateContinuationDrainAfterClose(moduleId: String) {
        if (!engineOwnershipGate.mayProvisionAfterRelease(moduleId)) return
        val pendingList = pendingEngineRequests[moduleId] ?: return
        val candidates = pendingList.filter {
            it.scope == MediaBearerScope.CONFERENCE &&
                it.intent == EngineRequestIntent.CREATE_CONTINUATION &&
                it.origin == "releaseInFlight"
        }
        if (candidates.isEmpty()) return

        val eligibility = createContinuationEligibility
        val toResume = mutableListOf<PendingEngineRequest>()
        val toDiscard = mutableListOf<Pair<PendingEngineRequest, String>>()

        candidates.forEach { request ->
            val sessionId = request.sessionId
            when {
                sessionId == null ->
                    toDiscard.add(request to "session_absent")
                eligibility == null ->
                    toDiscard.add(request to "eligibility_unconfigured")
                !eligibility.isEligible(sessionId, moduleId) ->
                    toDiscard.add(request to "fence_rejected")
                else ->
                    toResume.add(request)
            }
        }

        // Consume before any callback — prevents re-entrancy breaking T5 exactly-once.
        pendingList.removeAll(candidates.toSet())
        if (pendingList.isEmpty()) {
            pendingEngineRequests.remove(moduleId)
        }

        if (toResume.isNotEmpty()) {
            val encoded = toResume.mapIndexed { index, item ->
                "$index:${item.scope}:${item.origin}:${item.intent}"
            }.joinToString(",")
            MediaObservabilityLog.mediaCreateContinuationDrain(
                moduleId,
                toResume.size,
                encoded
            )
            engineOwnershipGate.consumeReleaseBarrier(moduleId)
            runCreateContinuationProvision(moduleId, toResume)
        }

        toDiscard.forEach { (request, reason) ->
            MediaObservabilityLog.mediaCreateContinuationDiscarded(moduleId, request.sessionId, reason)
            MediaObservabilityLog.mediaProvisionFailed(
                moduleId,
                request.scope,
                request.origin
            )
            request.onFailed?.invoke()
        }
    }

    /**
     * Participant accept queued during [mediaSessionClose] must resume or fail.
     * DEFAULT conference requests stay stacked; only [EngineRequestIntent.ACCEPT_CONTINUATION] is drained.
     */
    private fun scheduleAcceptContinuationDrainAfterClose(moduleId: String) {
        if (!engineOwnershipGate.mayProvisionAfterRelease(moduleId)) return
        val pendingList = pendingEngineRequests[moduleId] ?: return
        val candidates = pendingList.filter {
            it.scope == MediaBearerScope.CONFERENCE &&
                it.intent == EngineRequestIntent.ACCEPT_CONTINUATION
        }
        if (candidates.isEmpty()) return

        val eligibility = acceptContinuationEligibility
        val newest = candidates.last()
        val toResume = mutableListOf<PendingEngineRequest>()
        val toDiscard = mutableListOf<Pair<PendingEngineRequest, String>>()
        candidates.forEach { request ->
            val sessionId = request.sessionId
            when {
                request !== newest ->
                    toDiscard.add(request to "superseded")
                sessionId == null ->
                    toDiscard.add(request to "session_absent")
                eligibility == null ->
                    toDiscard.add(request to "eligibility_unconfigured")
                !eligibility.isEligible(sessionId, moduleId, request.acceptTicket) ->
                    toDiscard.add(request to "fence_rejected")
                else ->
                    toResume.add(request)
            }
        }

        pendingList.removeAll(candidates.toSet())
        if (pendingList.isEmpty()) {
            pendingEngineRequests.remove(moduleId)
        }

        if (toResume.isNotEmpty()) {
            engineOwnershipGate.consumeReleaseBarrier(moduleId)
            runCreateContinuationProvision(moduleId, toResume)
        }
        toDiscard.forEach { (request, _) ->
            MediaObservabilityLog.mediaProvisionFailed(moduleId, request.scope, request.origin)
            request.onFailed?.invoke()
        }
    }

    /**
     * Rejoin release can stack multiple CONFERENCE [requestEngine] callbacks on one drain.
     * Only the last callback may emit an outbound offer; earlier ones are superseded.
     */
    private fun coalesceConferenceProvisionPending(
        pending: List<PendingEngineRequest>,
    ): Pair<List<PendingEngineRequest>, List<PendingEngineRequest>> {
        val conference = pending.filter { it.scope == MediaBearerScope.CONFERENCE }
        if (conference.size <= 1) {
            return pending to emptyList()
        }
        val winner = conference.last()
        val superseded = conference.dropLast(1)
        val nonConference = pending.filter { it.scope != MediaBearerScope.CONFERENCE }
        val merged = buildList {
            pending.forEach { request ->
                when {
                    request.scope != MediaBearerScope.CONFERENCE -> add(request)
                    request === winner -> add(request)
                }
            }
        }
        return merged to superseded
    }

    private fun queuePendingEngineRequest(
        moduleId: String,
        scope: MediaBearerScope,
        sessionId: String?,
        intent: EngineRequestIntent,
        onReady: (WebRtcAudioEngine) -> Unit,
        origin: String,
        onFailed: (() -> Unit)? = null,
        acceptTicket: Long? = null,
        groupStillNeeded: (() -> Boolean)? = null,
    ) {
        pendingEngineRequests.computeIfAbsent(moduleId) { mutableListOf() }
            .add(
                PendingEngineRequest(
                    scope = scope,
                    origin = origin,
                    sessionId = sessionId,
                    intent = intent,
                    onReady = onReady,
                    onFailed = onFailed,
                    acceptTicket = acceptTicket,
                    groupStillNeeded = groupStillNeeded,
                )
            )
        MediaObservabilityLog.mediaReleaseDeferredCreate(moduleId, scope, intent, sessionId)
    }

    /**
     * Multiple GROUP waiters after one release must share one provision.
     * Double [deliverProvisionedEngine] on the same factory engine used to bump generation
     * (factoryHit=REUSE) while GPLB stayed on the previous lineage.
     */
    private fun deliverCoalescedProvisions(
        moduleId: String,
        pending: List<PendingEngineRequest>,
    ) {
        var groupEngine: WebRtcAudioEngine? = null
        pending.forEach { request ->
            // A queued GROUP join may have been suspended or replaced while the old PC closed.
            if (request.scope == MediaBearerScope.GROUP && request.groupStillNeeded?.invoke() == false) {
                request.onFailed?.invoke()
                return@forEach
            }
            if (request.scope == MediaBearerScope.GROUP && groupEngine != null) {
                val live = getState(moduleId)
                MediaObservabilityLog.mediaProvisionCoalesced(
                    moduleId = moduleId,
                    scope = request.scope,
                    origin = request.origin,
                    generation = live?.generation ?: -1L,
                    pcHash = groupEngine?.diagnosticPeerConnectionHash(),
                )
                request.onReady(groupEngine!!)
                return@forEach
            }
            deliverProvisionedEngine(
                moduleId,
                request.scope,
                request.origin,
                request.sessionId,
                request.onReady,
                request.intent,
                request.acceptTicket,
                request.onFailed,
                request.terminal,
            )
            if (request.scope == MediaBearerScope.GROUP) {
                groupEngine = getEngine(moduleId)
            }
        }
    }

    private fun deliverProvisionedEngine(
        moduleId: String,
        scope: MediaBearerScope,
        origin: String,
        sessionId: String?,
        onReady: (WebRtcAudioEngine) -> Unit,
        intent: EngineRequestIntent = EngineRequestIntent.DEFAULT,
        acceptTicket: Long? = null,
        onFailed: (() -> Unit)? = null,
        terminal: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): Boolean {
        if (intent == EngineRequestIntent.ACCEPT_CONTINUATION) {
            val claimed = terminal?.compareAndSet(false, true) ?: true
            if (!claimed) return false
            if (acceptContinuationEligibility?.isEligible(sessionId, moduleId, acceptTicket) != true) {
                MediaObservabilityLog.mediaProvisionFailed(moduleId, scope, origin)
                onFailed?.invoke()
                return false
            }
        }
        MediaObservabilityLog.mediaProvisionRequested(moduleId, scope, origin)
        val provisioned = provisionNew(moduleId, scope, sessionId)
        deliveredEngineCounts.computeIfAbsent(moduleId) {
            java.util.concurrent.atomic.AtomicInteger()
        }.incrementAndGet()
        MediaObservabilityLog.mediaProvisioned(
            moduleId = moduleId,
            scope = scope,
            origin = origin,
            generation = provisioned.generation,
            pcHash = provisioned.engine.diagnosticPeerConnectionHash(),
            factoryHit = provisioned.factoryHit
        )
        onReady(provisioned.engine)
        return true
    }

    private data class ProvisionedEngine(
        val engine: WebRtcAudioEngine,
        val generation: Long,
        val factoryHit: FactoryHit
    )

    private fun provisionNew(
        moduleId: String,
        scope: MediaBearerScope,
        sessionId: String?,
    ): ProvisionedEngine {
        val created = factory.getOrCreateDetailed(moduleId)
        val existing = entries[moduleId]
        if (created.factoryHit == FactoryHit.REUSE &&
            existing != null &&
            existing.engine === created.engine
        ) {
            val updated = existing.copy(
                scope = scope,
                sessionId = sessionId ?: existing.sessionId,
            )
            if (updated != existing) {
                entries[moduleId] = updated
                logLifecycle(updated)
            }
            return ProvisionedEngine(updated.engine, updated.generation, created.factoryHit)
        }
        val generation =
            if (created.factoryHit == FactoryHit.REUSE) {
                generationByModule[moduleId] ?: 1L
            } else {
                (generationByModule[moduleId] ?: 0L) + 1L
            }
        generationByModule[moduleId] = generation
        val engine = created.engine
        val entry = Entry(
            moduleId = moduleId,
            engine = engine,
            scope = scope,
            lifecycle = MediaLifecycle.BOOTSTRAPPING,
            iceState = engine.iceConnectionState(),
            generation = generation,
            sessionId = sessionId,
        )
        entries[moduleId] = entry
        when (scope) {
            MediaBearerScope.CONFERENCE -> engineOwnershipGate.onConferenceEngineProvisioned(moduleId)
            MediaBearerScope.GROUP -> engineOwnershipGate.onGroupEngineProvisioned(moduleId)
            MediaBearerScope.UNICAST, MediaBearerScope.VIDEO -> Unit
        }
        logLifecycle(entry)
        return ProvisionedEngine(engine, generation, created.factoryHit)
    }

    private fun logOwnershipDeferred(moduleId: String, origin: String) {
        val snapshot = engineOwnershipGate.stateSnapshot(moduleId)
        MediaObservabilityLog.engineOwnershipDeferred(
            moduleId = moduleId,
            owner = snapshot?.first ?: EngineOwnershipGate.Owner.CONFERENCE_EDGE,
            state = snapshot?.second ?: EngineOwnershipGate.State.RELEASING,
            origin = origin
        )
    }

    private fun awaitClosed(moduleIds: Set<String>): List<String> {
        if (moduleIds.isEmpty()) return emptyList()
        val deadline = clock() + closedWaitTimeoutMs
        while (clock() < deadline) {
            val unresolved = moduleIds.filter { pendingClosed.contains(it) }
            if (unresolved.isEmpty()) return emptyList()
            sleeper(pollIntervalMs)
        }
        return moduleIds.filter { pendingClosed.contains(it) }
    }

    private fun lifecycleFromIce(iceState: String, current: MediaLifecycle): MediaLifecycle = when {
        IceConnectivity.isClosed(iceState) -> MediaLifecycle.IDLE
        iceState == "FAILED" -> MediaLifecycle.FAILED
        iceState == "DISCONNECTED" -> MediaLifecycle.DEGRADED
        IceConnectivity.isConnected(iceState) -> MediaLifecycle.CONNECTED
        iceState == "CHECKING" -> MediaLifecycle.NEGOTIATING
        iceState == "NEW" -> when (current) {
            MediaLifecycle.IDLE -> MediaLifecycle.BOOTSTRAPPING
            else -> current
        }
        else -> current
    }

    private fun shouldReuseLivePeerConnection(
        existing: Entry,
        requestedScope: MediaBearerScope,
    ): Boolean =
        requestedScope == existing.scope &&
            (
                requestedScope == MediaBearerScope.CONFERENCE ||
                    requestedScope == MediaBearerScope.GROUP
                ) &&
            !IceConnectivity.isClosed(existing.iceState)

    private fun logLifecycle(entry: Entry) {
        MediaObservabilityLog.mediaLifecycle(
            moduleId = entry.moduleId,
            scope = entry.scope,
            lifecycle = entry.lifecycle,
            generation = entry.generation,
            iceState = entry.iceState
        )
    }

    companion object {
        private val defaultWatchdogExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "media-release-watchdog").apply { isDaemon = true }
        }

        private val DEFAULT_RELEASE_WATCHDOG_SCHEDULER = ReleaseWatchdogScheduler { delayMs, action ->
            defaultWatchdogExecutor.schedule(action, delayMs, TimeUnit.MILLISECONDS)
        }
    }
}
