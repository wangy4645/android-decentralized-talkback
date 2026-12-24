package com.talkback.core.session

import com.talkback.core.ptt.FloorAdmissionId
import com.talkback.core.util.TalkbackLog
import java.util.concurrent.ConcurrentHashMap

/** F1.3.2-A: read-only admission / authority diagnostics (no behavior change). */
object GroupFloorAdmissionDiag {

    private const val CONFLICT_REPEAT_MIN_INTERVAL_MS = 5_000L

    private data class ConflictDedupEntry(
        val signature: String,
        val lastLoggedAtMs: Long,
    )

    /** Keyed by session trace + identity so `grp:CH-01` reuse does not suppress forever. */
    private val conflictDedupBySessionKey = ConcurrentHashMap<String, ConflictDedupEntry>()

    /** JVM unit tests without Robolectric do not mock [android.util.Log]. */
    private fun diagI(message: String) {
        try {
            TalkbackLog.i(message)
        } catch (_: RuntimeException) {
        }
    }

    fun resetForTests() {
        conflictDedupBySessionKey.clear()
    }

    private fun conflictDedupKey(session: TalkbackSession): String =
        "${session.traceId}|${session.id}|${System.identityHashCode(session)}"

    /**
     * @return pair (shouldLog, isPeriodicRepeat) — content change always logs immediately.
     */
    internal fun shouldLogAdmissionFactConflict(
        session: TalkbackSession,
        signature: String,
        nowMs: Long,
    ): Pair<Boolean, Boolean> {
        val key = conflictDedupKey(session)
        val previous = conflictDedupBySessionKey[key]
        if (previous == null || previous.signature != signature) {
            conflictDedupBySessionKey[key] = ConflictDedupEntry(signature, nowMs)
            return true to false
        }
        if (nowMs - previous.lastLoggedAtMs >= CONFLICT_REPEAT_MIN_INTERVAL_MS) {
            conflictDedupBySessionKey[key] = ConflictDedupEntry(signature, nowMs)
            return true to true
        }
        return false to false
    }

    fun logFactConflict(
        session: TalkbackSession,
        fromModuleId: String,
        membershipAuthorityModuleId: String?,
        floorAuthorityModuleId: String?,
        factsAuthorityModuleId: String?,
        snapshotRosterEpoch: Long,
        check: AdmissionFactsCycleCheck,
    ) {
        val conflict = check.conflict ?: return
        val signature =
            listOf(
                conflict.conflictModule,
                conflict.conflictType,
                conflict.incomingFp,
                conflict.incumbentFp,
                conflict.pendingFp,
                snapshotRosterEpoch.toString(),
                fromModuleId,
            ).joinToString("|")
        val nowMs = System.currentTimeMillis()
        val (shouldLog, periodicRepeat) = shouldLogAdmissionFactConflict(session, signature, nowMs)
        if (!shouldLog) return

        val local = session.local.moduleId.value
        val localAdmission = session.localGroupFloorAdmission
        val selfFact = check.selfFactInSnapshotFp ?: "NONE"
        val knownLocalFp =
            GroupFloorAdmissionSupport.admissionFingerprint(
                check.knownLocalId?.value
                    ?: GroupFloorAdmissionSupport.localAdmissionCandidateId(session)?.value,
            )
        diagI(
            "ADMISSION_FACT_CONFLICT " +
                "local=$local traceId=${session.traceId} sid=${session.id} sessionHash=${System.identityHashCode(session)} " +
                "periodicRepeat=$periodicRepeat from=$fromModuleId " +
                "membershipAuthority=${membershipAuthorityModuleId ?: "NONE"} " +
                "floorAuthority=${floorAuthorityModuleId ?: "NONE"} " +
                "factsAuthority=${factsAuthorityModuleId ?: "NONE"} " +
                "localRosterEpoch=${session.rosterEpoch} snapshotRosterEpoch=$snapshotRosterEpoch " +
                "factsWatermark=${session.floorAdmissionFactsEpochWatermark} " +
                "authorityChanged=${check.authorityChanged} forwardEpoch=${check.forwardEpoch} " +
                "conflictModule=${conflict.conflictModule} conflictType=${conflict.conflictType} " +
                "active=${conflict.incumbentFp} pending=${conflict.pendingFp} incoming=${conflict.incomingFp} " +
                "localAdmissionState=${localAdmission.state} localAdmissionId=${knownLocalFp} " +
                "selfFactInSnapshot=$selfFact selfFactMatches=${check.selfFactMatches}",
        )
    }

