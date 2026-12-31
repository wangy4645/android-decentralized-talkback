package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.qos.IceConnectivity

/**
 * Pure helpers for Distributed Talkgroup Membership (V1.2).
 * Coordinator supplies ICE liveness; these functions stay discovery-agnostic.
 */
object GroupMembershipSupport {

    const val INITIAL_ROSTER_EPOCH = 1L

    data class GroupMemberIdentityRebound(
        val oldEndpoint: EndpointAddress,
        val newEndpoint: EndpointAddress
    )

    fun membershipState(session: TalkbackSession, moduleId: String): GroupMemberReachability =
        session.membershipStateByModule[moduleId] ?: GroupMemberReachability.ONLINE

    fun isEvicted(session: TalkbackSession, moduleId: String): Boolean =
        membershipState(session, moduleId) == GroupMemberReachability.EVICTED

    /**
     * INV-MEM-001 (GROUP): member with evidence of prior successful membership, not bootstrap prefill.
     * Bootstrap invitees stay on [session.groupMembers] before first ACCEPT / mesh completion.
     */
    fun hasRemoteAuthorityRosterConfirmation(session: TalkbackSession): Boolean {
        val local = session.local.moduleId.value
        return session.authorityRosterConfirmedAtEpochByModule.keys.any { it != local }
    }

    fun isAuthorityRosterConfirmedMember(session: TalkbackSession, moduleId: String): Boolean {
        if (moduleId == session.local.moduleId.value) return false
        if (isEvicted(session, moduleId)) return false
        if (canonicalMemberModuleIds(session).none { it.value == moduleId }) return false
        return session.authorityRosterConfirmedAtEpochByModule.containsKey(moduleId)
    }

    fun recordAuthorityRosterConfirmation(
        session: TalkbackSession,
        rosterEpoch: Long,
        memberModuleIds: Collection<String>,
        pruneAbsentFromSnapshot: Boolean = false,
    ) {
        val remote = memberModuleIds.filter { it != session.local.moduleId.value }.toSet()
        if (pruneAbsentFromSnapshot) {
            session.authorityRosterConfirmedAtEpochByModule.keys
                .filter { it !in remote }
                .forEach { session.authorityRosterConfirmedAtEpochByModule.remove(it) }
        }
        remote.forEach { session.authorityRosterConfirmedAtEpochByModule[it] = rosterEpoch }
    }

    fun clearAuthorityRosterConfirmation(session: TalkbackSession, moduleId: String) {
        session.authorityRosterConfirmedAtEpochByModule.remove(moduleId)
    }

    private fun noteAuthorityMembershipSnapshotEpoch(
        session: TalkbackSession,
        membershipAuthorityModuleId: String,
        rosterEpoch: Long,
    ) {
        if (session.membershipAuthoritySnapshotWatermarkModuleId != membershipAuthorityModuleId) {
            session.membershipAuthoritySnapshotWatermarkModuleId = membershipAuthorityModuleId
            session.membershipAuthoritySnapshotWatermarkMaxEpoch = rosterEpoch
        } else {
            session.membershipAuthoritySnapshotWatermarkMaxEpoch =
                maxOf(session.membershipAuthoritySnapshotWatermarkMaxEpoch, rosterEpoch)
        }
    }

    private fun isStaleMembershipAuthoritySnapshot(
        session: TalkbackSession,
        membershipAuthorityModuleId: String,
        rosterEpoch: Long,
    ): Boolean {
        val wmId = session.membershipAuthoritySnapshotWatermarkModuleId ?: return false
        if (wmId != membershipAuthorityModuleId) return false
        return rosterEpoch < session.membershipAuthoritySnapshotWatermarkMaxEpoch
    }

