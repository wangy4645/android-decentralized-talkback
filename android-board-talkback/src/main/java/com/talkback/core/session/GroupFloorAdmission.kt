package com.talkback.core.session

import com.talkback.core.ptt.FloorAdmissionId

enum class LocalFloorAdmissionState {
    NONE,
    PENDING,
    ACCEPT_SENT,
    ACTIVE,
}

data class LocalGroupFloorAdmission(
    var state: LocalFloorAdmissionState = LocalFloorAdmissionState.NONE,
    var admissionId: FloorAdmissionId? = null,
)

data class MemberFloorAdmission(
    var activeId: FloorAdmissionId? = null,
    var pendingId: FloorAdmissionId? = null,
)

enum class GroupAcceptAdmissionResult {
    ACTIVATED,
    IDEMPOTENT_ACTIVE,
    REJECTED_MISMATCH,
    REJECTED_MISSING_ECHO,
    REJECTED_NO_PENDING,
}

data class AdmissionFactsApplyResult(
    val applied: Boolean,
    val rejectedStaleEpoch: Boolean = false,
    val rejectedCycleConflict: Boolean = false,
)

enum class LocalAdmissionInviteDecision {
    IGNORED_NO_ID,
    IGNORED_NOT_AUTHORITY,
    IGNORED_STALE_CYCLE,
    BOUND,
    IDEMPOTENT,
    MIGRATED,
}

object GroupFloorAdmissionSupport {

    private const val INITIAL_RESYNC_BACKOFF_MS = 500L
    private const val MAX_RESYNC_BACKOFF_MS = 8_000L

    fun ensureHostSelfActive(session: TalkbackSession, localModuleId: String) {
        if (session.type != SessionType.GROUP) return
        val record = session.memberFloorAdmissionByModule.getOrPut(localModuleId) { MemberFloorAdmission() }
        if (record.activeId != null) return
        val previousMemberActive = record.activeId
        val previousLocal = session.localGroupFloorAdmission.admissionId
        val previousState = session.localGroupFloorAdmission.state
        val id = FloorAdmissionId.generate()
        record.activeId = id
        record.pendingId = null
        session.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACTIVE
        session.localGroupFloorAdmission.admissionId = id
        GroupFloorAdmissionDiag.logFactWrite(
            session,
            localModuleId,
            previousMemberActive,
            id,
            source = "ENSURE_HOST_SELF_ACTIVE",
            authorityModuleId = localModuleId,
        )
        GroupFloorAdmissionDiag.logLocalAdmissionStateWrite(
            session,
            previousState,
            previousLocal,
            source = "ENSURE_HOST_SELF_ACTIVE",
            authorityModuleId = localModuleId,
        )
        session.localAdmissionBoundAuthorityModuleId = localModuleId
        session.localAdmissionAuthorityUnconfirmed = false
        session.floorAdmissionResyncBackoffMs = 0L
    }

    fun admissionFingerprint(raw: String?): String =
        raw?.takeIf { it.isNotBlank() }?.take(8) ?: "NONE"

    fun incumbentLocalAdmissionAuthority(session: TalkbackSession): String? =
        session.localAdmissionBoundAuthorityModuleId
            ?: session.floorAdmissionFactsAuthorityModuleId

    /**
     * Validate the invite against the locally confirmed membership authority, then bind or
     * migrate the local admission cycle. Callers must pass authority resolved before applying
     * invite metadata.
     */
    fun prepareLocalAdmissionForAuthorityInvite(
        session: TalkbackSession,
        inviteAdmissionId: FloorAdmissionId?,
        inviteFromModuleId: String,
        confirmedAuthorityModuleId: String?,
        rejoin: Boolean,
    ): LocalAdmissionInviteDecision {
        val id = inviteAdmissionId ?: return LocalAdmissionInviteDecision.IGNORED_NO_ID
        if (confirmedAuthorityModuleId.isNullOrBlank() ||
            inviteFromModuleId != confirmedAuthorityModuleId
        ) {
            return LocalAdmissionInviteDecision.IGNORED_NOT_AUTHORITY
        }
        if (id.value in session.retiredLocalAdmissionIds) {
            return LocalAdmissionInviteDecision.IGNORED_STALE_CYCLE
        }
        val local = session.localGroupFloorAdmission
        if (local.admissionId == id) {
            if (local.state == LocalFloorAdmissionState.NONE) {
                migrateLocalAdmissionCycle(session, id, confirmedAuthorityModuleId)
                return LocalAdmissionInviteDecision.BOUND
            }
            session.localAdmissionBoundAuthorityModuleId = confirmedAuthorityModuleId
            return LocalAdmissionInviteDecision.IDEMPOTENT
        }
        val boundAuthority = incumbentLocalAdmissionAuthority(session)
        val firstBind = local.state == LocalFloorAdmissionState.NONE || local.admissionId == null
        val authorityChanged =
            boundAuthority != null && boundAuthority != confirmedAuthorityModuleId
        if (firstBind) {
            migrateLocalAdmissionCycle(session, id, confirmedAuthorityModuleId)
            return LocalAdmissionInviteDecision.BOUND
        }
        if (authorityChanged) {
            migrateLocalAdmissionCycle(session, id, confirmedAuthorityModuleId)
            return LocalAdmissionInviteDecision.MIGRATED
        }
        if (local.state == LocalFloorAdmissionState.ACTIVE &&
            session.localAdmissionAuthorityUnconfirmed
        ) {
            migrateLocalAdmissionCycle(session, id, confirmedAuthorityModuleId)
            return LocalAdmissionInviteDecision.MIGRATED
        }
        // rejoin marks invite purpose only; it is not evidence of a newer cycle.
        return LocalAdmissionInviteDecision.IGNORED_STALE_CYCLE
    }

