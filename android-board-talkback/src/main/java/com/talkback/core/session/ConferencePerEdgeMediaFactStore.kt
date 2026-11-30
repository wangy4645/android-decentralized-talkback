package com.talkback.core.session

/**
 * Session-scoped store for [PerEdgeMediaUsabilityFact]. Does not admit edges.
 */
class ConferencePerEdgeMediaFactStore {

    private val byConference =
        LinkedHashMap<String, LinkedHashMap<MediaEdge, PerEdgeMediaUsabilityFact>>()

    fun upsert(
        snapshot: ConferenceTopologySnapshot,
        fact: PerEdgeMediaUsabilityFact,
        nowMs: Long
    ) {
        if (!ConferencePerEdgeMediaFactContract.isValidFact(
                snapshot,
                fact,
                nowMs,
                ConferencePresenceProjector.DEFAULT_STALE_AFTER_MS
            )
        ) {
            return
        }
        val bucket = byConference.getOrPut(snapshot.conferenceId) { LinkedHashMap() }
        val previous = bucket[fact.edge]
        if (previous != null && previous.producedAtMs > fact.producedAtMs) return
        bucket[fact.edge] = fact
    }

    /**
     * Local ICE observations. Same topology identity + same usable does not refresh
     * [PerEdgeMediaUsabilityFact.producedAtMs] (duplicate ICE callbacks / UI must not).
     * Authoritative HELLO ingest should keep using [upsert] so a new observation can renew freshness.
     */
    fun upsertLocalIceObservation(
        snapshot: ConferenceTopologySnapshot,
        fact: PerEdgeMediaUsabilityFact,
        nowMs: Long
    ) {
        val previous = byConference[snapshot.conferenceId]?.get(fact.edge)
        if (
            previous != null &&
            previous.usable == fact.usable &&
            previous.producerModuleId == fact.producerModuleId &&
            previous.anchorEpoch == fact.anchorEpoch &&
            previous.meshGeneration == fact.meshGeneration &&
            previous.conferenceId == fact.conferenceId
        ) {
            return
        }
        upsert(snapshot, fact, nowMs)
    }

    /**
     * When ICE/HELLO has not fired again but connectivity is unchanged, presence reads may
     * extend TTL only after the prior fact has already expired (not before).
     */
    fun renewExpiredUsableFactsForTopology(
        snapshot: ConferenceTopologySnapshot,
        nowMs: Long
    ) {
        val bucket = byConference[snapshot.conferenceId] ?: return
        val staleAfterMs = ConferencePresenceProjector.DEFAULT_STALE_AFTER_MS
        for ((edge, fact) in bucket.toList()) {
            if (!fact.usable) continue
            if (fact.conferenceId != snapshot.conferenceId) continue
            if (fact.anchorEpoch != snapshot.anchorEpoch) continue
            if (fact.meshGeneration < snapshot.meshGeneration) continue
            if (edge !in snapshot.actualMediaEdges) continue
            if (ConferencePerEdgeMediaFactContract.isValidFact(snapshot, fact, nowMs, staleAfterMs)) {
                continue
            }
            bucket[edge] = fact.copy(producedAtMs = nowMs)
        }
    }

    fun facts(conferenceId: String): List<PerEdgeMediaUsabilityFact> =
        byConference[conferenceId]?.values?.toList().orEmpty()

    fun clear(conferenceId: String) {
        byConference.remove(conferenceId)
    }
}
