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
    READY,
    REVOKED,
    UNKNOWN,
    EXPIRED,
}

data class GroupAdmissionReadyObservation(
    val sessionId: String,
    val sessionScope: Long,
    val senderModuleId: String,
    val status: GroupAdmissionReadyObservationStatus,
    val admissionId: String?,
    val lastSignalTimestampMs: Long,
    val rejectReadyAtOrBeforeTimestampMs: Long,
    val senderOnlineSinceMs: Long?,
    val peerSupportsDeclaration: Boolean,
    val memberEvicted: Boolean,
    val observedAtMs: Long,
    val lastFreshReadyAtElapsedMs: Long,
)

/**
 * Short-term memory of remote sender ACTIVE declarations (B2 consumes via [isSuccessionEligible]).
 */
class GroupAdmissionReadyObservationStore(
    private val retentionMs: Long = DEFAULT_RETENTION_MS,
    private val successionFreshnessMs: Long = DEFAULT_SUCCESSION_FRESHNESS_MS,
) {
    private val byKey = linkedMapOf<String, GroupAdmissionReadyObservation>()

    fun observation(
        sessionId: String,
        sessionScope: Long,
        senderModuleId: String,
        nowMs: Long,
    ): GroupAdmissionReadyObservation? {
        val mapKey = key(sessionId, sessionScope, senderModuleId)
        val obs = byKey[mapKey] ?: return null
        if (obs.status == GroupAdmissionReadyObservationStatus.READY &&
            nowMs - obs.observedAtMs > retentionMs
        ) {
            val expired =
                obs.copy(
                    status = GroupAdmissionReadyObservationStatus.EXPIRED,
                    admissionId = null,
                )
            byKey[mapKey] = expired
            return expired
        }
        return obs
    }

    fun isReady(
        sessionId: String,
        sessionScope: Long,
        senderModuleId: String,
        nowMs: Long,
    ): Boolean {
        val obs = observation(sessionId, sessionScope, senderModuleId, nowMs) ?: return false
        return obs.status == GroupAdmissionReadyObservationStatus.READY &&
            !obs.admissionId.isNullOrBlank()
    }

    fun isSuccessionEligible(
        sessionId: String,
        sessionScope: Long,
        senderModuleId: String,
        nowMs: Long,
        nowElapsedMs: Long,
    ): Boolean {
        val obs = observation(sessionId, sessionScope, senderModuleId, nowMs) ?: return false
        if (obs.status != GroupAdmissionReadyObservationStatus.READY) return false
        if (obs.memberEvicted) return false
        if (obs.admissionId.isNullOrBlank()) return false
        return nowElapsedMs - obs.lastFreshReadyAtElapsedMs <= successionFreshnessMs
    }

    fun applyFromHello(
        sessionId: String,
        sessionScope: Long,
        senderModuleId: String,
        declarationFieldPresent: Boolean,
        declaredAdmissionId: String?,
        signalTimestampMs: Long,
        senderOnlineSinceMs: Long?,
        nowMs: Long,
        nowElapsedMs: Long,
    ): GroupAdmissionReadyObservation? {
        val mapKey = key(sessionId, sessionScope, senderModuleId)
        val previous = byKey[mapKey]
        if (shouldRejectLateReady(previous, signalTimestampMs, declarationFieldPresent, declaredAdmissionId)) {
            return previous
        }
        if (previous != null && signalTimestampMs < previous.lastSignalTimestampMs) {
            return previous
        }
        if (previous != null && signalTimestampMs == previous.lastSignalTimestampMs) {
            return applyEqualTimestamp(
                previous,
                declarationFieldPresent,
                declaredAdmissionId,
                senderOnlineSinceMs,
            )
        }
        if (declarationFieldPresent && !declaredAdmissionId.isNullOrBlank()) {
            return applyReady(
                sessionId,
                sessionScope,
                senderModuleId,
                declaredAdmissionId,
                signalTimestampMs,
                senderOnlineSinceMs,
                nowMs,
                nowElapsedMs,
                previous,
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
        val rejectWatermark =
            maxOf(
                previous?.rejectReadyAtOrBeforeTimestampMs ?: 0L,
                signalTimestampMs,
            )
        val next =
            GroupAdmissionReadyObservation(
                sessionId = sessionId,
                sessionScope = sessionScope,
                senderModuleId = senderModuleId,
                status = status,
                admissionId = null,
                lastSignalTimestampMs = signalTimestampMs,
                rejectReadyAtOrBeforeTimestampMs = rejectWatermark,
                senderOnlineSinceMs = senderOnlineSinceMs,
                peerSupportsDeclaration = peerSupports,
                memberEvicted = previous?.memberEvicted == true,
                observedAtMs = nowMs,
                lastFreshReadyAtElapsedMs = previous?.lastFreshReadyAtElapsedMs ?: 0L,
            )
        byKey[mapKey] = next
        return next
    }

    fun clearSession(sessionId: String) {
        byKey.keys.removeIf { it.startsWith("$sessionId|") }
    }

    /**
     * Drop eviction tombstone after the peer is back on the canonical roster (fresh sender timeline).
     */
    fun onMemberReturnedToRoster(
        sessionId: String,
        sessionScope: Long,
        senderModuleId: String,
    ) {
        byKey.remove(key(sessionId, sessionScope, senderModuleId))
    }

    /** Revoke qualification; watermark uses only this sender's prior signal timestamps. */
    fun revokeMember(
        sessionId: String,
        sessionScope: Long,
        senderModuleId: String,
        nowMs: Long,
        nowElapsedMs: Long,
    ) {
        val mapKey = key(sessionId, sessionScope, senderModuleId)
        val previous = byKey[mapKey]
        val watermark =
            maxOf(
                previous?.lastSignalTimestampMs ?: 0L,
                previous?.rejectReadyAtOrBeforeTimestampMs ?: 0L,
            )
        byKey[mapKey] =
            GroupAdmissionReadyObservation(
                sessionId = sessionId,
                sessionScope = sessionScope,
                senderModuleId = senderModuleId,
                status = GroupAdmissionReadyObservationStatus.REVOKED,
                admissionId = null,
                lastSignalTimestampMs = watermark,
                rejectReadyAtOrBeforeTimestampMs = watermark,
                senderOnlineSinceMs = previous?.senderOnlineSinceMs,
                peerSupportsDeclaration = previous?.peerSupportsDeclaration == true,
                memberEvicted = true,
                observedAtMs = nowMs,
                lastFreshReadyAtElapsedMs = previous?.lastFreshReadyAtElapsedMs ?: 0L,
            )
    }

    private fun shouldRejectLateReady(
        previous: GroupAdmissionReadyObservation?,
        signalTimestampMs: Long,
        declarationFieldPresent: Boolean,
        declaredAdmissionId: String?,
    ): Boolean {
        if (previous == null) return false
        if (!declarationFieldPresent || declaredAdmissionId.isNullOrBlank()) return false
        if (previous.memberEvicted) return true
        if (signalTimestampMs > previous.rejectReadyAtOrBeforeTimestampMs) return false
        return previous.status == GroupAdmissionReadyObservationStatus.REVOKED ||
            previous.status == GroupAdmissionReadyObservationStatus.EXPIRED
    }

    private fun applyEqualTimestamp(
        previous: GroupAdmissionReadyObservation,
        declarationFieldPresent: Boolean,
        declaredAdmissionId: String?,
        senderOnlineSinceMs: Long?,
    ): GroupAdmissionReadyObservation {
        if (declarationFieldPresent && !declaredAdmissionId.isNullOrBlank()) {
            if (previous.status == GroupAdmissionReadyObservationStatus.REVOKED ||
                previous.memberEvicted
            ) {
                return previous
            }
            if (previous.status == GroupAdmissionReadyObservationStatus.READY &&
                previous.admissionId == declaredAdmissionId
            ) {
                return previous
            }
            if (previous.status == GroupAdmissionReadyObservationStatus.READY &&
                previous.admissionId != declaredAdmissionId
            ) {
                return previous.copy(
                    status = GroupAdmissionReadyObservationStatus.REVOKED,
                    admissionId = null,
                    rejectReadyAtOrBeforeTimestampMs =
                        maxOf(
                            previous.rejectReadyAtOrBeforeTimestampMs,
                            previous.lastSignalTimestampMs,
                        ),
                ).also { byKey[key(previous.sessionId, previous.sessionScope, previous.senderModuleId)] = it }
            }
        }
        if (previous.peerSupportsDeclaration &&
            (!declarationFieldPresent || declaredAdmissionId.isNullOrBlank())
        ) {
            val revoked =
                previous.copy(
                    status = GroupAdmissionReadyObservationStatus.REVOKED,
                    admissionId = null,
                    rejectReadyAtOrBeforeTimestampMs =
                        maxOf(
                            previous.rejectReadyAtOrBeforeTimestampMs,
                            previous.lastSignalTimestampMs,
                        ),
                    senderOnlineSinceMs = senderOnlineSinceMs ?: previous.senderOnlineSinceMs,
                )
            byKey[key(previous.sessionId, previous.sessionScope, previous.senderModuleId)] = revoked
            return revoked
        }
        return previous
    }

    private fun applyReady(
        sessionId: String,
        sessionScope: Long,
        senderModuleId: String,
        declaredAdmissionId: String,
        signalTimestampMs: Long,
        senderOnlineSinceMs: Long?,
        nowMs: Long,
        nowElapsedMs: Long,
        previous: GroupAdmissionReadyObservation?,
    ): GroupAdmissionReadyObservation {
        val freshElapsed =
            if (previous?.status == GroupAdmissionReadyObservationStatus.READY &&
                previous.admissionId == declaredAdmissionId &&
                signalTimestampMs == previous.lastSignalTimestampMs
            ) {
                previous.lastFreshReadyAtElapsedMs
            } else {
                nowElapsedMs
            }
        val next =
            GroupAdmissionReadyObservation(
                sessionId = sessionId,
                sessionScope = sessionScope,
                senderModuleId = senderModuleId,
                status = GroupAdmissionReadyObservationStatus.READY,
                admissionId = declaredAdmissionId,
                lastSignalTimestampMs = signalTimestampMs,
                rejectReadyAtOrBeforeTimestampMs = previous?.rejectReadyAtOrBeforeTimestampMs ?: 0L,
                senderOnlineSinceMs = senderOnlineSinceMs,
                peerSupportsDeclaration = true,
                memberEvicted = false,
                observedAtMs = nowMs,
                lastFreshReadyAtElapsedMs = freshElapsed,
            )
        byKey[key(sessionId, sessionScope, senderModuleId)] = next
        return next
    }

    private fun key(sessionId: String, sessionScope: Long, senderModuleId: String) =
        "$sessionId|$sessionScope|$senderModuleId"

    companion object {
        const val DEFAULT_RETENTION_MS = 120_000L
        const val DEFAULT_SUCCESSION_FRESHNESS_MS = 6_000L
    }
}