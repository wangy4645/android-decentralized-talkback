package com.talkback.core.session

/**
 * Conference CREATE-phase initial anchor candidate (Option B).
 *
 * ```text
 * CREATE (first MESH → ANCHOR admission):
 *   candidateAnchorId = initiatorModuleId
 *
 * RUN (ordinary re-read):
 *   preserve the conference-owned media anchor; if the conference was in MESH
 *   and has no anchor when it grows back to threshold, start a new initial
 *   admission from its initiator.
 * ```
 *
 * GROUP / PTT election is out of scope — callers must not invoke this for non-Conference admission.
 */
object ConferenceInitialAnchorPolicy {

    enum class Phase {
        CREATE,
        RUN
    }

    enum class Reason {
        INITIAL_ANCHOR_POLICY,
        PRESERVE_CONFERENCE_ANCHOR
    }

    data class Input(
        val initiatorModuleId: String,
        val members: List<String>,
        val threshold: Int,
        val currentTopologyMode: ConferenceTopologyMode?,
        val currentAnchorId: String?,
    )

    data class Output(
        val candidateAnchorId: String?,
        val phase: Phase,
        val reason: Reason
    )

    fun resolve(input: Input): Output {
        if (isCreateFirstAnchorAdmission(input)) {
            return Output(
                candidateAnchorId = input.initiatorModuleId,
                phase = Phase.CREATE,
                reason = Reason.INITIAL_ANCHOR_POLICY
            )
        }
        return Output(
            candidateAnchorId = input.currentAnchorId,
            phase = Phase.RUN,
            reason = Reason.PRESERVE_CONFERENCE_ANCHOR
        )
    }

    /**
     * First Conference anchor admission: roster at threshold, no established anchor yet.
     * Equivalent to MESH → ANCHOR CREATE transition input.
     */
    fun isCreateFirstAnchorAdmission(input: Input): Boolean {
        val members = input.members.distinct()
        if (members.size < input.threshold) return false
        if (input.currentTopologyMode == ConferenceTopologyMode.ANCHOR) return false
        if (input.currentAnchorId != null) return false
        return input.initiatorModuleId in members
    }
}
