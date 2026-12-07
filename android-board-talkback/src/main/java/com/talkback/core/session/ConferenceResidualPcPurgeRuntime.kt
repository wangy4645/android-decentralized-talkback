package com.talkback.core.session

/**
 * G2-RCA2 async residual PC purge: coordinator schedules probes; edge executor runs JNI;
 * coordinator applies release only after local (non-JNI) validation.
 */
object ConferenceResidualPcPurgeRuntime {

    data class ProbeTicket(
        val sessionId: String,
        val moduleId: String,
        val engineIdentity: Int,
        val pcGeneration: Long,
        val trigger: String,
    )

    enum class ProbeSnapshotResult {
        NOT_STUCK_OFFERER,
        STUCK_OFFERER,
        INCONCLUSIVE,
    }

    fun shouldScheduleProbe(
        moduleId: String,
        activeModuleId: String?,
        pendingSrdPeers: Set<String>,
        isConferenceConnected: Boolean,
        hasEngine: Boolean,
    ): Boolean {
        if (!hasEngine) return false
        if (moduleId == activeModuleId) return false
        if (moduleId in pendingSrdPeers) return false
        if (isConferenceConnected) return false
        return true
    }

    fun classifyNegotiationSnapshot(
        signalingState: String,
        remoteDescriptionType: String?,
    ): ProbeSnapshotResult {
        val stuckOfferer = signalingState == "HAVE_LOCAL_OFFER" && remoteDescriptionType == null
        return if (stuckOfferer) {
            ProbeSnapshotResult.STUCK_OFFERER
        } else {
            ProbeSnapshotResult.NOT_STUCK_OFFERER
        }
    }

  /**
   * Pure release gate after probe returns. Caller supplies booleans from coordinator-local state only.
   */
    fun shouldReleaseAfterProbe(
        snapshotResult: ProbeSnapshotResult,
        sessionStillHostConference: Boolean,
        engineIdentityMatches: Boolean,
        pcGenerationMatches: Boolean,
        isConferenceConnected: Boolean,
        isPendingSrd: Boolean,
        admissionHandoffActive: Boolean,
        hostOutstandingOfferLineageId: String?,
    ): Boolean {
        if (!sessionStillHostConference) return false
        if (snapshotResult != ProbeSnapshotResult.STUCK_OFFERER) return false
        if (!engineIdentityMatches || !pcGenerationMatches) return false
        if (isConferenceConnected || isPendingSrd) return false
        val protected = ConferenceResidualPcPurgeSupport.isProtectedOutstandingNegotiation(
            stuckOfferer = true,
            admissionHandoffActive = admissionHandoffActive,
            hostOutstandingOfferLineageId = hostOutstandingOfferLineageId,
        )
        return !protected
    }
}

class ResidualPcProbeCoalescer {
    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** @return true if this edge may start a new probe now */
    fun tryBegin(edgeKey: String): Boolean = inFlight.add(edgeKey)

    fun end(edgeKey: String) {
        inFlight.remove(edgeKey)
    }
}