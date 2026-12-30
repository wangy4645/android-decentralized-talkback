package com.talkback.core.session

/**
 * R1.2.4.2-B1: local ACTIVE admission id carried in scoped GROUP HELLO (observation only).
 */
object GroupHelloSenderActiveAdmission {

    fun senderActiveAdmissionIdForSession(session: TalkbackSession): String? {
        if (session.type != SessionType.GROUP || !session.accepted) return null
        val local = session.localGroupFloorAdmission
        if (local.state != LocalFloorAdmissionState.ACTIVE) return null
        val id = local.admissionId ?: return null
        if (id.value in session.retiredLocalAdmissionIds) return null
        return id.value
    }
}

enum class GroupAdmissionReadyObservationStatus {
    /** Declared ACTIVE on wire; not expired. */
    READY,
    /** Capable peer omitted declaration after prior capability, or explicit revoke. */
    REVOKED,
    /** Legacy peer or never declared; must not count as eligible for B2. */
    UNKNOWN,
    /** READY observation aged out. */
    EXPIRED,
}

data class GroupAdmissionReadyObservation(
    val sessionId: String,
    val senderModuleId: String,
    val status: GroupAdmissionReadyObservationStatus,
    val admissionId: String?,
    val lastSignalTimestampMs: Long,
    val senderOnlineSinceMs: Long?,
    val peerSupportsDeclaration: Boolean,
    val observedAtMs: Long,
)

/**
 * Short-term memory of remote sender ACTIVE declarations for successor eligibility (B2).
 * Does not mutate admission facts or floor authority.
 */
class GroupAdmissionReadyObservationStore(
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    private val byKey = linkedMapOf<String, GroupAdmissionReadyObservation>()

    fun observation(sessionId: String, senderModuleId: String, nowMs: Long): GroupAdmissionReadyObservation? {
        val obs = byKey[key(sessionId, senderModuleId)] ?: return null
        if (obs.status == GroupAdmissionReadyObservationStatus.READY &&
            nowMs - obs.observedAtMs > ttlMs
        ) {
            val expired =
                obs.copy(
                    status = GroupAdmissionReadyObservationStatus.EXPIRED,
                    admissionId = null,
                )
            byKey[key(sessionId, senderModuleId)] = expired
            return expired
        }
        return obs
    }

    fun isReady(sessionId: String, senderModuleId: String, nowMs: Long): Boolean =
        observation(sessionId, senderModuleId, nowMs)?.let {
            it.status == GroupAdmissionReadyObservationStatus.READY && !it.admissionId.isNullOrBlank()
        } == true

    fun applyFromHello(
        sessionId: String,
        senderModuleId: String,
        declarationFieldPresent: Boolean,
        declaredAdmissionId: String?,
        signalTimestampMs: Long,
        senderOnlineSinceMs: Long?,
        nowMs: Long,
    ): GroupAdmissionReadyObservation? {
        val mapKey = key(sessionId, senderModuleId)
        val previous = byKey[mapKey]
        if (previous != null && signalTimestampMs < previous.lastSignalTimestampMs) {
            return previous
        }
        if (previous?.status == GroupAdmissionReadyObservationStatus.READY &&
            previous.senderOnlineSinceMs != null &&
            senderOnlineSinceMs != null &&
            senderOnlineSinceMs != previous.senderOnlineSinceMs &&
            signalTimestampMs >= previous.lastSignalTimestampMs
        ) {
            val revoked =
                GroupAdmissionReadyObservation(
                    sessionId = sessionId,
                    senderModuleId = senderModuleId,
                    status = GroupAdmissionReadyObservationStatus.REVOKED,
                    admissionId = null,
                    lastSignalTimestampMs = signalTimestampMs,
                    senderOnlineSinceMs = senderOnlineSinceMs,
                    peerSupportsDeclaration = true,
                    observedAtMs = nowMs,
                )
            byKey[mapKey] = revoked
            if (declarationFieldPresent && !declaredAdmissionId.isNullOrBlank()) {
                return applyReady(
                    sessionId,
                    senderModuleId,
                    declaredAdmissionId,
                    signalTimestampMs,
                    senderOnlineSinceMs,
                    nowMs,
                )
            }
            return revoked
        }
        if (declarationFieldPresent && !declaredAdmissionId.isNullOrBlank()) {
            return applyReady(
                sessionId,
                senderModuleId,
                declaredAdmissionId,
                signalTimestampMs,
                senderOnlineSinceMs,
                nowMs,
            )
        }
        val peerSupports =
            declarationFieldPresent ||
                (previous?.peerSupportsDeclaration == true)
        val status =
            when {
                !peerSupports -> GroupAdmissionReadyObservationStatus.UNKNOWN
                else -> GroupAdmissionReadyObservationStatus.REVOKED
            }
        val next =
            GroupAdmissionReadyObservation(
                sessionId = sessionId,
                senderModuleId = senderModuleId,
                status = status,
                admissionId = null,
                lastSignalTimestampMs = signalTimestampMs,
                senderOnlineSinceMs = senderOnlineSinceMs,
                peerSupportsDeclaration = peerSupports,
                observedAtMs = nowMs,
            )
        byKey[mapKey] = next
        return next
    }

    fun clearSession(sessionId: String) {
        byKey.keys.removeIf { it.startsWith("$sessionId|") }
    }

    fun clearMember(sessionId: String, senderModuleId: String) {
        byKey.remove(key(sessionId, senderModuleId))
    }

    private fun applyReady(
        sessionId: String,
        senderModuleId: String,
        declaredAdmissionId: String,
        signalTimestampMs: Long,
        senderOnlineSinceMs: Long?,
        nowMs: Long,
    ): GroupAdmissionReadyObservation {
        val next =
            GroupAdmissionReadyObservation(
                sessionId = sessionId,
                senderModuleId = senderModuleId,
                status = GroupAdmissionReadyObservationStatus.READY,
                admissionId = declaredAdmissionId,
                lastSignalTimestampMs = signalTimestampMs,
                senderOnlineSinceMs = senderOnlineSinceMs,
                peerSupportsDeclaration = true,
                observedAtMs = nowMs,
            )
        byKey[key(sessionId, senderModuleId)] = next
        return next
    }

    private fun key(sessionId: String, senderModuleId: String) = "$sessionId|$senderModuleId"

    companion object {
        const val DEFAULT_TTL_MS = 120_000L
    }
}