    /** Same-epoch duplicate from membership authority that re-confirmed roster (not history watermark reject). */
    fun isSameEpochAuthorityRosterReconfirm(
        session: TalkbackSession,
        rosterEpoch: Long,
        memberModuleIds: Collection<String>,
        senderModuleId: String,
        authorityModuleId: String,
    ): Boolean {
        if (senderModuleId != authorityModuleId) return false
        if (isStaleMembershipAuthoritySnapshot(session, authorityModuleId, rosterEpoch)) return false
        val channelId = session.channelId ?: return false
        if (rosterEpoch != session.rosterEpoch) return false
        val remoteHash = memberHash(channelId, rosterEpoch, memberModuleIds)
        return remoteHash == memberHashForSession(session)
    }

    fun isEstablishedGroupMember(session: TalkbackSession, moduleId: String): Boolean {
        if (moduleId == session.local.moduleId.value) return false
        if (canonicalMemberModuleIds(session).none { it.value == moduleId }) return false
        if (isAuthorityRosterConfirmedMember(session, moduleId)) return true
        val invite = session.participants[moduleId]?.invite
        if (invite == InviteState.INVITING || invite == InviteState.RINGING) {
            val hasActiveAdmission =
                session.memberFloorAdmissionByModule[moduleId]?.activeId != null
            if (moduleId !in session.meshCompletedModules &&
                !session.admittedPeerHistory.containsKey(moduleId) &&
                !hasActiveAdmission
            ) {
                return false
            }
        }
        if (moduleId in session.meshCompletedModules) return true
        if (session.admittedPeerHistory.containsKey(moduleId)) return true
        if (session.memberFloorAdmissionByModule[moduleId]?.activeId != null) return true
        if (invite == InviteState.ACCEPTED) return true
        if (membershipState(session, moduleId) == GroupMemberReachability.SUSPECT) return true
        return false
    }

    fun isIceAlive(iceState: String?): Boolean = IceConnectivity.isConnected(iceState)

    /**
     * Active for control/media/transmit: ONLINE, or SUSPECT while ICE is still alive.
     */
    fun isActiveMember(
        session: TalkbackSession,
        moduleId: String,
        iceState: String?
    ): Boolean {
        if (moduleId == session.local.moduleId.value) return true
        return when (membershipState(session, moduleId)) {
            GroupMemberReachability.EVICTED -> false
            GroupMemberReachability.SUSPECT -> isIceAlive(iceState)
            GroupMemberReachability.ONLINE -> when {
                iceState == null -> true
                IceConnectivity.isNegotiating(iceState) -> true
                else -> isIceAlive(iceState)
            }
        }
    }

    fun canonicalMemberModuleIds(session: TalkbackSession): Set<ModuleId> =
        session.groupMembers
            .map { it.moduleId }
            .filter { !isEvicted(session, it.value) }
            .toSet()

    /** Canonical roster endpoints (excludes EVICTED); excludes pending invitees. */
    fun canonicalRosterEndpoints(session: TalkbackSession): List<EndpointAddress> =
        session.groupMembers.filter { !isEvicted(session, it.moduleId.value) }

    fun canonicalMemberKeys(session: TalkbackSession): List<String> =
        canonicalRosterEndpoints(session).map { it.key }

    fun activeMemberModuleIds(
        session: TalkbackSession,
        iceStateForModule: (String) -> String?
    ): Set<ModuleId> {
        val ids = linkedSetOf<ModuleId>()
        ids.add(session.local.moduleId)
        canonicalMemberModuleIds(session).forEach { moduleId ->
            if (moduleId == session.local.moduleId) return@forEach
            if (isActiveMember(session, moduleId.value, iceStateForModule(moduleId.value))) {
                ids.add(moduleId)
            }
        }
        return ids
    }

    fun bumpRosterEpoch(session: TalkbackSession): Long {
        session.rosterEpoch += 1L
        return session.rosterEpoch
    }

    fun ensureMembershipEntry(session: TalkbackSession, moduleId: String) {
        if (moduleId == session.local.moduleId.value) return
        if (moduleId !in session.membershipStateByModule) {
            session.membershipStateByModule[moduleId] = GroupMemberReachability.ONLINE
        }
    }

