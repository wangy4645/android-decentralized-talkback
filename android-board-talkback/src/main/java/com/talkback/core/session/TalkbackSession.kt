package com.talkback.core.session

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.FloorOwner
import com.talkback.core.ptt.FloorPreemptionNotice
import com.talkback.core.ptt.FloorState
import com.talkback.core.ptt.PttStateMachine
import com.talkback.core.signaling.PeerTarget
import java.util.UUID

/**
 * Per-session state: PTT machine, floor ownership, media link key, trace id.
 */
class TalkbackSession(
    val id: String,
    val type: SessionType,
    val local: EndpointAddress,
    val channelId: String?,
    val traceId: String = UUID.randomUUID().toString().take(8),
    /** Isolates B1 admission-ready observations across session objects sharing the same [id]. */
    val groupAdmissionReadyScope: Long = System.nanoTime(),
) {
    val ptt = PttStateMachine()
    val floorOwner = FloorOwner()
    val floor: FloorState get() = floorOwner.floor

    var remote: EndpointAddress? = null
    var remotePeer: PeerTarget? = null
    val memberModules: MutableSet<ModuleId> = linkedSetOf()
    val remotePeersByModule: MutableMap<String, PeerTarget> = linkedMapOf()
    var initiatorModuleId: ModuleId? = null
    var floorAuthorityModuleId: ModuleId? = null
    /** Floor authorities replaced after leaving the roster; late metadata must not reinstate them. */
    val retiredFloorAuthorityModuleIds: MutableSet<String> = linkedSetOf()
    /** After a floor authority handover, the next authority snapshot replaces the local floor baseline. */
    var floorSnapshotAdoptPending: Boolean = false
    var groupMembers: List<EndpointAddress> = emptyList()
    /** GROUP invitees not yet in [groupMembers]; excluded from digest / HELLO. */
    val pendingInviteeEndpoints: MutableMap<String, EndpointAddress> = linkedMapOf()
    /** Soft-leave roster: prior members who may rejoin without a first-time invite. */
    val leftMemberEndpoints: MutableMap<String, EndpointAddress> = linkedMapOf()
    /** ADR-0053 E4: formerly-admitted peers pruned from canonical roster (evaluator evidence only). */
    val admittedPeerHistory: MutableMap<String, FormerAdmittedPeer> = linkedMapOf()
    val meshCompletedModules: MutableSet<String> = linkedSetOf()
    /** #180: session-scoped pairwise mesh admission obligations (local-involved edges only). */
    val pairwiseMeshAdmissionObligations: MutableMap<String, PairwiseMeshAdmissionObligation> = linkedMapOf()
    var mediaTopology: GroupMediaTopology = GroupMediaTopology.MESH
    var anchorModuleId: ModuleId? = null
    var backupAnchorModuleId: ModuleId? = null
    var anchorEpoch: Long = 0L
    var anchorTenureStartMs: Long = 0L
    /** Conference half-hot: ICE/DTLS pre-established to backup, audio not forwarded yet. */
    val backupStandbyPeers: MutableSet<String> = linkedSetOf()
    var rosterEpochMs: Long = System.currentTimeMillis()
    /** Monotonic membership generation; bumped only on EVICT / authority roster apply. */
    var rosterEpoch: Long = GroupMembershipSupport.INITIAL_ROSTER_EPOCH
    /**
     * Per-member authority roster confirmation: module id -> roster epoch when authority
     * last confirmed that member. Independent of unrelated [rosterEpoch] bumps (e.g. sibling evict).
     */
    val authorityRosterConfirmedAtEpochByModule: MutableMap<String, Long> = linkedMapOf()
    /**
     * Per–membership-authority snapshot high-water mark. Epoch is comparable only within
     * [membershipAuthoritySnapshotWatermarkModuleId]'s authority cycle.
     */
    var membershipAuthoritySnapshotWatermarkModuleId: String? = null
    var membershipAuthoritySnapshotWatermarkMaxEpoch: Long = 0L
    /**
     * Local floor admission id for which an authority HELLO floor snapshot has been observed.
     * Null until the current admission cycle sees a valid authority HELLO sync.
     */
    var groupFloorControlObservedAdmissionId: String? = null
    /** One-shot preempt UI payload; must not alter an active newer grant or pending request. */
    var pendingPreemptionNotice: FloorPreemptionNotice? = null
    var lastConsumedPreemptionNoticeKey: String? = null
    /**
     * Local in-meeting admission instance for leave-signal dedupe.
     * Meeting UUID may be reused across rejoins; each local re-admission gets a new id.
     */
    var localAdmissionId: Long = 0L
    /** Reserved for Phase 3 topology rebuilds; P0 stays at 0. */
    var meshGeneration: Long = 0L
    val membershipStateByModule: MutableMap<String, GroupMemberReachability> = linkedMapOf()
    val suspectSinceMsByModule: MutableMap<String, Long> = linkedMapOf()
    /** Per-member invite + media state for mesh sessions (conference roster accuracy). */
    val participants: MutableMap<String, ParticipantState> = linkedMapOf()
    /** #180 F2: outbound GROUP_INVITE delivery evidence keyed by remote module id. */
    val outboundGroupInviteAttemptsByRemoteModule: MutableMap<String, OutboundGroupInviteAttempt> = linkedMapOf()
    /** ADR-0057 GPLB: offer ↔ PC lineage bindings keyed by session|peer|offerLineageId. */
    val groupOfferBindingsByKey: MutableMap<String, GroupOfferBinding> = linkedMapOf()
    /** ADR-0057 GPLB: invite offerLineageId retained until answerer binding is recorded. */
    val pendingGroupInviteOfferLineageByPeer: MutableMap<String, String> = linkedMapOf()

    var lastActiveMs: Long = System.currentTimeMillis()
    var accepted: Boolean = false
    var unicastPhase: UnicastCallPhase? = null
    var localInitiated: Boolean = false
    var muted: Boolean = false
    /**
     * Conference transmit was force-stopped by the ADR-0022 barrier while [muted] was false.
     * Cleared on unblock resume, explicit mute, or session end.
     */
    var conferenceTransmitSuspendedByBarrier: Boolean = false
    /** SDP from CALL_INVITE, kept until manual accept. */
    var pendingRemoteOfferSdp: String? = null
    /** Wait for ICE CONNECTED before opening the mic. */
    var pendingTransmit: Boolean = false
    var lastFloorRequestMs: Long = 0L
    /** Observability: floor epoch stamped on the most recent local FLOOR_REQUEST. */
    var lastFloorRequestEpoch: Long = -1L
    var lastFloorRequestPriority: EndpointPriority = EndpointPriority.NORMAL
    /** ADR-0013: bumped on GROUP roster mutation; floor routing must not reuse pre-mutation peer bindings. */
    var floorAuthorityEpoch: Long = 0L
    @Volatile
    var localFloorPreempted: Boolean = false
    /** Set when acquire-release timeout fires; consumed once by UI for capture-failure toast. */
    var localAcquireTimedOut: Boolean = false
    /** Frozen Channel.members at session create (ADR-0002 R8). */
    var channelMemberSnapshot: Set<String> = emptySet()
    /** Unicast: optional origin channel label only; does not gate runtime or mutate Channel. */
    var sessionOriginChannelId: String? = null
    var disposition: SessionDisposition = SessionDisposition.ACTIVE
    /** R40: latest committed canonical state not yet published to followers. */
    var membershipPublicationPendingGeneration: Long = 0L
    /** R40: generation last successfully broadcast as membership snapshot. */
    var membershipPublishedGeneration: Long = 0L

    /** PR3-B: authority view of per-member floor admission (pending + active). */
    val memberFloorAdmissionByModule: MutableMap<String, MemberFloorAdmission> = linkedMapOf()

    /** PR3-B: local member floor admission state machine (not used for floor gate until B1.3). */
    val localGroupFloorAdmission: LocalGroupFloorAdmission = LocalGroupFloorAdmission()

    var lastFloorAdmissionResyncAttemptMs: Long = 0L
    var floorAdmissionResyncBackoffMs: Long = 0L

    /** Highest roster epoch accepted for floor admission facts under [floorAdmissionFactsAuthorityModuleId]. */
    var floorAdmissionFactsEpochWatermark: Long = 0L

    /** Membership authority module id bound to [floorAdmissionFactsEpochWatermark]. */
    var floorAdmissionFactsAuthorityModuleId: String? = null

    /** Membership authority that issued the current local admission cycle. */
    var localAdmissionBoundAuthorityModuleId: String? = null

    /**
     * True when local admission is ACTIVE but the current authority no longer
     * confirms that cycle. Recovery may start; the reported id is not activated
     * by the authority from this flag alone.
     */
    var localAdmissionAuthorityUnconfirmed: Boolean = false

    /** Admission IDs retired in this session instance; cleared with the session. */
    val retiredLocalAdmissionIds: MutableSet<String> = linkedSetOf()

    fun touch() {
        lastActiveMs = System.currentTimeMillis()
    }

    fun primaryRemotePeer(): PeerTarget? = remotePeer ?: remotePeersByModule.values.firstOrNull()

    fun mediaLinkKey(moduleId: String): String = "${id}_$moduleId"

    fun participant(moduleId: String): ParticipantState =
        participants.getOrPut(moduleId) {
            ParticipantState(ModuleId(moduleId))
        }

    fun syncParticipantsFromMembers(localModuleId: ModuleId) {
        groupMembers.forEach { member ->
            val id = member.moduleId.value
            if (id == localModuleId.value) return@forEach
            participant(id)
        }
    }
}