    fun maybeMigrateLocalAdmissionFromAuthorityFacts(
        session: TalkbackSession,
        facts: Map<String, String>,
        authorityModuleId: String,
        senderModuleId: String,
    ): Boolean {
        if (senderModuleId != authorityModuleId) return false
        val localModuleId = session.local.moduleId.value
        val factId = FloorAdmissionId.parse(facts[localModuleId]) ?: return false
        val local = session.localGroupFloorAdmission
        if (local.admissionId == factId) {
            if (session.localAdmissionBoundAuthorityModuleId == null) {
                session.localAdmissionBoundAuthorityModuleId = authorityModuleId
            }
            return false
        }
        if (factId.value in session.retiredLocalAdmissionIds) return false
        val boundAuthority = incumbentLocalAdmissionAuthority(session) ?: return false
        if (boundAuthority == authorityModuleId) return false
        migrateLocalAdmissionCycle(session, factId, authorityModuleId)
        return true
    }

    fun localAdmissionNeedsAuthorityConfirm(session: TalkbackSession): Boolean {
        val state = session.localGroupFloorAdmission.state
        return state == LocalFloorAdmissionState.PENDING ||
            state == LocalFloorAdmissionState.ACCEPT_SENT
    }

    fun localActiveAdmissionUnconfirmed(session: TalkbackSession): Boolean =
        session.localGroupFloorAdmission.state == LocalFloorAdmissionState.ACTIVE &&
            session.localAdmissionAuthorityUnconfirmed

    fun markLocalAdmissionAuthorityConfirmed(session: TalkbackSession) {
        session.localAdmissionAuthorityUnconfirmed = false
    }

    fun markLocalAdmissionAuthorityUnconfirmed(session: TalkbackSession) {
        if (session.localGroupFloorAdmission.state != LocalFloorAdmissionState.ACTIVE) return
        session.localAdmissionAuthorityUnconfirmed = true
    }

    fun noteAuthorityAdmissionFactsForLocal(session: TalkbackSession, facts: Map<String, String>) {
        if (facts.isEmpty()) return
        if (session.localGroupFloorAdmission.state != LocalFloorAdmissionState.ACTIVE) return
        val localId = session.localGroupFloorAdmission.admissionId?.value ?: return
        val factId = facts[session.local.moduleId.value]
        if (factId == localId) {
            markLocalAdmissionAuthorityConfirmed(session)
        } else {
            markLocalAdmissionAuthorityUnconfirmed(session)
        }
    }

    fun reusableAuthorityAdmissionId(
        session: TalkbackSession,
        moduleId: String,
    ): FloorAdmissionId? =
        pendingAdmissionId(session, moduleId) ?: activeAdmissionId(session, moduleId)

    private fun migrateLocalAdmissionCycle(
        session: TalkbackSession,
        newId: FloorAdmissionId,
        authorityModuleId: String?,
    ) {
        val localModuleId = session.local.moduleId.value
        val previousState = session.localGroupFloorAdmission.state
        val previousLocalId = session.localGroupFloorAdmission.admissionId
        session.localGroupFloorAdmission.admissionId?.value?.let { previous ->
            if (previous != newId.value) {
                session.retiredLocalAdmissionIds.add(previous)
            }
        }
        session.localGroupFloorAdmission.state = LocalFloorAdmissionState.PENDING
        session.localGroupFloorAdmission.admissionId = newId
        if (!authorityModuleId.isNullOrBlank()) {
            session.localAdmissionBoundAuthorityModuleId = authorityModuleId
            bindAdmissionFactsAuthority(session, authorityModuleId)
        }
        session.localAdmissionAuthorityUnconfirmed = false
        session.memberFloorAdmissionByModule[localModuleId]?.let { record ->
            if (record.activeId != newId) record.activeId = null
            if (record.pendingId != newId) record.pendingId = null
        }
        GroupFloorAdmissionDiag.logLocalAdmissionStateWrite(
            session,
            previousState,
            previousLocalId,
            source = "MIGRATE_LOCAL_ADMISSION_CYCLE",
            authorityModuleId = authorityModuleId,
        )
        session.groupFloorControlObservedAdmissionId = null
        session.pendingPreemptionNotice = null
        session.lastConsumedPreemptionNoticeKey = null
        session.lastFloorAdmissionResyncAttemptMs = 0L
        session.floorAdmissionResyncBackoffMs = 0L
    }

    fun ensurePendingAdmission(
        session: TalkbackSession,
        moduleId: String,
        forceNewCycle: Boolean = false,
    ): FloorAdmissionId? {
        if (session.type != SessionType.GROUP) return null
        val record = session.memberFloorAdmissionByModule.getOrPut(moduleId) { MemberFloorAdmission() }
        record.pendingId?.let { return it }
        if (record.activeId != null && !forceNewCycle) {
            return null
        }
        val id = FloorAdmissionId.generate()
        record.pendingId = id
        GroupFloorAdmissionDiag.logFactWrite(
            session,
            moduleId,
            record.activeId,
            id,
            source = "ENSURE_PENDING_ADMISSION",
            authorityModuleId = session.floorAdmissionFactsAuthorityModuleId,
        )
        return id
    }