    fun markSuspect(session: TalkbackSession, moduleId: String, nowMs: Long) {
        if (moduleId == session.local.moduleId.value) return
        if (isEvicted(session, moduleId)) return
        if (membershipState(session, moduleId) == GroupMemberReachability.SUSPECT) return
        session.membershipStateByModule[moduleId] = GroupMemberReachability.SUSPECT
        session.suspectSinceMsByModule[moduleId] = nowMs
    }

    fun markOnline(session: TalkbackSession, moduleId: String) {
        if (moduleId == session.local.moduleId.value) return
        if (isEvicted(session, moduleId)) return
        session.membershipStateByModule[moduleId] = GroupMemberReachability.ONLINE
        session.suspectSinceMsByModule.remove(moduleId)
    }

    fun markEvicted(session: TalkbackSession, moduleId: String) {
        if (moduleId == session.local.moduleId.value) return
        session.membershipStateByModule[moduleId] = GroupMemberReachability.EVICTED
        session.suspectSinceMsByModule.remove(moduleId)
        clearAuthorityRosterConfirmation(session, moduleId)
    }

    fun syncMembershipFromGroupMembers(session: TalkbackSession) {
        val memberIds = session.groupMembers.map { it.moduleId.value }.toSet()
        memberIds.forEach { ensureMembershipEntry(session, it) }
        session.membershipStateByModule.keys.toList().forEach { id ->
            if (id !in memberIds && !isEvicted(session, id)) {
                session.membershipStateByModule.remove(id)
                session.suspectSinceMsByModule.remove(id)
            }
        }
    }

    fun applyGroupMembersList(session: TalkbackSession, members: List<EndpointAddress>) {
        session.groupMembers = members
        session.memberModules.clear()
        members.map { it.moduleId }.forEach { session.memberModules.add(it) }
        syncMembershipFromGroupMembers(session)
        PairwiseMeshAdmissionSupport.reconcile(session)
    }

    /**
     * Drop one canonical member from the authority roster. Control-plane only:
     * does not bump [TalkbackSession.rosterEpoch], release media, or mutate invite ICE.
     */
    fun removeCanonicalMember(session: TalkbackSession, moduleId: String) {
        if (moduleId == session.local.moduleId.value) return
        session.groupMembers = session.groupMembers.filter { it.moduleId.value != moduleId }
        session.memberModules.remove(ModuleId(moduleId))
        session.membershipStateByModule.remove(moduleId)
        session.suspectSinceMsByModule.remove(moduleId)
        session.pendingInviteeEndpoints.remove(moduleId)
    }

    fun ensureCanonicalMember(session: TalkbackSession, endpoint: EndpointAddress) {
        val moduleId = endpoint.moduleId.value
        if (moduleId == session.local.moduleId.value) return
        if (session.groupMembers.none { it.moduleId.value == moduleId }) {
            session.groupMembers = session.groupMembers + endpoint
        }
        session.memberModules.add(endpoint.moduleId)
        ensureMembershipEntry(session, moduleId)
        session.pendingInviteeEndpoints.remove(moduleId)
    }

    /**
     * R35: replace stale endpoint binding for [moduleId] when verified HELLO reports a new endpointId.
     * Single key per module — no merge of old and new keys.
     */
    fun replaceGroupMemberEndpoint(
        session: TalkbackSession,
        moduleId: String,
        endpointId: EndpointId
    ): GroupMemberIdentityRebound? {
        val existing = session.groupMembers.find { it.moduleId.value == moduleId } ?: return null
        if (existing.endpointId == endpointId) return null
        val newEndpoint = EndpointAddress(existing.moduleId, endpointId)
        session.groupMembers = session.groupMembers.map { member ->
            if (member.moduleId.value == moduleId) newEndpoint else member
        }
        session.pendingInviteeEndpoints[moduleId]?.let {
            session.pendingInviteeEndpoints[moduleId] = newEndpoint
        }
        syncMembershipFromGroupMembers(session)
        return GroupMemberIdentityRebound(existing, newEndpoint)
    }

