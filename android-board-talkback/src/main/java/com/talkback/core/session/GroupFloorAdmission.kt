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

object GroupFloorAdmissionSupport {

    private const val INITIAL_RESYNC_BACKOFF_MS = 500L
    private const val MAX_RESYNC_BACKOFF_MS = 8_000L

    fun ensureHostSelfActive(session: TalkbackSession, localModuleId: String) {
        if (session.type != SessionType.GROUP) return
        val record = session.memberFloorAdmissionByModule.getOrPut(localModuleId) { MemberFloorAdmission() }
        if (record.activeId != null) return
        val id = FloorAdmissionId.generate()
        record.activeId = id
        record.pendingId = null
        session.localGroupFloorAdmission.state = LocalFloorAdmissionState.ACTIVE
        session.localGroupFloorAdmission.admissionId = id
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
            record.activeId = admissionId
            record.pendingId = null
        }
        return verdict
    }

    fun revokeMemberAdmission(session: TalkbackSession, moduleId: String) {
        session.memberFloorAdmissionByModule.remove(moduleId)
        if (moduleId == session.local.moduleId.value) {
            session.localGroupFloorAdmission.state = LocalFloorAdmissionState.NONE
            session.localGroupFloorAdmission.admissionId = null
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
        local.state = LocalFloorAdmissionState.PENDING
        local.admissionId = id
        session.groupFloorControlObservedAdmissionId = null
        session.pendingPreemptionNotice = null
        session.lastConsumedPreemptionNoticeKey = null
        session.floorAdmissionResyncBackoffMs = INITIAL_RESYNC_BACKOFF_MS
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
        local.admissionId = admissionId
        local.state = LocalFloorAdmissionState.ACTIVE
        val record = session.memberFloorAdmissionByModule.getOrPut(localModuleId) { MemberFloorAdmission() }
        record.activeId = admissionId
        record.pendingId = null
        session.floorAdmissionResyncBackoffMs = 0L
        return true
    }

    fun bindAdmissionFactsAuthority(session: TalkbackSession, authorityModuleId: String) {
        if (session.floorAdmissionFactsAuthorityModuleId != authorityModuleId) {
            session.floorAdmissionFactsAuthorityModuleId = authorityModuleId
            session.floorAdmissionFactsEpochWatermark = 0L
        }
    }

    private fun admissionFactsEpochFloor(session: TalkbackSession, snapshotRosterEpoch: Long): Boolean {
        if (session.type != SessionType.GROUP) return true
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
        val localModuleId = session.local.moduleId.value
        val isFloorAuthority = session.floorAuthorityModuleId?.value == localModuleId
        if (!isFloorAuthority) {
            val active = localActiveAdmissionId(session) ?: return false
            val wireTarget = digest.targetAdmissionId
            if (wireTarget.isNullOrBlank() || wireTarget != active.value) {
                return false
            }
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
    ): Boolean {
        if (facts.isEmpty()) return true
        val localModuleId = session.local.moduleId.value
        val watermark = session.floorAdmissionFactsEpochWatermark
        val forwardEpoch = snapshotRosterEpoch > watermark
        facts[localModuleId]?.let { raw ->
            val factId = FloorAdmissionId.parse(raw) ?: return false
            val localAdmission = session.localGroupFloorAdmission
            val knownLocal =
                localActiveAdmissionId(session)
                    ?: activeAdmissionId(session, localModuleId)
                    ?: localAdmissionCandidateId(session)
            if (knownLocal != null &&
                localAdmission.state != LocalFloorAdmissionState.NONE &&
                factId != knownLocal
            ) {
                return false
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
                return false
            }
            if (record == null &&
                watermark > 0L &&
                session.groupMembers.any { it.moduleId.value == moduleId } &&
                snapshotRosterEpoch < watermark
            ) {
                return false
            }
        }
        return true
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
        if (!admissionFactsEpochFloor(session, snapshotRosterEpoch)) {
            return AdmissionFactsApplyResult(applied = false, rejectedStaleEpoch = true)
        }
        if (session.type == SessionType.GROUP && snapshotRosterEpoch < session.rosterEpoch) {
            return AdmissionFactsApplyResult(applied = false, rejectedStaleEpoch = true)
        }
        if (!admissionFactsCompatibleWithCurrentCycle(session, facts, snapshotRosterEpoch)) {
            return AdmissionFactsApplyResult(applied = false, rejectedCycleConflict = true)
        }
        bindAdmissionFactsAuthority(session, authorityModuleId)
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
                record.activeId = id
                record.pendingId = null
                applied = true
            }
        }
        if (pruneToFactKeys && facts.isNotEmpty() && snapshotRosterEpoch > watermarkBefore) {
            val factKeys = facts.keys
            session.memberFloorAdmissionByModule.keys.toList().forEach { moduleId ->
                if (moduleId == localModuleId) return@forEach
                if (moduleId !in factKeys) {
                    session.memberFloorAdmissionByModule.remove(moduleId)
                    applied = true
                }
            }
        }
        if (applied) {
            recordAdmissionFactsEpoch(session, snapshotRosterEpoch)
        }
        return AdmissionFactsApplyResult(applied = applied)
    }

    fun admissionFactsChanged(
        session: TalkbackSession,
        facts: Map<String, String>,
        snapshotRosterEpoch: Long,
    ): Boolean {
        if (!admissionFactsCompatibleWithCurrentCycle(session, facts, snapshotRosterEpoch)) {
            return false
        }
        if (!admissionFactsEpochFloor(session, snapshotRosterEpoch)) {
            return false
        }
        if (session.type == SessionType.GROUP && snapshotRosterEpoch < session.rosterEpoch) {
            return false
        }
        if (facts.isEmpty()) return false
        facts.forEach { (moduleId, rawId) ->
            val id = FloorAdmissionId.parse(rawId) ?: return@forEach
            if (activeAdmissionId(session, moduleId) != id) return true
        }
        return false
    }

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
        if (session.localGroupFloorAdmission.state != LocalFloorAdmissionState.ACCEPT_SENT) {
            return false
        }
        return nowMs - session.lastFloorAdmissionResyncAttemptMs >= session.floorAdmissionResyncBackoffMs
    }
}