    fun pendingAdmissionId(session: TalkbackSession, moduleId: String): FloorAdmissionId? =
        session.memberFloorAdmissionByModule[moduleId]?.pendingId

    fun activeAdmissionId(session: TalkbackSession, moduleId: String): FloorAdmissionId? =
        session.memberFloorAdmissionByModule[moduleId]?.activeId

    fun helloTargetAdmissionId(session: TalkbackSession, recipientModuleId: String): String? =
        activeAdmissionId(session, recipientModuleId)?.value
            ?: activeAdmissionFacts(session)[recipientModuleId]

    fun activeAdmissionFacts(session: TalkbackSession): Map<String, String> =
        session.memberFloorAdmissionByModule.mapNotNull { (moduleId, record) ->
            record.activeId?.value?.let { moduleId to it }
        }.toMap()

    fun evaluateGroupAcceptAdmission(
        session: TalkbackSession,
        moduleId: String,
        echoed: FloorAdmissionId?,
    ): GroupAcceptAdmissionResult {
        if (session.type != SessionType.GROUP) return GroupAcceptAdmissionResult.IDEMPOTENT_ACTIVE
        val record = session.memberFloorAdmissionByModule[moduleId]
        if (echoed == null) {
            if (record?.pendingId == null && record?.activeId == null) {
                return GroupAcceptAdmissionResult.IDEMPOTENT_ACTIVE
            }
            return GroupAcceptAdmissionResult.REJECTED_MISSING_ECHO
        }
        val echoedId = echoed
        if (record == null) return GroupAcceptAdmissionResult.REJECTED_NO_PENDING
        if (record.activeId == echoedId) {
            return GroupAcceptAdmissionResult.IDEMPOTENT_ACTIVE
        }
        if (record.pendingId != echoedId) {
            return GroupAcceptAdmissionResult.REJECTED_MISMATCH
        }
        return GroupAcceptAdmissionResult.ACTIVATED
    }

    fun activateMemberAdmission(
        session: TalkbackSession,
        moduleId: String,
        admissionId: FloorAdmissionId,
    ): GroupAcceptAdmissionResult {
        val verdict = evaluateGroupAcceptAdmission(session, moduleId, admissionId)
        if (verdict == GroupAcceptAdmissionResult.ACTIVATED) {
            val record = session.memberFloorAdmissionByModule.getValue(moduleId)
            val previousActive = record.activeId
            record.activeId = admissionId
            record.pendingId = null
            GroupFloorAdmissionDiag.logFactWrite(
                session,
                moduleId,
                previousActive,
                admissionId,
                source = "ACTIVATE_MEMBER_ADMISSION",
                authorityModuleId = session.floorAdmissionFactsAuthorityModuleId,
            )
        }
        return verdict
    }

    fun revokeMemberAdmission(session: TalkbackSession, moduleId: String) {
        val removed = session.memberFloorAdmissionByModule.remove(moduleId)
        if (removed != null) {
            GroupFloorAdmissionDiag.logFactWrite(
                session,
                moduleId,
                removed.activeId ?: removed.pendingId,
                null,
                source = "REVOKE_MEMBER_ADMISSION",
                authorityModuleId = session.floorAdmissionFactsAuthorityModuleId,
            )
        }
        if (moduleId == session.local.moduleId.value) {
            val previousState = session.localGroupFloorAdmission.state
            val previousLocalId = session.localGroupFloorAdmission.admissionId
            session.localGroupFloorAdmission.admissionId?.value?.let {
                session.retiredLocalAdmissionIds.add(it)
            }
            session.localGroupFloorAdmission.state = LocalFloorAdmissionState.NONE
            session.localGroupFloorAdmission.admissionId = null
            GroupFloorAdmissionDiag.logLocalAdmissionStateWrite(
                session,
                previousState,
                previousLocalId,
                source = "REVOKE_MEMBER_ADMISSION",
                authorityModuleId = session.floorAdmissionFactsAuthorityModuleId,
            )
            session.localAdmissionBoundAuthorityModuleId = null
            session.groupFloorControlObservedAdmissionId = null
            session.pendingPreemptionNotice = null
            session.lastConsumedPreemptionNoticeKey = null
            session.floorAdmissionResyncBackoffMs = INITIAL_RESYNC_BACKOFF_MS
        }
    }

    fun onInviteReceived(session: TalkbackSession, admissionId: FloorAdmissionId?) {
        val id = admissionId ?: return
        val local = session.localGroupFloorAdmission
        if (local.state == LocalFloorAdmissionState.ACTIVE && local.admissionId == id) {
            return
        }
        migrateLocalAdmissionCycle(
            session,
            id,
            session.localAdmissionBoundAuthorityModuleId
                ?: session.floorAdmissionFactsAuthorityModuleId,
        )
    }

