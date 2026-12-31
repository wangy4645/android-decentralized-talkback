package com.talkback.core.session

import com.talkback.core.model.ModuleId

/**
 * R1.2.4.2-B2: successor eligibility without widening admission or roster authority.
 */
object GroupFloorSuccessorSupport {

    fun localEstablishedActive(session: TalkbackSession, localModuleId: String): Boolean {
        if (session.type != SessionType.GROUP || !session.accepted) return false
        if (session.local.moduleId.value != localModuleId) return false
        if (GroupMembershipSupport.canonicalMemberModuleIds(session).none { it.value == localModuleId }) {
            return false
        }
        val local = session.localGroupFloorAdmission
        if (local.state != LocalFloorAdmissionState.ACTIVE) return false
        return local.admissionId != null && local.admissionId!!.value !in session.retiredLocalAdmissionIds
    }

    fun remoteAdmissionConsistent(
        session: TalkbackSession,
        moduleId: String,
        declaredAdmissionId: String?,
    ): Boolean {
        if (declaredAdmissionId.isNullOrBlank()) return false
        val known = GroupFloorAdmissionSupport.activeAdmissionId(session, moduleId)?.value
        return known != null && known == declaredAdmissionId
    }

    fun remoteSuccessionEligible(
        session: TalkbackSession,
        store: GroupAdmissionReadyObservationStore,
        moduleId: String,
        nowMs: Long,
        nowElapsedMs: Long,
    ): Boolean {
        if (!GroupMembershipSupport.isEstablishedGroupMember(session, moduleId)) return false
        if (moduleId in session.retiredFloorAuthorityModuleIds) return false
        val obs =
            store.observation(
                session.id,
                session.groupAdmissionReadyScope,
                moduleId,
                nowMs,
            ) ?: return false
        if (!store.isSuccessionEligible(session.id, session.groupAdmissionReadyScope, moduleId, nowMs, nowElapsedMs)) {
            return false
        }
        return remoteAdmissionConsistent(session, moduleId, obs.admissionId)
    }

    fun eligibleSuccessor(
        session: TalkbackSession,
        store: GroupAdmissionReadyObservationStore,
        liveMembers: Set<ModuleId>,
        localModuleId: ModuleId,
        membershipAuthorityId: String?,
        electAmong: (Collection<ModuleId>) -> ModuleId?,
        nowMs: Long,
        nowElapsedMs: Long,
    ): ModuleId? {
        val eligible =
            liveMembers
                .filter { it.value !in session.retiredFloorAuthorityModuleIds }
                .filter { module ->
                    if (module == localModuleId) {
                        localEstablishedActive(session, localModuleId.value)
                    } else {
                        remoteSuccessionEligible(
                            session,
                            store,
                            module.value,
                            nowMs,
                            nowElapsedMs,
                        )
                    }
                }
                .toSet()
        if (eligible.isEmpty()) return null
        membershipAuthorityId
            ?.let { ModuleId(it) }
            ?.takeIf { it in eligible }
            ?.let { return it }
        return electAmong(eligible)
    }

    /** Deterministic tie-break among already eligibility-filtered members (no implicit local). */
    fun electAmongEligible(candidates: Collection<ModuleId>): ModuleId? =
        candidates.minByOrNull { it.value }
}