    fun logFactWrite(
        session: TalkbackSession,
        memberModuleId: String,
        oldId: FloorAdmissionId?,
        newId: FloorAdmissionId?,
        source: String,
        authorityModuleId: String?,
    ) {
        val oldFp = GroupFloorAdmissionSupport.admissionFingerprint(oldId?.value)
        val newFp = GroupFloorAdmissionSupport.admissionFingerprint(newId?.value)
        if (oldFp == newFp && oldId != null) return
        diagI(
            "ADMISSION_FACT_WRITE local=${session.local.moduleId.value} member=$memberModuleId " +
                "old=$oldFp new=$newFp source=$source authority=${authorityModuleId ?: "NONE"} " +
                "rosterEpoch=${session.rosterEpoch} sid=${session.id}",
        )
    }

    fun logLocalAdmissionStateWrite(
        session: TalkbackSession,
        previousState: LocalFloorAdmissionState,
        previousId: FloorAdmissionId?,
        source: String,
        authorityModuleId: String?,
    ) {
        val local = session.localGroupFloorAdmission
        val oldFp = GroupFloorAdmissionSupport.admissionFingerprint(previousId?.value)
        val newFp = GroupFloorAdmissionSupport.admissionFingerprint(local.admissionId?.value)
        if (previousState == local.state && oldFp == newFp) return
        diagI(
            "ADMISSION_FACT_WRITE local=${session.local.moduleId.value} member=${session.local.moduleId.value} " +
                "old=$oldFp new=$newFp source=$source authority=${authorityModuleId ?: "NONE"} " +
                "rosterEpoch=${session.rosterEpoch} sid=${session.id} " +
                "state=${previousState}->${local.state}",
        )
    }

    fun logAuthorityTransition(
        session: TalkbackSession,
        transition: String,
        previousFloorAuthority: String?,
        nextFloorAuthority: String?,
        previousFactsAuthority: String?,
        nextFactsAuthority: String?,
        reason: String,
    ) {
        val local = session.local.moduleId.value
        val localAdmission = session.localGroupFloorAdmission
        val memberRecord = session.memberFloorAdmissionByModule[local]
        diagI(
            "ADMISSION_AUTHORITY_TRANSITION local=$local sid=${session.id} transition=$transition reason=$reason " +
                "floorAuthority=${previousFloorAuthority ?: "NONE"}->${nextFloorAuthority ?: "NONE"} " +
                "factsAuthority=${previousFactsAuthority ?: "NONE"}->${nextFactsAuthority ?: "NONE"} " +
                "localAdmissionState=${localAdmission.state} " +
                "localAdmissionId=${GroupFloorAdmissionSupport.admissionFingerprint(localAdmission.admissionId?.value)} " +
                "memberActiveId=${GroupFloorAdmissionSupport.admissionFingerprint(memberRecord?.activeId?.value)} " +
                "memberPendingId=${GroupFloorAdmissionSupport.admissionFingerprint(memberRecord?.pendingId?.value)} " +
                "rosterEpoch=${session.rosterEpoch} factsWatermark=${session.floorAdmissionFactsEpochWatermark}",
        )
    }