    fun onAcceptSent(session: TalkbackSession) {
        val id = session.localGroupFloorAdmission.admissionId ?: return
        if (session.localGroupFloorAdmission.state == LocalFloorAdmissionState.PENDING) {
            session.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACCEPT_SENT
        }
        if (session.localGroupFloorAdmission.state != LocalFloorAdmissionState.ACTIVE) {
            session.localGroupFloorAdmission.admissionId = id
        }
        if (session.floorAdmissionResyncBackoffMs <= 0L) {
            session.floorAdmissionResyncBackoffMs = INITIAL_RESYNC_BACKOFF_MS
        }
    }

    fun admissionIdForAcceptEcho(
        session: TalkbackSession,
        inviteAdmissionId: String?,
    ): String? {
        val local = session.localGroupFloorAdmission
        val inviteId = FloorAdmissionId.parse(inviteAdmissionId)
        return when (local.state) {
            LocalFloorAdmissionState.NONE -> inviteAdmissionId
            LocalFloorAdmissionState.PENDING,
            LocalFloorAdmissionState.ACCEPT_SENT -> local.admissionId?.value ?: inviteAdmissionId
            LocalFloorAdmissionState.ACTIVE -> {
                if (inviteId != null && inviteId != local.admissionId) {
                    inviteId.value
                } else {
                    local.admissionId?.value ?: inviteAdmissionId
                }
            }
        }
    }

    fun tryConfirmLocalAdmissionFromAuthoritySnapshot(
        session: TalkbackSession,
        admissionId: FloorAdmissionId,
    ): Boolean {
        val local = session.localGroupFloorAdmission
        val localModuleId = session.local.moduleId.value
        when (local.state) {
            LocalFloorAdmissionState.NONE,
            LocalFloorAdmissionState.PENDING -> return false
            LocalFloorAdmissionState.ACCEPT_SENT ->
                if (local.admissionId != admissionId) return false
            LocalFloorAdmissionState.ACTIVE ->
                return local.admissionId == admissionId
        }
        val previousState = local.state
        val previousLocalId = local.admissionId
        local.admissionId = admissionId
        local.state = LocalFloorAdmissionState.ACTIVE
        val record = session.memberFloorAdmissionByModule.getOrPut(localModuleId) { MemberFloorAdmission() }
        val previousActive = record.activeId
        record.activeId = admissionId
        record.pendingId = null
        GroupFloorAdmissionDiag.logLocalAdmissionStateWrite(
            session,
            previousState,
            previousLocalId,
            source = "CONFIRM_LOCAL_FROM_AUTHORITY_SNAPSHOT",
            authorityModuleId = session.floorAdmissionFactsAuthorityModuleId,
        )
        GroupFloorAdmissionDiag.logFactWrite(
            session,
            localModuleId,
            previousActive,
            admissionId,
            source = "CONFIRM_LOCAL_FROM_AUTHORITY_SNAPSHOT",
            authorityModuleId = session.floorAdmissionFactsAuthorityModuleId,
        )
        session.localAdmissionAuthorityUnconfirmed = false
        session.floorAdmissionResyncBackoffMs = 0L
        return true
    }

    fun bindAdmissionFactsAuthority(session: TalkbackSession, authorityModuleId: String) {
        val previous = session.floorAdmissionFactsAuthorityModuleId
        if (previous != authorityModuleId) {
            session.floorAdmissionFactsAuthorityModuleId = authorityModuleId
            session.floorAdmissionFactsEpochWatermark = 0L
            GroupFloorAdmissionDiag.logAuthorityTransition(
                session,
                transition = "FACTS_AUTHORITY_BIND",
                previousFloorAuthority = session.floorAuthorityModuleId?.value,
                nextFloorAuthority = session.floorAuthorityModuleId?.value,
                previousFactsAuthority = previous,
                nextFactsAuthority = authorityModuleId,
                reason = "bindAdmissionFactsAuthority",
            )
        }
    }

    private fun admissionFactsAuthorityWouldChange(
        session: TalkbackSession,
        incomingAuthorityModuleId: String?,
    ): Boolean {
        if (incomingAuthorityModuleId.isNullOrBlank()) return false
        val incumbent = session.floorAdmissionFactsAuthorityModuleId ?: return false
        return incumbent != incomingAuthorityModuleId
    }

    private fun admissionFactsEpochFloor(
        session: TalkbackSession,
        snapshotRosterEpoch: Long,
        incomingAuthorityModuleId: String? = null,
    ): Boolean {
        if (session.type != SessionType.GROUP) return true
        if (admissionFactsAuthorityWouldChange(session, incomingAuthorityModuleId)) return true
        return snapshotRosterEpoch >= session.floorAdmissionFactsEpochWatermark
    }

    fun touchAdmissionFactsEpoch(session: TalkbackSession, authorityModuleId: String, rosterEpoch: Long) {
        bindAdmissionFactsAuthority(session, authorityModuleId)
        recordAdmissionFactsEpoch(session, rosterEpoch)
    }

    fun localActiveAdmissionId(session: TalkbackSession): FloorAdmissionId? =
        session.localGroupFloorAdmission.admissionId?.takeIf {
            session.localGroupFloorAdmission.state == LocalFloorAdmissionState.ACTIVE
        }