    enum class MembershipSnapshotApplyResult {
        APPLIED,
        IGNORED_STALE,
        IGNORED_NOT_AUTHORITY
    }

    /**
     * Apply authority membership snapshot (control plane only — no media teardown).
     */
    fun applyMembershipSnapshot(
        session: TalkbackSession,
        rosterEpoch: Long,
        anchorEpoch: Long,
        members: List<EndpointAddress>,
        senderModuleId: String,
        authorityModuleId: String,
        /** ADR-0036: conference recovery rejects out-of-order epoch regression. */
        monotonicEpoch: Boolean = false
    ): MembershipSnapshotApplyResult {
        val channelId = session.channelId ?: return MembershipSnapshotApplyResult.IGNORED_STALE
        if (senderModuleId != authorityModuleId) {
            return MembershipSnapshotApplyResult.IGNORED_NOT_AUTHORITY
        }
        if (monotonicEpoch && rosterEpoch < session.rosterEpoch) {
            return MembershipSnapshotApplyResult.IGNORED_STALE
        }
        val memberIds = members.map { it.moduleId.value }
        val fromAuthority = senderModuleId == authorityModuleId
        if (fromAuthority &&
            isStaleMembershipAuthoritySnapshot(session, authorityModuleId, rosterEpoch)
        ) {
            return MembershipSnapshotApplyResult.IGNORED_STALE
        }
        val remoteHash = memberHash(channelId, rosterEpoch, memberIds)
        val localHash = memberHashForSession(session)
        // Same epoch is not enough to ignore: digest must also match. Leave+rejoin that
        // restores the prior member set must bump rosterEpoch so the snapshot applies.
        if (rosterEpoch == session.rosterEpoch && remoteHash == localHash) {
            if (fromAuthority) {
                recordAuthorityRosterConfirmation(
                    session,
                    rosterEpoch,
                    memberIds,
                    pruneAbsentFromSnapshot = false,
                )
                noteAuthorityMembershipSnapshotEpoch(session, authorityModuleId, rosterEpoch)
            }
            return MembershipSnapshotApplyResult.IGNORED_STALE
        }
        applyGroupMembersList(session, members)
        session.memberModules.add(session.local.moduleId)
        session.rosterEpoch = rosterEpoch
        if (fromAuthority) {
            recordAuthorityRosterConfirmation(
                session,
                rosterEpoch,
                memberIds,
                pruneAbsentFromSnapshot = true,
            )
            noteAuthorityMembershipSnapshotEpoch(session, authorityModuleId, rosterEpoch)
        }
        if (anchorEpoch > 0L) {
            session.anchorEpoch = anchorEpoch
        }
        memberIds.forEach { session.pendingInviteeEndpoints.remove(it) }
        return MembershipSnapshotApplyResult.APPLIED
    }

    /** FNV-1a 32-bit over channelId + rosterEpoch + sorted canonical module ids (no anchorEpoch). */
    fun memberHash(channelId: String, rosterEpoch: Long, canonicalModuleIds: Collection<String>): Int {
        val sorted = canonicalModuleIds.sorted()
        var hash = 0x811C9DC5.toInt()
        fun mix(value: Int) {
            hash = hash xor value
            hash *= 0x01000193
        }
        channelId.forEach { mix(it.code) }
        mix((rosterEpoch shr 32).toInt())
        mix(rosterEpoch.toInt())
        sorted.forEach { id ->
            id.forEach { ch -> mix(ch.code) }
            mix(0)
        }
        return hash
    }

    fun memberHashForSession(session: TalkbackSession): Int {
        val channelId = session.channelId ?: return 0
        val ids = canonicalMemberModuleIds(session).map { it.value }
        return memberHash(channelId, session.rosterEpoch, ids)
    }
}