    fun logPttAdmissionNotActive(
        session: TalkbackSession,
        sessionTag: String,
        sid: String,
        isFloorAuthority: Boolean,
        isMembershipAuthority: Boolean,
    ) {
        val localModuleId = session.local.moduleId.value
        val localAdmission = session.localGroupFloorAdmission
        val memberRecord = session.memberFloorAdmissionByModule[localModuleId]
        val selfActiveId =
            GroupFloorAdmissionSupport.admissionFingerprint(
                GroupFloorAdmissionSupport.localActiveAdmissionId(session)?.value
                    ?: memberRecord?.activeId?.value,
            )
        val inRoster = session.groupMembers.any { it.moduleId.value == localModuleId }
        diagI(
            "PTT_GATE blocked reason=FLOOR_ADMISSION_NOT_ACTIVE $sessionTag sid=$sid " +
                "local=$localModuleId isFloorAuthority=$isFloorAuthority " +
                "isMembershipAuthority=$isMembershipAuthority inRoster=$inRoster " +
                "localAdmissionState=${localAdmission.state} " +
                "localAdmissionId=${GroupFloorAdmissionSupport.admissionFingerprint(localAdmission.admissionId?.value)} " +
                "selfActiveId=$selfActiveId " +
                "memberActiveId=${GroupFloorAdmissionSupport.admissionFingerprint(memberRecord?.activeId?.value)} " +
                "memberPendingId=${GroupFloorAdmissionSupport.admissionFingerprint(memberRecord?.pendingId?.value)} " +
                "factsAuthority=${session.floorAdmissionFactsAuthorityModuleId ?: "NONE"} " +
                "boundAuthority=${session.localAdmissionBoundAuthorityModuleId ?: "NONE"} " +
                "floorAuthority=${session.floorAuthorityModuleId?.value ?: "NONE"} " +
                "observedControlAdmissionId=${GroupFloorAdmissionSupport.admissionFingerprint(session.groupFloorControlObservedAdmissionId)}",
        )
    }

    fun logFloorAuthorityCognition(
        event: String,
        session: TalkbackSession,
        localModuleId: String,
        membershipAuthority: String?,
        bootstrapPrimary: String?,
        requestVersion: Long?,
        floorAuthoritySource: String,
        routeAuthorityModuleId: String?,
        routeTarget: String? = null,
        fromPeer: String? = null,
        localIsFloorAuthority: Boolean? = null,
    ) {
        val localAdmission = session.localGroupFloorAdmission
        val effectiveFloor =
            session.floorAuthorityModuleId?.value
                ?: session.initiatorModuleId?.value
        diagI(
            "FLOOR_AUTHORITY_COGNITION event=$event " +
                "local=$localModuleId traceId=${session.traceId} sid=${session.id} " +
                "bootstrapPrimary=${bootstrapPrimary ?: "NONE"} " +
                "membershipAuthority=${membershipAuthority ?: "NONE"} " +
                "floorAuthority=${effectiveFloor ?: "NONE"} floorAuthoritySource=$floorAuthoritySource " +
                "factsAuthority=${session.floorAdmissionFactsAuthorityModuleId ?: "NONE"} " +
                "initiator=${session.initiatorModuleId?.value ?: "NONE"} " +
                "anchor=${session.anchorModuleId?.value ?: "NONE"} " +
                "rosterEpoch=${session.rosterEpoch} factsWatermark=${session.floorAdmissionFactsEpochWatermark} " +
                "localAdmissionState=${localAdmission.state} " +
                "localAdmissionId=${GroupFloorAdmissionSupport.admissionFingerprint(localAdmission.admissionId?.value)} " +
                "requestVersion=${requestVersion?.toString() ?: "NONE"} " +
                "routeAuthority=${routeAuthorityModuleId ?: "NONE"} routeTarget=${routeTarget ?: "NONE"} " +
                "fromPeer=${fromPeer ?: "NONE"} " +
                "localIsFloorAuthority=${localIsFloorAuthority?.toString() ?: "NONE"}",
        )
    }
}

enum class AdmissionFactConflictType {
    LOCAL_ID_MISMATCH,
    REMOTE_INCUMBENT_MISMATCH,
    STALE_UNKNOWN_MEMBER,
    INVALID_LOCAL_FACT,
}

data class AdmissionFactsCycleConflict(
    val conflictModule: String,
    val conflictType: AdmissionFactConflictType,
    val incumbentFp: String,
    val pendingFp: String,
    val incomingFp: String,
)

data class AdmissionFactsCycleCheck(
    val compatible: Boolean,
    val conflict: AdmissionFactsCycleConflict? = null,
    val authorityChanged: Boolean = false,
    val forwardEpoch: Boolean = false,
    val selfFactMatches: Boolean? = null,
    val selfFactInSnapshotFp: String? = null,
    val knownLocalId: FloorAdmissionId? = null,
)