    fun helloFloorSnapshotCompatibleWithSession(
        session: TalkbackSession,
        payload: com.talkback.core.model.HelloPayload,
    ): Boolean {
        if (session.type != SessionType.GROUP) return false
        val digest = payload.floorSnapshot ?: return false
        if (payload.rosterEpoch > 0L && payload.rosterEpoch < session.rosterEpoch) {
            return false
        }
        if (payload.rosterEpoch > 0L &&
            payload.rosterEpoch < session.floorAdmissionFactsEpochWatermark
        ) {
            return false
        }
        payload.membershipSessionId?.let { wire ->
            if (wire != session.id) return false
        }
        payload.membershipSessionType?.let { wire ->
            if (!wire.equals(session.type.name, ignoreCase = true)) return false
        }
        val active = localActiveAdmissionId(session) ?: return false
        val wireTarget = digest.targetAdmissionId
        if (wireTarget.isNullOrBlank() || wireTarget != active.value) {
            return false
        }
        return true
    }

    fun localAdmissionCandidateId(session: TalkbackSession): FloorAdmissionId? {
        val local = session.localGroupFloorAdmission
        if (local.state == LocalFloorAdmissionState.NONE) return null
        return local.admissionId
    }

    /**
     * Reject the whole snapshot when any fact entry disagrees with the current admission cycle.
     */
    fun admissionFactsCompatibleWithCurrentCycle(
        session: TalkbackSession,
        facts: Map<String, String>,
        snapshotRosterEpoch: Long,
        incomingAuthorityModuleId: String? = null,
    ): Boolean =
        checkAdmissionFactsCompatibleWithCurrentCycle(
            session,
            facts,
            snapshotRosterEpoch,
            incomingAuthorityModuleId,
        ).compatible

    fun checkAdmissionFactsCompatibleWithCurrentCycle(
        session: TalkbackSession,
        facts: Map<String, String>,
        snapshotRosterEpoch: Long,
        incomingAuthorityModuleId: String? = null,
    ): AdmissionFactsCycleCheck {
        if (facts.isEmpty()) return AdmissionFactsCycleCheck(compatible = true)
        val localModuleId = session.local.moduleId.value
        val watermark = session.floorAdmissionFactsEpochWatermark
        val authorityChanged =
            incomingAuthorityModuleId != null &&
                session.floorAdmissionFactsAuthorityModuleId != null &&
                session.floorAdmissionFactsAuthorityModuleId != incomingAuthorityModuleId
        val forwardEpoch = snapshotRosterEpoch > watermark || authorityChanged
        val localFactRaw = facts[localModuleId]
        val selfFactInSnapshotFp = admissionFingerprint(localFactRaw)
        var selfFactMatches: Boolean? = null
        var knownLocalForDiag: FloorAdmissionId? = null
        facts[localModuleId]?.let { raw ->
            val factId = FloorAdmissionId.parse(raw)
                ?: return AdmissionFactsCycleCheck(
                    compatible = false,
                    conflict = AdmissionFactsCycleConflict(
                        conflictModule = localModuleId,
                        conflictType = AdmissionFactConflictType.INVALID_LOCAL_FACT,
                        incumbentFp = admissionFingerprint(
                            session.localGroupFloorAdmission.admissionId?.value,
                        ),
                        pendingFp = admissionFingerprint(
                            session.memberFloorAdmissionByModule[localModuleId]?.pendingId?.value,
                        ),
                        incomingFp = admissionFingerprint(raw),
                    ),
                    authorityChanged = authorityChanged,
                    forwardEpoch = forwardEpoch,
                    selfFactMatches = false,
                    selfFactInSnapshotFp = selfFactInSnapshotFp,
                )
            val localAdmission = session.localGroupFloorAdmission
            val knownLocal =
                localActiveAdmissionId(session)
                    ?: activeAdmissionId(session, localModuleId)
                    ?: localAdmissionCandidateId(session)
            knownLocalForDiag = knownLocal
            selfFactMatches = knownLocal == null || factId == knownLocal
            if (knownLocal != null &&
                localAdmission.state != LocalFloorAdmissionState.NONE &&
                factId != knownLocal &&
                !authorityChanged
            ) {
                return AdmissionFactsCycleCheck(
                    compatible = false,
                    conflict = AdmissionFactsCycleConflict(
                        conflictModule = localModuleId,
                        conflictType = AdmissionFactConflictType.LOCAL_ID_MISMATCH,
                        incumbentFp = admissionFingerprint(knownLocal.value),
                        pendingFp = admissionFingerprint(
                            session.memberFloorAdmissionByModule[localModuleId]?.pendingId?.value,
                        ),
                        incomingFp = admissionFingerprint(factId.value),
                    ),
                    authorityChanged = authorityChanged,
                    forwardEpoch = forwardEpoch,
                    selfFactMatches = false,
                    selfFactInSnapshotFp = selfFactInSnapshotFp,
                    knownLocalId = knownLocal,
                )
            }
        }
        facts.forEach { (moduleId, raw) ->
            if (moduleId == localModuleId) return@forEach
            val factId = FloorAdmissionId.parse(raw) ?: return@forEach
            val record = session.memberFloorAdmissionByModule[moduleId]
            val incumbent = record?.activeId ?: record?.pendingId
            if (incumbent != null && incumbent != factId) {
                if (record?.pendingId == factId || forwardEpoch) {
                    return@forEach
                }
                return AdmissionFactsCycleCheck(
                    compatible = false,
                    conflict = AdmissionFactsCycleConflict(
                        conflictModule = moduleId,
                        conflictType = AdmissionFactConflictType.REMOTE_INCUMBENT_MISMATCH,
                        incumbentFp = admissionFingerprint(incumbent.value),
                        pendingFp = admissionFingerprint(record?.pendingId?.value),
                        incomingFp = admissionFingerprint(factId.value),
                    ),
                    authorityChanged = authorityChanged,
                    forwardEpoch = forwardEpoch,
                    selfFactMatches = selfFactMatches,
                    selfFactInSnapshotFp = selfFactInSnapshotFp,
                    knownLocalId = knownLocalForDiag,
                )
            }
            if (record == null &&
                watermark > 0L &&
                !forwardEpoch &&
                session.groupMembers.any { it.moduleId.value == moduleId } &&
                snapshotRosterEpoch < watermark
            ) {
                return AdmissionFactsCycleCheck(
                    compatible = false,
                    conflict = AdmissionFactsCycleConflict(
                        conflictModule = moduleId,
                        conflictType = AdmissionFactConflictType.STALE_UNKNOWN_MEMBER,
                        incumbentFp = "NONE",
                        pendingFp = "NONE",
                        incomingFp = admissionFingerprint(factId.value),
                    ),
                    authorityChanged = authorityChanged,
                    forwardEpoch = forwardEpoch,
                    selfFactMatches = selfFactMatches,
                    selfFactInSnapshotFp = selfFactInSnapshotFp,
                    knownLocalId = knownLocalForDiag,
                )
            }
        }
        return AdmissionFactsCycleCheck(
            compatible = true,
            authorityChanged = authorityChanged,
            forwardEpoch = forwardEpoch,
            selfFactMatches = selfFactMatches,
            selfFactInSnapshotFp = selfFactInSnapshotFp,
            knownLocalId = knownLocalForDiag,
        )
    }

    private fun recordAdmissionFactsEpoch(session: TalkbackSession, snapshotRosterEpoch: Long) {
        if (session.type != SessionType.GROUP) return
        if (snapshotRosterEpoch > session.floorAdmissionFactsEpochWatermark) {
            session.floorAdmissionFactsEpochWatermark = snapshotRosterEpoch
        }
    }

    fun applyRemoteAdmissionFacts(
        session: TalkbackSession,
        facts: Map<String, String>,
        authorityModuleId: String,
        senderModuleId: String,
        snapshotRosterEpoch: Long,
        pruneToFactKeys: Boolean = false,
    ): AdmissionFactsApplyResult {
        if (senderModuleId != authorityModuleId) {
            return AdmissionFactsApplyResult(applied = false)
        }
        val previousFactsAuthority = session.floorAdmissionFactsAuthorityModuleId
        if (!admissionFactsEpochFloor(session, snapshotRosterEpoch, authorityModuleId)) {
            return AdmissionFactsApplyResult(applied = false, rejectedStaleEpoch = true)
        }
        if (session.type == SessionType.GROUP && snapshotRosterEpoch < session.rosterEpoch) {
            return AdmissionFactsApplyResult(applied = false, rejectedStaleEpoch = true)
        }
        val cycleCheck =
            checkAdmissionFactsCompatibleWithCurrentCycle(
                session,
                facts,
                snapshotRosterEpoch,
                incomingAuthorityModuleId = authorityModuleId,
            )
        if (!cycleCheck.compatible) {
            GroupFloorAdmissionDiag.logFactConflict(
                session,
                fromModuleId = senderModuleId,
                membershipAuthorityModuleId = authorityModuleId,
                floorAuthorityModuleId = session.floorAuthorityModuleId?.value,
                factsAuthorityModuleId = session.floorAdmissionFactsAuthorityModuleId,
                snapshotRosterEpoch = snapshotRosterEpoch,
                check = cycleCheck,
            )
            noteAuthorityAdmissionFactsForLocal(session, facts)
            return AdmissionFactsApplyResult(applied = false, rejectedCycleConflict = true)
        }
        maybeMigrateLocalAdmissionFromAuthorityFacts(
            session,
            facts,
            authorityModuleId,
            senderModuleId,
        )
        bindAdmissionFactsAuthority(session, authorityModuleId)
        val factsWriterHandover =
            previousFactsAuthority != null && previousFactsAuthority != authorityModuleId
        var applied = false
        val localModuleId = session.local.moduleId.value
        val watermarkBefore = session.floorAdmissionFactsEpochWatermark
        facts.forEach { (moduleId, rawId) ->
            val id = FloorAdmissionId.parse(rawId) ?: return@forEach
            if (moduleId == localModuleId) {
                if (tryConfirmLocalAdmissionFromAuthoritySnapshot(session, id)) {
                    applied = true
                }
                return@forEach
            }
            val record = session.memberFloorAdmissionByModule.getOrPut(moduleId) { MemberFloorAdmission() }
            if (record.activeId != id) {
                val previousActive = record.activeId
                record.activeId = id
                record.pendingId = null
                applied = true
                GroupFloorAdmissionDiag.logFactWrite(
                    session,
                    moduleId,
                    previousActive,
                    id,
                    source = "MEMBERSHIP_SNAPSHOT",
                    authorityModuleId = authorityModuleId,
                )
            }
        }
        if (pruneToFactKeys && facts.isNotEmpty() && snapshotRosterEpoch > watermarkBefore) {
            val factKeys = facts.keys
            session.memberFloorAdmissionByModule.keys.toList().forEach { moduleId ->
                if (moduleId == localModuleId) return@forEach
                if (moduleId in factKeys) return@forEach
                val record = session.memberFloorAdmissionByModule[moduleId] ?: return@forEach
                if (record.pendingId != null) return@forEach
                if (record.activeId == null) return@forEach
                session.memberFloorAdmissionByModule.remove(moduleId)
                GroupFloorAdmissionDiag.logFactWrite(
                    session,
                    moduleId,
                    record.activeId,
                    null,
                    source = "MEMBERSHIP_SNAPSHOT_PRUNE",
                    authorityModuleId = authorityModuleId,
                )
                applied = true
            }
        }
        if (applied || factsWriterHandover) {
            recordAdmissionFactsEpoch(session, snapshotRosterEpoch)
        }
        noteAuthorityAdmissionFactsForLocal(session, facts)
        return AdmissionFactsApplyResult(applied = applied || factsWriterHandover)
    }

    data class MembershipSnapshotDecision(
        val allowRoster: Boolean,
        val allowFloorAdopt: Boolean,
        val allowFactsWrite: Boolean,
        val localConfirmOnly: Boolean = false,
        val reason: String,
    ) {
        companion object {
            fun reject(reason: String) =
                MembershipSnapshotDecision(
                    allowRoster = false,
                    allowFloorAdopt = false,
                    allowFactsWrite = false,
                    reason = reason,
                )
        }
    }

    /**
     * Roster, floor adopt, and facts write are decided independently before mutation.
     */
    fun decideMembershipSnapshotApply(
        session: TalkbackSession,
        facts: Map<String, String>,
        snapshotRosterEpoch: Long,
        senderModuleId: String,
        rosterAuthorityId: String?,
        admissionAuthorityId: String?,
        bootstrapSnapshotAuthority: Boolean,
    ): MembershipSnapshotDecision {
        if (session.type != SessionType.GROUP) {
            return MembershipSnapshotDecision(
                allowRoster = true,
                allowFloorAdopt = true,
                allowFactsWrite = true,
                reason = "non_group",
            )
        }
        val local = session.local.moduleId.value
        val factsWriter =
            admissionAuthorityId?.takeIf { it.isNotBlank() && senderModuleId == it }
        val senderIsRosterAuthority =
            !rosterAuthorityId.isNullOrBlank() && senderModuleId == rosterAuthorityId
        if (!senderIsRosterAuthority) {
            return MembershipSnapshotDecision.reject("non_roster_sender")
        }
        val cycleIncoming = factsWriter ?: session.floorAdmissionFactsAuthorityModuleId
        val cycle =
            if (facts.isEmpty()) {
                AdmissionFactsCycleCheck(compatible = true)
            } else {
                checkAdmissionFactsCompatibleWithCurrentCycle(
                    session,
                    facts,
                    snapshotRosterEpoch,
                    cycleIncoming,
                )
            }
        val localCycleConflict =
            !cycle.compatible &&
                (cycle.conflict?.conflictType == AdmissionFactConflictType.LOCAL_ID_MISMATCH ||
                    cycle.conflict?.conflictType == AdmissionFactConflictType.INVALID_LOCAL_FACT) &&
                !cycle.authorityChanged

        if (qualifiesForLocalConfirmOnlyFromAdmissionSnapshot(
                session,
                facts,
                snapshotRosterEpoch,
                senderModuleId,
                admissionAuthorityId,
            )
        ) {
            return MembershipSnapshotDecision(
                allowRoster = false,
                allowFloorAdopt = false,
                allowFactsWrite = false,
                localConfirmOnly = true,
                reason = "low_epoch_local_confirm_only",
            )
        }

        if (localCycleConflict) {
            return MembershipSnapshotDecision.reject("local_admission_cycle_conflict")
        }

        val awaitingLocalAdmission =
            session.localGroupFloorAdmission.state == LocalFloorAdmissionState.ACCEPT_SENT ||
                session.localGroupFloorAdmission.state == LocalFloorAdmissionState.PENDING
        if (awaitingLocalAdmission &&
            snapshotRosterEpoch > session.rosterEpoch &&
            local !in facts.keys
        ) {
            return MembershipSnapshotDecision(
                allowRoster = false,
                allowFloorAdopt = false,
                allowFactsWrite = false,
                reason = "roster_deferred_missing_local_fact",
            )
        }

        if (bootstrapSnapshotAuthority) {
            return MembershipSnapshotDecision(
                allowRoster = true,
                allowFloorAdopt = true,
                allowFactsWrite = factsWriter != null && cycle.compatible,
                reason = "bootstrap_correction",
            )
        }

        if (factsWriter != null) {
            if (!cycle.compatible && !cycle.authorityChanged) {
                return MembershipSnapshotDecision.reject("admission_facts_cycle_conflict")
            }
            return MembershipSnapshotDecision(
                allowRoster = true,
                allowFloorAdopt = true,
                allowFactsWrite = true,
                reason = "admission_authority_snapshot",
            )
        }

        val piggybackFacts = facts.isNotEmpty()
        val remoteStalePiggyback = piggybackFacts && !cycle.compatible && !cycle.authorityChanged
        return MembershipSnapshotDecision(
            allowRoster = true,
            allowFloorAdopt = !remoteStalePiggyback,
            allowFactsWrite = false,
            reason = when {
                remoteStalePiggyback -> "roster_ok_suppress_stale_piggyback_facts"
                piggybackFacts -> "roster_ok_suppress_piggyback_facts"
                else -> "roster_ok"
            },
        )
    }

    /**
     * Admission authority may confirm the local ACCEPT_SENT candidate from a snapshot
     * without roster, remote facts, or watermark changes (split authority path included).
     */
    fun qualifiesForLocalConfirmOnlyFromAdmissionSnapshot(
        session: TalkbackSession,
        facts: Map<String, String>,
        snapshotRosterEpoch: Long,
        senderModuleId: String,
        admissionAuthorityId: String?,
    ): Boolean {
        if (session.type != SessionType.GROUP) return false
        if (admissionAuthorityId.isNullOrBlank() || senderModuleId != admissionAuthorityId) {
            return false
        }
        if (snapshotRosterEpoch >= session.rosterEpoch) return false
        val local = session.local.moduleId.value
        val localAdmission = session.localGroupFloorAdmission
        if (localAdmission.state != LocalFloorAdmissionState.ACCEPT_SENT) return false
        val candidate = localAdmission.admissionId ?: return false
        if (candidate.value in session.retiredLocalAdmissionIds) return false
        val factId =
            facts[local]?.let { FloorAdmissionId.parse(it) } ?: return false
        if (factId != candidate) return false
        val cycle =
            checkAdmissionFactsCompatibleWithCurrentCycle(
                session,
                facts,
                snapshotRosterEpoch,
                admissionAuthorityId,
            )
        return cycle.compatible
    }

    fun tryLocalConfirmOnlyFromSnapshot(
        session: TalkbackSession,
        facts: Map<String, String>,
        authorityModuleId: String,
        senderModuleId: String,
    ): Boolean {
        if (senderModuleId != authorityModuleId) return false
        val local = session.local.moduleId.value
        val id = facts[local]?.let { FloorAdmissionId.parse(it) } ?: return false
        return tryConfirmLocalAdmissionFromAuthoritySnapshot(session, id)
    }

    fun remoteAdmissionFactsWouldBePruned(
        session: TalkbackSession,
        facts: Map<String, String>,
        pruneToFactKeys: Boolean,
    ): Boolean {
        if (!pruneToFactKeys || facts.isEmpty()) return false
        val localModuleId = session.local.moduleId.value
        session.memberFloorAdmissionByModule.forEach { (moduleId, record) ->
            if (moduleId == localModuleId) return@forEach
            if (moduleId in facts.keys) return@forEach
            if (record.pendingId != null) return@forEach
            if (record.activeId != null) return true
        }
        return false
    }

    fun admissionFactsApplyNeeded(
        session: TalkbackSession,
        facts: Map<String, String>,
        snapshotRosterEpoch: Long,
        incomingAuthorityModuleId: String?,
        pruneToFactKeys: Boolean,
    ): Boolean {
        if (facts.isEmpty()) return false
        if (!admissionFactsCompatibleWithCurrentCycle(
                session,
                facts,
                snapshotRosterEpoch,
                incomingAuthorityModuleId,
            )
        ) {
            return false
        }
        if (!admissionFactsEpochFloor(session, snapshotRosterEpoch, incomingAuthorityModuleId)) {
            return false
        }
        if (session.type == SessionType.GROUP && snapshotRosterEpoch < session.rosterEpoch) {
            return false
        }
        if (!incomingAuthorityModuleId.isNullOrBlank() &&
            incomingAuthorityModuleId != session.floorAdmissionFactsAuthorityModuleId
        ) {
            return true
        }
        facts.forEach { (moduleId, rawId) ->
            val id = FloorAdmissionId.parse(rawId) ?: return@forEach
            if (activeAdmissionId(session, moduleId) != id) return true
        }
        return remoteAdmissionFactsWouldBePruned(session, facts, pruneToFactKeys)
    }

    fun admissionFactsChanged(
        session: TalkbackSession,
        facts: Map<String, String>,
        snapshotRosterEpoch: Long,
        incomingAuthorityModuleId: String? = null,
        pruneToFactKeys: Boolean = false,
    ): Boolean =
        admissionFactsApplyNeeded(
            session,
            facts,
            snapshotRosterEpoch,
            incomingAuthorityModuleId,
            pruneToFactKeys,
        )

    fun scheduleNextResyncAttempt(session: TalkbackSession, nowMs: Long) {
        session.lastFloorAdmissionResyncAttemptMs = nowMs
        val next =
            if (session.floorAdmissionResyncBackoffMs <= 0L) {
                INITIAL_RESYNC_BACKOFF_MS
            } else {
                (session.floorAdmissionResyncBackoffMs * 2).coerceAtMost(MAX_RESYNC_BACKOFF_MS)
            }
        session.floorAdmissionResyncBackoffMs = next
    }

    fun shouldAttemptResync(session: TalkbackSession, nowMs: Long): Boolean {
        if (!localAdmissionNeedsAuthorityConfirm(session) &&
            !localActiveAdmissionUnconfirmed(session)
        ) {
            return false
        }
        return nowMs - session.lastFloorAdmissionResyncAttemptMs >= session.floorAdmissionResyncBackoffMs
    }
}