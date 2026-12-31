package com.talkback.app

import com.talkback.core.discovery.MeshSweepGossipConfig
import com.talkback.core.media.MediaTopologyPolicy
import com.talkback.core.discovery.MeshSweepGossipDiscovery
import com.talkback.core.discovery.StaticPeerDiscoveryService
import com.talkback.core.signaling.AndroidSignalingSocketBinder
import com.talkback.core.discovery.StaticPeerEntry
import com.talkback.core.endpointtext.EndpointTextEvent
import com.talkback.core.channeltext.ChannelTextEvent
import com.talkback.core.endpointattachment.AttachmentKind
import com.talkback.core.endpointattachment.ChannelAttachmentEvent
import com.talkback.core.endpointattachment.EndpointAttachmentEvent
import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.ModuleId
import com.talkback.core.presence.ModulePresenceSnapshot
import com.talkback.core.presence.SessionPresenceSnapshot
import com.talkback.core.ptt.PttState
import com.talkback.core.registry.EndpointRegistry
import com.talkback.core.webrtc.MediaBearerScope
import com.talkback.core.session.ChannelReadiness
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.session.SessionDisposition
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.signaling.PeerTarget
import com.talkback.core.sync.RemoteModuleState

data class TalkbackRuntimeConfig(
    val localModuleId: ModuleId,
    val signalingPort: Int,
    val autoAcceptIncoming: Boolean = true,
    val sessionIdleTimeoutMs: Long = 30_000L,
    val cleanupIntervalMs: Long = 5_000L,
    val heartbeatIntervalMs: Long = 2_000L,
    val autoReDialOnModuleRecovery: Boolean = true,
    val sharedSecret: String = "",
    val replayWindowMs: Long = 15_000L,
    val allowedModuleIds: Set<String> = emptySet(),
    val maxActiveSessions: Int = 1,
    val maxGroupModules: Int = MediaTopologyPolicy.DEFAULT_MAX_GROUP_MODULES,
    val maxConferenceModules: Int = MediaTopologyPolicy.DEFAULT_MAX_CONFERENCE_MODULES,
    val iceReconnectEnabled: Boolean = true,
    val moduleStaleMs: Long = 15_000L,
    val autoAcceptConferenceInvites: Boolean = true,
    val discoveryPort: Int = MeshSweepGossipConfig.DEFAULT_DISCOVERY_PORT,
    val sweepMaxHosts: Int = 256,
    val discoveryPeerTtlMs: Long = 45_000L,
    val discoveryAnnounceIntervalMs: Long = 10_000L,
    val conferenceHostIceReconnectGraceMs: Long = 5_000L,
    val conferenceInviteRingTimeoutMs: Long = 20_000L,
    /** Grace before pruning unhealthy mesh ICE in conference health cleanup. */
    val meshNegotiationGraceMs: Long = 15_000L,
    val edgeRecoveryAttemptBudgetMs: Long = 15_000L,
    /**
     * Observation window after failed-media residency (ADR-0022 R28-H).
     * Tests may inject a short window for G-R28-H3 / G-R29-E3.
     */
    val edgeRecoveryObservationWindowMs: Long = 30_000L,
    /** ADR-0004 interim; Phase 3 enforces auto FLOOR_RELEASE on acquire timeout. */
    val acquireReleaseTimeoutMs: Long = 500L,
    /** ADR-0057 PW: deployment trust domain for production GBC trust wiring. */
    val deploymentTrustDomainId: String = "",
)

/**
 * Runtime facade for LAN-only, decentralized talkback.
 */
class TalkbackRuntime(
    private val config: TalkbackRuntimeConfig,
    private val coordinator: TalkbackCoordinator,
    private val endpointRegistry: EndpointRegistry,
    private val staticDiscovery: StaticPeerDiscoveryService,
    private val gossipDiscovery: MeshSweepGossipDiscovery? = null,
    private val networkCapabilityObserver: NetworkCapabilityObserver? = null,
    private val signalingSocketBinder: AndroidSignalingSocketBinder? = null,
) {
    fun acquireReleaseTimeoutMs(): Long = config.acquireReleaseTimeoutMs

    fun start() {
        // Bind ports first, then attach NetworkCallback. If the observer starts while
        // localPort is still unset, rebindBinding no-ops and signaling stays null forever.
        coordinator.start(config.signalingPort)
        networkCapabilityObserver?.start()
    }

    fun stop() {
        runCatching { coordinator.stop() }.onFailure {
            com.talkback.core.util.TalkbackLog.e("TalkbackRuntime.stop coordinator failed", it)
        }
        runCatching { networkCapabilityObserver?.stop() }.onFailure {
            com.talkback.core.util.TalkbackLog.e("TalkbackRuntime.stop network observer failed", it)
        }
        runCatching { signalingSocketBinder?.detachRegistry() }.onFailure {
            com.talkback.core.util.TalkbackLog.e("TalkbackRuntime.stop signaling binder failed", it)
        }
    }

    fun updateStaticPeers(peers: List<StaticPeerEntry>) {
        staticDiscovery.updatePeers(peers)
        coordinator.updateStaticPeers(peers)
    }

    fun resetDiscovery() {
        gossipDiscovery?.resetAndSweep()
    }

    fun call(from: EndpointAddress, to: EndpointAddress, channelId: String? = null): String =
        coordinator.call(from, to, channelId)

    /**
     * Send Endpoint Text (control-plane). Does not create or touch Session / Floor / Admission.
     */
    fun sendEndpointText(from: EndpointAddress, to: EndpointAddress, text: String): Result<Unit> =
        coordinator.sendEndpointText(from, to, text)

    fun sendChannelText(
        from: EndpointAddress,
        channelId: String,
        remotes: List<EndpointAddress>,
        text: String
    ): Result<Unit> = coordinator.sendChannelText(from, channelId, remotes, text)

    fun issueChannelTask(
        from: EndpointAddress,
        channelId: String,
        remotes: List<EndpointAddress>,
        title: String,
        body: String,
        deadlineEpochMs: Long,
    ) = coordinator.issueChannelTask(from, channelId, remotes, title, body, deadlineEpochMs)

    fun ackChannelTask(from: EndpointAddress, taskId: String) =
        coordinator.ackChannelTask(from, taskId)

    fun closeChannelTask(from: EndpointAddress, taskId: String) =
        coordinator.closeChannelTask(from, taskId)

    fun listChannelTasks(channelId: String, localModuleId: String) =
        coordinator.listChannelTasks(channelId, localModuleId)

    fun retryOpenChannelTasks(from: EndpointAddress) = coordinator.retryOpenChannelTasks(from)

    var onChannelTaskUpdated: ((com.talkback.core.channeltask.ChannelTaskSnapshot) -> Unit)?
        get() = coordinator.onChannelTaskUpdated
        set(value) {
            coordinator.onChannelTaskUpdated = value
        }

    fun sendEndpointAttachment(
        from: EndpointAddress,
        to: EndpointAddress,
        data: ByteArray,
        kind: AttachmentKind,
        mimeType: String,
        fileName: String,
        caption: String?
    ): Result<Unit> =
        coordinator.sendEndpointAttachment(from, to, data, kind, mimeType, fileName, caption)

    fun sendEndpointBulkAttachment(
        from: EndpointAddress,
        to: EndpointAddress,
        tempFile: java.io.File,
        totalBytes: Long,
        sha256Hex: String,
        kind: AttachmentKind,
        mimeType: String,
        fileName: String,
        caption: String?,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): Result<Unit> =
        coordinator.sendEndpointBulkAttachment(
            from,
            to,
            tempFile,
            totalBytes,
            sha256Hex,
            kind,
            mimeType,
            fileName,
            caption,
            onProgress = onProgress,
        )

    fun sendChannelAttachment(
        from: EndpointAddress,
        channelId: String,
        remotes: List<EndpointAddress>,
        data: ByteArray,
        kind: AttachmentKind,
        mimeType: String,
        fileName: String,
        caption: String?
    ): Result<Unit> =
        coordinator.sendChannelAttachment(
            from,
            channelId,
            remotes,
            data,
            kind,
            mimeType,
            fileName,
            caption
        )

    var onEndpointTextReceived: ((EndpointTextEvent) -> Unit)?
        get() = coordinator.onEndpointTextReceived
        set(value) {
            coordinator.onEndpointTextReceived = value
        }

    var onChannelTextReceived: ((ChannelTextEvent) -> Unit)?
        get() = coordinator.onChannelTextReceived
        set(value) {
            coordinator.onChannelTextReceived = value
        }

    var onEndpointAttachmentReceived: ((EndpointAttachmentEvent) -> Unit)?
        get() = coordinator.onEndpointAttachmentReceived
        set(value) {
            coordinator.onEndpointAttachmentReceived = value
        }

    var onChannelAttachmentReceived: ((ChannelAttachmentEvent) -> Unit)?
        get() = coordinator.onChannelAttachmentReceived
        set(value) {
            coordinator.onChannelAttachmentReceived = value
        }

    var onEndpointBulkAttachmentReceived: ((com.talkback.core.endpointattachment.bulk.EndpointBulkAttachmentEvent) -> Unit)?
        get() = coordinator.onEndpointBulkAttachmentReceived
        set(value) {
            coordinator.onEndpointBulkAttachmentReceived = value
        }

    fun groupCall(
        from: EndpointAddress,
        remoteEndpoints: List<EndpointAddress>,
        channelId: String
    ): String? = coordinator.groupCall(from, remoteEndpoints, channelId)

    fun conferenceCall(
        from: EndpointAddress,
        remoteEndpoints: List<EndpointAddress>,
        channelId: String
    ): String? = coordinator.conferenceCall(from, remoteEndpoints, channelId)

    fun liveVideoPublish(sessionId: String, streamId: String = "live"): Boolean =
        coordinator.liveVideoPublish(sessionId, streamId)

    fun liveVideoStop(sessionId: String): Boolean = coordinator.liveVideoStop(sessionId)

    fun liveVideoWatch(sessionId: String): Boolean = coordinator.liveVideoWatch(sessionId)

    fun liveVideoUnwatch(sessionId: String) = coordinator.liveVideoUnwatch(sessionId)

    fun liveVideoCanonicalPublisher(): String? = coordinator.liveVideoCanonicalPublisher()

    fun isLocalLiveVideoPublishing(): Boolean = coordinator.isLocalLiveVideoPublishing()

    fun isLiveVideoWatching(): Boolean = coordinator.isLiveVideoWatching()

    fun attachLocalLivePreview(sink: org.webrtc.VideoSink) = coordinator.attachLocalLivePreview(sink)

    fun detachLocalLivePreview(sink: org.webrtc.VideoSink) = coordinator.detachLocalLivePreview(sink)

    var onRemoteLiveVideoTrack: ((org.webrtc.VideoTrack) -> Unit)?
        get() = coordinator.onRemoteLiveVideoTrack
        set(value) {
            coordinator.onRemoteLiveVideoTrack = value
        }

    fun submitMeetingStartIntent(
        channelId: String,
        mode: com.talkback.governance.transition.MeetingMode,
        expectedInviteTargets: Set<EndpointId>
    ): Boolean = coordinator.submitMeetingStartIntent(channelId, mode, expectedInviteTargets)

    fun sendConferenceInvites(sessionId: String, invitees: List<EndpointAddress>): Int =
        coordinator.sendConferenceInvites(sessionId, invitees)

    fun sendConferenceRejoinInvites(sessionId: String, invitees: List<EndpointAddress>): Int =
        coordinator.sendConferenceRejoinInvites(sessionId, invitees)

    fun sendConferenceRejoin(
        channelId: String,
        authority: EndpointAddress,
        hostSessionId: String
    ): Boolean = coordinator.sendConferenceRejoin(channelId, authority, hostSessionId)

    fun rejoinableConference(channelId: String): RejoinableConferenceSnapshot? =
        runCatching { coordinator.rejoinableConference(channelId) }.getOrNull()

    fun isConferenceRejoinInProgress(channelId: String): Boolean =
        runCatching { coordinator.isConferenceRejoinInProgress(channelId) }.getOrElse { false }

    fun isConferenceReconnecting(channelId: String): Boolean =
        runCatching { coordinator.isConferenceReconnecting(channelId) }.getOrElse { false }

    fun isConferenceReconnectFailed(channelId: String): Boolean =
        runCatching { coordinator.isConferenceReconnectFailed(channelId) }.getOrElse { false }

    fun pressPtt(sessionId: String, priority: EndpointPriority = EndpointPriority.NORMAL): PttState =
        coordinator.onPttPressed(sessionId, priority)

    fun releasePtt(sessionId: String) {
        coordinator.onPttReleased(sessionId)
    }

    fun hangup(sessionId: String) {
        coordinator.hangup(sessionId)
    }

    fun leaveConference(
        sessionId: String,
        reason: String = "UNSPECIFIED",
        caller: String = "UNKNOWN"
    ) {
        coordinator.leaveConference(sessionId, reason, caller)
    }

    fun cancelConferenceJoin(
        channelId: String,
        sessionId: String? = null,
        reason: String = "USER_CANCEL_JOIN",
        caller: String = "UNKNOWN",
    ) {
        coordinator.cancelConferenceJoin(channelId, sessionId, reason, caller)
    }

    fun clearConferencePttCooldown(channelId: String) {
        coordinator.clearConferencePttCooldown(channelId)
    }

    fun acceptCall(sessionId: String) {
        coordinator.acceptCall(sessionId)
    }

    fun rejectCall(sessionId: String, reason: String = "DECLINED") {
        coordinator.rejectCall(sessionId, reason)
    }

    fun setCallMuted(sessionId: String, muted: Boolean, reason: String = "unspecified") {
        coordinator.setCallMuted(sessionId, muted, reason)
    }

    fun setAutoAcceptConferenceInvites(enabled: Boolean) {
        coordinator.setAutoAcceptConferenceInvites(enabled)
    }

    fun setMeetingPreferred(preferred: Boolean, channelId: String? = null) {
        coordinator.setMeetingPreferred(preferred, channelId)
    }

    fun channelMode(channelId: String): com.talkback.core.session.ChannelMode? =
        runCatching { coordinator.channelMode(channelId) }.getOrNull()

    fun isConferenceHostForChannel(channelId: String): Boolean =
        runCatching { coordinator.isConferenceHostForChannel(channelId) }.getOrElse { false }

    fun pendingConferenceInvite(channelId: String? = null): ConferenceInviteSnapshot? =
        runCatching { coordinator.pendingConferenceInvite(channelId) }.getOrNull()

    fun acceptPendingConferenceInvite(channelId: String): Boolean =
        runCatching { coordinator.acceptPendingConferenceInvite(channelId) }.getOrElse { false }

    fun rejectPendingConferenceInvite(channelId: String, reason: String = "DECLINED"): Boolean =
        runCatching { coordinator.rejectPendingConferenceInvite(channelId, reason) }.getOrElse { false }

    fun activeUnicastSession(): TalkbackSessionSnapshot? =
        runCatching { coordinator.activeUnicastSession() }.getOrNull()

    fun activeSessionIds(): List<String> = runCatching { coordinator.activeSessionIds() }.getOrElse { emptyList() }
    fun sessionSnapshots(): List<TalkbackSessionSnapshot> =
        runCatching { coordinator.sessionSnapshots() }.getOrElse { emptyList() }

    fun sessionSnapshotForChannel(channelId: String): TalkbackSessionSnapshot? =
        runCatching { coordinator.sessionSnapshotForChannel(channelId) }.getOrNull()

    fun sessionPresenceSnapshot(sessionId: String): SessionPresenceSnapshot? =
        runCatching { coordinator.sessionPresenceSnapshot(sessionId) }.getOrNull()

    fun sessionPresenceSnapshots(): List<SessionPresenceSnapshot> =
        runCatching { coordinator.sessionPresenceSnapshots() }.getOrElse { emptyList() }

    fun modulePresenceSnapshot(): ModulePresenceSnapshot =
        runCatching { coordinator.modulePresenceSnapshot() }
            .getOrElse {
                ModulePresenceSnapshot(
                    localUplinkGrant = false,
                    activeCaptureEndpointKey = null,
                    iceByPeer = emptyMap()
                )
            }

    fun channels(): List<com.talkback.core.channel.Channel> =
        runCatching { coordinator.channels() }.getOrElse { emptyList() }

    internal fun testEvictGroupMember(sessionId: String, moduleId: String) =
        coordinator.testEvictGroupMember(sessionId, moduleId)

    internal fun testRosterEpoch(sessionId: String): Long =
        coordinator.testRosterEpoch(sessionId)

    internal fun testPendingInviteeModuleIds(sessionId: String): Set<String> =
        coordinator.testPendingInviteeModuleIds(sessionId)

    internal fun testIsCanonicalGroupMember(sessionId: String, moduleId: String): Boolean =
        coordinator.testIsCanonicalGroupMember(sessionId, moduleId)

    internal fun testHasFormerlyAdmittedPeer(sessionId: String, moduleId: String): Boolean =
        coordinator.testHasFormerlyAdmittedPeer(sessionId, moduleId)

    internal fun testGroupMemberModuleIds(sessionId: String): List<String> =
        coordinator.testGroupMemberModuleIds(sessionId)

    internal fun testEvictGroupMemberAtomic(sessionId: String, moduleId: String): Triple<Boolean, Boolean, Long> =
        coordinator.testEvictGroupMemberAtomic(sessionId, moduleId)

    internal fun testE4EvaluationDebug(sessionId: String): String =
        coordinator.testE4EvaluationDebug(sessionId)

    internal fun testRunE4RejoinAdmission(sessionId: String, reachableModuleId: String): Boolean =
        coordinator.testRunE4RejoinAdmission(sessionId, reachableModuleId)

    internal fun testEvictAndTriggerE4Rejoin(sessionId: String, moduleId: String): Triple<Boolean, Boolean, Long> =
        coordinator.testEvictAndTriggerE4Rejoin(sessionId, moduleId)

    fun configureChannelMembership(channelId: String, moduleIds: List<String>) {
        coordinator.configureChannelMembership(channelId, moduleIds)
    }

    fun channelMemberModuleIds(channelId: String): Set<String> =
        runCatching { coordinator.channelMemberModuleIds(channelId) }.getOrElse { emptySet() }

    fun conferenceNetworkIndicator(): com.talkback.core.session.ConferenceNetworkIndicator =
        runCatching { coordinator.conferenceNetworkIndicator() }
            .getOrElse { com.talkback.core.session.ConferenceNetworkIndicator.UNKNOWN }

    fun receivePathLive(sessionId: String, remoteModuleId: String): Boolean =
        runCatching { coordinator.receivePathLive(sessionId, remoteModuleId) }.getOrElse { false }

    fun mediaEverLive(sessionId: String, remoteModuleId: String): Boolean =
        runCatching { coordinator.mediaEverLive(sessionId, remoteModuleId) }.getOrElse { false }

    fun conferenceParticipantRecordExists(sessionId: String, moduleId: String): Boolean =
        runCatching { coordinator.conferenceParticipantRecordExists(sessionId, moduleId) }
            .getOrElse { false }

    fun conferenceParticipantMedia(sessionId: String, moduleId: String): com.talkback.core.session.MediaState =
        runCatching { coordinator.conferenceParticipantMedia(sessionId, moduleId) }
            .getOrElse { com.talkback.core.session.MediaState.NONE }

    fun conferenceAuthorityReachable(sessionId: String): Boolean =
        runCatching { coordinator.conferenceAuthorityReachable(sessionId) }.getOrElse { false }

    fun conferenceEdgeRecoveryLineage(
        sessionId: String,
        remoteModuleId: String
    ): com.talkback.core.session.EdgeAttemptLineageRaw? =
        runCatching { coordinator.conferenceEdgeRecoveryLineage(sessionId, remoteModuleId) }.getOrNull()

    fun conferenceEdgeRecovering(sessionId: String, remoteModuleId: String): Boolean =
        runCatching { coordinator.conferenceEdgeRecovering(sessionId, remoteModuleId) }.getOrElse { false }

    fun conferenceMediaUnavailable(sessionId: String, remoteModuleId: String): Boolean =
        runCatching { coordinator.conferenceMediaUnavailable(sessionId, remoteModuleId) }.getOrElse { false }

    /** PR5-3 M1 — completion-axis projection (optional); null until observation has run. */
    fun conferenceEpisodeCompletion(
        sessionId: String,
        remoteModuleId: String
    ): com.talkback.core.session.EpisodeCompletionProjection? =
        runCatching { coordinator.conferenceEpisodeCompletion(sessionId, remoteModuleId) }.getOrNull()

    fun networkQualityLabel(): String = conferenceNetworkIndicator().toQualityLabel()
    fun onlineModuleCount(): Int = runCatching { coordinator.onlineModuleCount() }.getOrElse { 0 }
    fun qosSummary(): String = runCatching { coordinator.qosSummary() }.getOrElse { "" }

    fun qosSnapshotForModule(
        scope: MediaBearerScope,
        moduleId: String
    ): com.talkback.core.qos.QosSnapshot? =
        runCatching { coordinator.qosSnapshotForModule(scope, moduleId) }.getOrNull()

    // TODO(ADR-0052): unscoped overload implies module->single qos; migrate callers to scope param.
    fun qosSnapshotForModule(moduleId: String): com.talkback.core.qos.QosSnapshot? =
        qosSnapshotForModule(MediaBearerScope.GROUP, moduleId)

    fun isCurrentSpeakerReachable(channelId: String): Boolean =
        runCatching { coordinator.isCurrentSpeakerReachable(channelId) }.getOrElse { false }

    fun remotePlaybackEnabledForModule(moduleId: String): Boolean? =
        runCatching { coordinator.remotePlaybackEnabledForModule(moduleId) }.getOrNull()

    fun remoteModuleStates(): List<RemoteModuleState> =
        runCatching { coordinator.remoteModuleStates() }.getOrElse { emptyList() }

    fun peerDisplayRoster(): List<PeerDisplayRow> =
        runCatching { coordinator.peerDisplayRoster() }.getOrElse { emptyList() }

    fun isRemoteModuleReachable(moduleId: String): Boolean =
        runCatching { coordinator.isRemoteModuleReachable(moduleId) }.getOrElse { false }

    fun isRemoteModuleDialable(moduleId: String): Boolean =
        runCatching { coordinator.isRemoteModuleDialable(moduleId) }.getOrElse { false }

    fun conferenceAuthorityModuleId(channelId: String): String? =
        runCatching { coordinator.conferenceAuthorityModuleId(channelId) }.getOrNull()

    fun shouldLocalInitiateConference(channelId: String): Boolean =
        runCatching { coordinator.shouldLocalInitiateConference(channelId) }.getOrElse { true }

    fun primaryEndpointIdForModule(moduleId: String): String? =
        runCatching { coordinator.primaryEndpointIdForModule(moduleId) }.getOrElse { null }

    fun isChannelMediaReady(channelId: String): Boolean =
        runCatching { coordinator.isChannelMediaReady(channelId) }.getOrElse { false }

    fun isChannelConnecting(channelId: String): Boolean =
        runCatching { coordinator.isChannelConnecting(channelId) }.getOrElse { false }

    fun testGovernanceActiveTransitionTrigger(channelId: String): String? =
        runCatching { coordinator.testGovernanceActiveTransitionTrigger(channelId)?.name }
            .getOrNull()

    fun channelReadiness(channelId: String): ChannelReadiness =
        runCatching { coordinator.channelReadiness(channelId) }.getOrElse { ChannelReadiness.NO_SERVICE }

    fun meetingSpeakerAudioLevel(channelId: String, speakerEndpointKey: String): Float =
        runCatching { coordinator.meetingSpeakerAudioLevel(channelId, speakerEndpointKey) }.getOrElse { 0f }

    fun unicastCallAudioLevels(sessionId: String): Pair<Float, Float> =
        runCatching { coordinator.unicastCallAudioLevels(sessionId) }
            .getOrElse { 0f to 0f }

    fun isGroupSessionTrulyIdle(channelId: String): Boolean =
        runCatching { coordinator.isGroupSessionTrulyIdle(channelId) }.getOrElse { true }

    fun refreshStaleGroupSession(channelId: String) {
        runCatching { coordinator.refreshStaleGroupSession(channelId) }
    }

  /** Debug / field oracle — not wired to production UI in P0. */
    internal fun forceDestructiveGroupMeshRecovery(channelId: String) {
        runCatching { coordinator.forceDestructiveGroupMeshRecovery(channelId) }
    }

    /** A0.5b: returns true when GROUP bootstrap ingress must defer for hangup media barrier. */
    fun deferHangupBootstrap(channelId: String, origin: String): Boolean =
        runCatching { coordinator.deferHangupBootstrap(channelId, origin) }.getOrDefault(false)

    fun reconcileGroupMesh(channelId: String) {
        runCatching { coordinator.reconcileGroupMesh(channelId) }
    }

    internal fun reconcileGroupMeshSync(channelId: String) {
        runCatching { coordinator.reconcileGroupMeshSync(channelId) }
    }

    internal fun testSimulateGroupRosterMeshGap(sessionId: String, peerModuleId: String) {
        runCatching { coordinator.testSimulateGroupRosterMeshGap(sessionId, peerModuleId) }
    }

    internal fun testDropLocalGroupSession(sessionId: String) {
        runCatching { coordinator.testDropLocalGroupSession(sessionId) }
    }

    internal fun testPendingGroupJoinCount(sessionId: String): Int =
        runCatching { coordinator.testPendingGroupJoinCount(sessionId) }.getOrDefault(0)

    internal fun testBlockPeerControlSignaling(moduleId: String, blocked: Boolean = true) {
        runCatching { coordinator.testBlockPeerControlSignaling(moduleId, blocked) }
    }

    internal fun testBlockPeerControlSignalingSync(moduleId: String, blocked: Boolean = true) {
        coordinator.testBlockPeerControlSignalingSync(moduleId, blocked)
    }

    internal fun testTriggerGroupMeshReconnect(sessionId: String, moduleId: String): Int =
        runCatching { coordinator.testTriggerGroupMeshReconnect(sessionId, moduleId) }.getOrDefault(0)

    internal fun testNotifyPeerEdgeSignalingReady(moduleId: String) {
        runCatching { coordinator.testNotifyPeerEdgeSignalingReady(moduleId) }
    }

    internal fun testDeliverHello(signal: SignalEnvelope, fromPeer: PeerTarget) {
        runCatching { coordinator.testDeliverHello(signal, fromPeer) }
    }

    internal fun testResetLatePeerAdmissionMetrics() {
        runCatching { coordinator.testResetLatePeerAdmissionMetrics() }
    }

    internal fun testLatePeerAdmitInvokeCount(): Int =
        runCatching { coordinator.testLatePeerAdmitInvokeCount() }.getOrDefault(0)

    internal fun testReconcileGroupMeshInternalInvocationCount(): Int =
        runCatching { coordinator.testReconcileGroupMeshInternalInvocationCount() }.getOrDefault(0)

    internal fun testEnableGroupRecoveryObserve(enabled: Boolean = true) {
        runCatching { coordinator.testEnableGroupRecoveryObserve(enabled) }
    }

    internal fun testGroupRecoveryObserveEvents(): List<TestGroupRecoveryObserveEvent> =
        runCatching { coordinator.testGroupRecoveryObserveEvents() }.getOrDefault(emptyList())

    internal fun testGroupPttRecoveryPending(channelId: String): Boolean =
        runCatching { coordinator.testGroupPttRecoveryPending(channelId) }.getOrDefault(false)

    internal fun testGroupAuthorityState(channelId: String): String =
        runCatching { coordinator.testGroupAuthorityState(channelId) }.getOrDefault("UNKNOWN")

    internal fun testGroupSessionDeskSnapshot(channelId: String): String =
        runCatching { coordinator.testGroupSessionDeskSnapshot(channelId) }.getOrDefault("UNKNOWN")

    internal fun testConferenceActiveOnChannel(channelId: String): Boolean =
        runCatching { coordinator.testConferenceActiveOnChannel(channelId) }.getOrDefault(false)

    internal fun testHangupBootstrapBarrierActive(channelId: String): Boolean =
        runCatching { coordinator.testHangupBootstrapBarrierActive(channelId) }.getOrDefault(false)

    internal fun testLocalMemberOfChannel(channelId: String): Boolean =
        runCatching { coordinator.testLocalMemberOfChannel(channelId) }.getOrDefault(false)

    internal fun testSetSessionDisposition(sessionId: String, disposition: SessionDisposition) {
        runCatching { coordinator.testSetSessionDisposition(sessionId, disposition) }
    }

    internal fun testIsGroupSessionIdentityValid(sessionId: String): Boolean =
        runCatching { coordinator.testIsGroupSessionIdentityValid(sessionId) }.getOrDefault(false)

    internal fun testActivateHangupBootstrapBarrier(channelId: String) {
        runCatching { coordinator.testActivateHangupBootstrapBarrier(channelId) }
    }

    internal fun testClearHangupBootstrapBarrier(channelId: String) {
        runCatching { coordinator.testClearHangupBootstrapBarrier(channelId) }
    }

    internal fun testReleaseConferenceChannelForGroupPtt(channelId: String, reason: String = "test_post_meeting") {
        runCatching { coordinator.testReleaseConferenceChannelForGroupPtt(channelId, reason) }
    }

    internal fun testSuspendAcceptedGroupOnChannel(channelId: String): Boolean =
        runCatching { coordinator.testSuspendAcceptedGroupOnChannel(channelId) }.getOrDefault(false)

    internal fun testLeaveChannelMembership(channelId: String) {
        runCatching { coordinator.testLeaveChannelMembership(channelId) }
    }

    internal fun testSendGroupJoinToPeer(
        targetPort: Int,
        sessionId: String,
        channelId: String,
        targetModuleId: String = "M01"
    ) {
        runCatching {
            coordinator.testSendGroupJoinToPeer(
                targetHost = "127.0.0.1",
                targetPort = targetPort,
                targetModuleId = targetModuleId,
                sessionId = sessionId,
                channelId = channelId
            )
        }
    }

    fun refreshStaleConferenceSession(channelId: String) {
        runCatching { coordinator.refreshStaleConferenceSession(channelId) }
    }

    fun upsertLocalEndpoint(
        endpointId: EndpointId,
        displayName: String,
        online: Boolean,
        priority: EndpointPriority = EndpointPriority.NORMAL
    ) {
        endpointRegistry.upsertLocalEndpoint(endpointId, displayName, online, priority)
        coordinator.rebroadcastHello()
    }

    fun consumeFloorPreempted(sessionId: String): Boolean =
        coordinator.consumeFloorPreempted(sessionId)

    fun consumeAcquireTimedOut(sessionId: String): Boolean =
        coordinator.consumeAcquireTimedOut(sessionId)

    fun onlineEndpoints() = endpointRegistry.allOnline()

    internal fun simulateRemoteIceState(remoteModuleId: String, state: String) {
        coordinator.onIceStateChanged(MediaBearerScope.GROUP, remoteModuleId, state)
    }

    internal fun simulateMeshIceState(
        scope: MediaBearerScope,
        remoteModuleId: String,
        state: String
    ) {
        coordinator.onIceStateChanged(scope, remoteModuleId, state)
    }

    internal fun simulateUnicastIceState(sessionId: String, state: String) {
        coordinator.onIceStateChanged(MediaBearerScope.UNICAST, sessionId, state)
    }

    internal fun testForceRemotePlayback(moduleId: String, enabled: Boolean) {
        coordinator.testForceRemotePlayback(moduleId, enabled)
    }

    internal fun testInvariantF1BreakCount(): Int = coordinator.testInvariantF1BreakCount()

    /** Test-only: local authority belief for [channelId], not resolved system authority. */
    internal fun testAuthorityBeliefModuleId(channelId: String): String? =
        runCatching { coordinator.testAuthorityBeliefModuleId(channelId) }.getOrNull()

    internal fun testIsSessionCapturing(sessionId: String): Boolean =
        coordinator.testIsSessionCapturing(sessionId)

    internal fun testLocalMicTrackEnabled(sessionId: String): Boolean =
        coordinator.testLocalMicTrackEnabled(sessionId)

    internal fun testLocalMicTrackId(sessionId: String): String =
        coordinator.testLocalMicTrackId(sessionId)

    internal fun testGroupMicTrackEnabled(moduleId: String): Boolean =
        coordinator.testGroupMicTrackEnabled(moduleId)

    internal fun testGroupMicTrackId(moduleId: String): String =
        coordinator.testGroupMicTrackId(moduleId)

    internal fun testHasGroupEngine(moduleId: String): Boolean =
        coordinator.testHasGroupEngine(moduleId)

    internal fun testGroupMeshPcGeneration(moduleId: String): Long? =
        coordinator.testGroupMeshPcGeneration(moduleId)

    internal fun testMeshRepairSuppressedUntilMs(channelId: String): Long =
        coordinator.testMeshRepairSuppressedUntilMs(channelId)

    internal fun testCreateGroupEngine(sessionId: String, moduleId: String): Boolean =
        runCatching { coordinator.testCreateGroupEngine(sessionId, moduleId) }.getOrDefault(false)

    internal fun testReleaseGroupEngine(moduleId: String): Boolean =
        coordinator.testReleaseGroupEngine(moduleId)

    internal fun testStopGroupCapture(sessionId: String): Boolean =
        coordinator.testStopGroupCapture(sessionId)

    internal fun testHoldGroupInviteEngine(hold: Boolean) {
        runCatching { coordinator.testHoldGroupInviteEngine(hold) }
    }

    internal fun testHeldGroupInviteEngineCount(): Int =
        runCatching { coordinator.testHeldGroupInviteEngineCount() }.getOrDefault(0)

    internal fun testReleaseNextHeldGroupInviteEngine(): Boolean =
        runCatching { coordinator.testReleaseNextHeldGroupInviteEngine() }.getOrDefault(false)

    internal fun testDeliverGroupResyncRequest(
        from: EndpointAddress,
        to: EndpointAddress,
        sessionId: String,
        channelId: String,
    ) {
        runCatching { coordinator.testDeliverGroupResyncRequest(from, to, sessionId, channelId) }
    }

    internal fun testEmitUnicastMediaStats() {
        runCatching { coordinator.testEmitUnicastMediaStats() }
    }

    internal fun testSessionAccepted(sessionId: String): Boolean =
        coordinator.testSessionAccepted(sessionId)

    internal fun testUnicastOfferLineageId(sessionId: String): String? =
        coordinator.testUnicastOfferLineageId(sessionId)

    internal fun testClearUnicastOutstandingOfferLineage(sessionId: String): Boolean =
        coordinator.testClearUnicastOutstandingOfferLineage(sessionId)

    internal fun testDeliverCallAccept(
        from: EndpointAddress,
        to: EndpointAddress?,
        sessionId: String,
        payload: String,
    ) = coordinator.testDeliverCallAccept(from, to, sessionId, payload)

    internal fun testCanPublishConferenceAudio(sessionId: String): Boolean =
        coordinator.testCanPublishConferenceAudio(sessionId)

    internal fun testIsSessionPlaybackEnabled(sessionId: String): Boolean =
        coordinator.testIsSessionPlaybackEnabled(sessionId)

    internal fun testRefreshConferenceReceivePlayback(sessionId: String, reason: String = "test_refresh") {
        coordinator.testRefreshConferenceReceivePlayback(sessionId, reason)
    }

    internal fun testSetSessionPlaybackEnabled(sessionId: String, enabled: Boolean, reason: String) {
        coordinator.testSetSessionPlaybackEnabled(sessionId, enabled, reason)
    }

    internal fun testResolverLocalKey(sessionId: String): String? =
        coordinator.testResolverLocalKey(sessionId)

    internal fun testFloorRequestVersion(sessionId: String): Long? =
        coordinator.testFloorRequestVersion(sessionId)

    internal fun testPendingFloorRequestVersion(sessionId: String): Long? =
        coordinator.testPendingFloorRequestVersion(sessionId)

    internal fun testLocalFloorTokenValidity(sessionId: String): String? =
        coordinator.testLocalFloorTokenValidity(sessionId)

    internal fun testInjectFloorGranted(
        sessionId: String,
        authority: EndpointAddress,
        grantee: EndpointAddress,
        floorVersion: Long,
        floorEpoch: Long = 0L,
        requestVersion: Long? = null
    ) {
        coordinator.testInjectFloorGranted(
            sessionId,
            authority,
            grantee,
            floorVersion,
            floorEpoch,
            requestVersion
        )
    }

    internal fun testInjectFloorControl(
        sessionId: String,
        type: com.talkback.core.model.SignalType,
        authority: EndpointAddress,
        target: EndpointAddress,
        floorVersion: Long,
        floorEpoch: Long,
        requestVersion: Long?,
    ) {
        coordinator.testInjectFloorControl(
            sessionId,
            type,
            authority,
            target,
            floorVersion,
            floorEpoch,
            requestVersion,
        )
    }

    internal fun testArmFloorRequest(sessionId: String): Long =
        coordinator.testArmFloorRequest(sessionId)

    internal fun testCancelFloorRequest(sessionId: String) {
        coordinator.testCancelFloorRequest(sessionId)
    }

    internal fun testRefreshIceReachability(remoteModuleId: String, state: String) {
        coordinator.testRefreshIceReachability(remoteModuleId, state)
    }

    internal fun testForceGroupAnchorTopology(channelId: String) {
        coordinator.testForceGroupAnchorTopology(channelId)
    }

    internal fun testSeedAuthorityDigestForChannel(channelId: String) {
        coordinator.testSeedAuthorityDigestForChannel(channelId)
    }

    internal fun testSeedDuplicateGroupSession(
        channelId: String,
        sessionId: String,
        initiatorModuleId: String,
        connectedPeerModuleIds: List<String> = emptyList()
    ) {
        coordinator.testSeedDuplicateGroupSession(
            channelId,
            sessionId,
            initiatorModuleId,
            connectedPeerModuleIds
        )
    }

    internal fun hasGroupMediaEngine(remoteModuleId: String): Boolean =
        coordinator.hasGroupMediaEngine(remoteModuleId)

    internal fun mediaSessionReuseCount(): Int = coordinator.mediaSessionReuseCount()

    internal fun conferenceMediaGeneration(remoteModuleId: String): Long? =
        coordinator.conferenceMediaGeneration(remoteModuleId)

    internal fun testPlantConferenceReclaimFixture(
        channelId: String,
        sessionId: String,
        hostModuleId: String,
        accepted: Boolean,
        establishingInvite: Boolean,
        hostIceState: String
    ) {
        coordinator.testPlantConferenceReclaimFixture(
            channelId = channelId,
            sessionId = sessionId,
            hostModuleId = hostModuleId,
            accepted = accepted,
            establishingInvite = establishingInvite,
            hostIceState = hostIceState
        )
    }

    internal fun testInjectCallReject(
        fromModuleId: String,
        sessionId: String,
        payload: String,
        fromPeer: com.talkback.core.signaling.PeerTarget,
    ): Boolean = coordinator.testInjectCallReject(fromModuleId, sessionId, payload, fromPeer)

    internal fun testInjectGroupInvite(
        callerModuleId: String,
        channelId: String,
        sessionId: String,
        initiatorModuleId: String,
        fromPeer: com.talkback.core.signaling.PeerTarget,
        memberModuleIds: List<String> = listOf("M01", "M02", "M03"),
        sdp: String = "v=0"
    ): Boolean = coordinator.testInjectGroupInvite(
        callerModuleId,
        channelId,
        sessionId,
        initiatorModuleId,
        fromPeer,
        memberModuleIds,
        sdp
    )

    internal fun testPairwiseMeshObligationForPeer(
        sessionId: String,
        peerModuleId: String
    ): TalkbackCoordinator.TestPairwiseMeshObligationSnapshot? =
        coordinator.testPairwiseMeshObligationForPeer(sessionId, peerModuleId)

    internal fun testSendGroupMeshInvites(
        sessionId: String,
        invitees: List<com.talkback.core.model.EndpointAddress>
    ): Int = coordinator.testSendGroupMeshInvites(sessionId, invitees)

    internal fun testClassifyAdmissionForPeer(
        sessionId: String,
        peerModuleId: String,
        coldAdmissionRequired: Boolean = false
    ): String = coordinator.testClassifyAdmissionForPeer(sessionId, peerModuleId, coldAdmissionRequired)

    internal fun testDispatchNewInviteeAdmission(sessionId: String, peerModuleId: String): String =
        coordinator.testDispatchNewInviteeAdmission(sessionId, peerModuleId)

    internal fun testObserveBlockedGroupInviteAdmission(sessionId: String, peerModuleId: String): String =
        coordinator.testObserveBlockedGroupInviteAdmission(sessionId, peerModuleId)

    internal fun testPrepareGroupSessionForPairwiseMeshAdmission(
        channelId: String,
        sessionId: String,
        initiatorModuleId: String,
        memberModuleIds: List<String>,
        meshCompletedPeerIds: Set<String> = emptySet(),
        rosterEpoch: Long = 1L
    ) {
        coordinator.testPrepareGroupSessionForPairwiseMeshAdmission(
            channelId,
            sessionId,
            initiatorModuleId,
            memberModuleIds,
            meshCompletedPeerIds,
            rosterEpoch
        )
    }

    internal fun testInjectMembershipSnapshotInvite(
        callerModuleId: String,
        channelId: String,
        sessionId: String,
        fromPeer: com.talkback.core.signaling.PeerTarget,
        memberModuleIds: List<String>,
        rosterEpoch: Long,
        anchorEpoch: Long = 0L,
        sessionMode: com.talkback.core.model.MeshSessionMode =
            com.talkback.core.model.MeshSessionMode.GROUP,
        reviewFacts: Map<String, String> = emptyMap(),
    ): Boolean = coordinator.testInjectMembershipSnapshotInvite(
        callerModuleId,
        channelId,
        sessionId,
        fromPeer,
        memberModuleIds,
        rosterEpoch,
        anchorEpoch,
        sessionMode,
        reviewFacts,
    )

    internal fun testFloorAdmissionFactsEpochWatermark(sessionId: String): Long? =
        coordinator.testFloorAdmissionFactsEpochWatermark(sessionId)

    internal fun testFloorAdmissionFactsAuthorityModuleId(sessionId: String): String? =
        coordinator.testFloorAdmissionFactsAuthorityModuleId(sessionId)

    internal fun testSimulateLocalMembershipBootstrapDrift(sessionId: String): Boolean =
        coordinator.testSimulateLocalMembershipBootstrapDrift(sessionId)

    internal fun testSimulateAcceptSentAdmission(sessionId: String, admissionId: String): Boolean =
        coordinator.testSimulateAcceptSentAdmission(sessionId, admissionId)

    internal fun testEnsureMemberPendingAdmission(sessionId: String, moduleId: String): String? =
        coordinator.testEnsureMemberPendingAdmission(sessionId, moduleId)

    internal fun testPendingAdmissionId(sessionId: String, moduleId: String): String? =
        coordinator.testPendingAdmissionId(sessionId, moduleId)

    internal fun testResetGroupFloorEpochForDesk(sessionId: String): Boolean =
        coordinator.testResetGroupFloorEpochForDesk(sessionId)

    internal fun testSeedMembershipAuthorityConfirmation(
        sessionId: String,
        authorityModuleId: String,
        rosterEpoch: Long,
        confirmedModuleIds: List<String>,
    ): Boolean =
        coordinator.testSeedMembershipAuthorityConfirmation(
            sessionId,
            authorityModuleId,
            rosterEpoch,
            confirmedModuleIds,
        )

    internal fun testEnsureHostSelfActive(sessionId: String): Boolean =
        coordinator.testEnsureHostSelfActive(sessionId)

    internal fun testPrepareConferenceMembershipSnapshotAuthorityDesk(
        channelId: String,
        groupSessionId: String,
        conferenceSessionId: String,
        groupAuthorityModuleId: String,
        conferenceHostModuleId: String,
        groupMemberModuleIds: List<String>,
        conferenceMemberModuleIds: List<String>,
        conferenceRosterEpoch: Long,
        leftModuleIds: Set<String> = emptySet(),
    ) {
        coordinator.testPrepareConferenceMembershipSnapshotAuthorityDesk(
            channelId,
            groupSessionId,
            conferenceSessionId,
            groupAuthorityModuleId,
            conferenceHostModuleId,
            groupMemberModuleIds,
            conferenceMemberModuleIds,
            conferenceRosterEpoch,
            leftModuleIds,
        )
    }

    internal fun testApplyAcceptedConferenceRoster(sessionId: String, moduleIds: List<String>) =
        coordinator.testApplyAcceptedConferenceRoster(sessionId, moduleIds)

    internal fun testConferenceUiRosterModuleIds(sessionId: String): Set<String> =
        coordinator.testConferenceUiRosterModuleIds(sessionId)

    internal fun testConferenceLeaveTombstoneModuleIds(sessionId: String): Set<String> =
        coordinator.testConferenceLeaveTombstoneModuleIds(sessionId)

    internal fun testGroupSessionRosterEpoch(sessionId: String): Long =
        coordinator.testGroupSessionRosterEpoch(sessionId)

    internal fun testGroupSessionMemberModuleIds(sessionId: String): Set<String> =
        coordinator.testGroupSessionMemberModuleIds(sessionId)

    internal fun testAcceptedSessionIds(): Set<String> =
        coordinator.testAcceptedSessionIds()

    internal fun testConferenceLocalAdmissionId(sessionId: String): Long =
        coordinator.testConferenceLocalAdmissionId(sessionId)

    internal fun testIsConferenceLeaveSignaled(sessionId: String, localAdmissionId: Long): Boolean =
        coordinator.testIsConferenceLeaveSignaled(sessionId, localAdmissionId)

    internal fun testClearConferenceLeaveSignal(sessionId: String, localAdmissionId: Long) =
        coordinator.testClearConferenceLeaveSignal(sessionId, localAdmissionId)

    internal fun testMarkConferenceLeaveSignaled(sessionId: String, localAdmissionId: Long): Boolean =
        coordinator.testMarkConferenceLeaveSignaled(sessionId, localAdmissionId)

    internal fun testBeginConferenceLocalAdmission(sessionId: String): Long =
        coordinator.testBeginConferenceLocalAdmission(sessionId)

    internal fun testRefreshConferenceControlSnapshot(sessionId: String) =
        coordinator.testRefreshConferenceControlSnapshot(sessionId)

    internal fun testBlockCoordinator(
        entered: java.util.concurrent.CountDownLatch,
        release: java.util.concurrent.CountDownLatch,
        waitTimeoutSec: Long = 60L,
    ) {
        coordinator.testBlockCoordinator(entered, release, waitTimeoutSec)
    }

    internal fun testDispatchConferenceLeaveFastPathOnly(
        sessionId: String,
        reason: String = "TEST_LEAVE",
        caller: String = "desk",
    ) {
        coordinator.testDispatchConferenceLeaveFastPathOnly(sessionId, reason, caller)
    }

    internal fun testHangupCleanupExpected(sessionId: String, expectedAdmissionId: Long) {
        coordinator.testHangupCleanupExpected(sessionId, expectedAdmissionId)
    }

    internal fun testLeaveCleanupExpected(
        sessionId: String,
        expectedAdmissionId: Long,
        reason: String = "TEST_LEAVE",
        caller: String = "desk",
    ) {
        coordinator.testLeaveCleanupExpected(sessionId, expectedAdmissionId, reason, caller)
    }

    internal fun testHasConferenceSession(sessionId: String): Boolean =
        coordinator.testHasConferenceSession(sessionId)

    internal fun testHoldConferenceAcceptEngine(hold: Boolean) {
        coordinator.testHoldConferenceAcceptEngine(hold)
    }

    internal fun testHoldConferenceMediaRelease(hold: Boolean) {
        coordinator.testHoldConferenceMediaRelease(hold)
    }

    internal fun testReleaseNextHeldConferenceMediaRelease(): Boolean =
        coordinator.testReleaseNextHeldConferenceMediaRelease()

    internal fun testConferenceReleaseInFlight(moduleId: String): Boolean =
        coordinator.testConferenceReleaseInFlight(moduleId)

    internal fun testFireReleaseWatchdog(moduleId: String): Boolean =
        coordinator.testFireReleaseWatchdog(moduleId)

    internal fun testHoldDeferredContinuationProvision(hold: Boolean) {
        coordinator.testHoldDeferredContinuationProvision(hold)
    }

    internal fun testHeldDeferredContinuationCount(): Int =
        coordinator.testHeldDeferredContinuationCount()

    internal fun testReleaseNextDeferredContinuation(): Boolean =
        coordinator.testReleaseNextDeferredContinuation()

    internal fun testMeshEngineScope(moduleId: String): String? =
        coordinator.testMeshEngineScope(moduleId)

    internal fun testDeliveredEngineCount(moduleId: String): Int =
        coordinator.testDeliveredEngineCount(moduleId)

    internal fun testHeldConferenceAcceptEngineCount(): Int =
        coordinator.testHeldConferenceAcceptEngineCount()

    internal fun testReleaseNextHeldConferenceAcceptEngine(): Boolean =
        coordinator.testReleaseNextHeldConferenceAcceptEngine()

    internal fun testExpireConferenceRejoinWait(channelId: String): Boolean =
        coordinator.testExpireConferenceRejoinWait(channelId)

    internal fun testPreviewPairwiseMeshAdmissionActivation(
        sessionId: String,
        remoteModuleId: String
    ): String = coordinator.testPreviewPairwiseMeshAdmissionActivation(sessionId, remoteModuleId)

    internal fun testParticipantInviteState(sessionId: String, remoteModuleId: String): String? =
        coordinator.testParticipantInviteState(sessionId, remoteModuleId)

    internal fun testForceParticipantInviting(sessionId: String, remoteModuleId: String) {
        coordinator.testForceParticipantInviting(sessionId, remoteModuleId)
    }

    internal fun testRemoteSignalingInFlight(sessionId: String, remoteModuleId: String): Boolean =
        coordinator.testRemoteSignalingInFlight(sessionId, remoteModuleId)

    internal fun testMeshSignalingState(sessionId: String, remoteModuleId: String): String? =
        coordinator.testMeshSignalingState(sessionId, remoteModuleId)

    internal fun testLastOutboundGroupInvitePayload(
        sessionId: String,
        remoteModuleId: String
    ) = coordinator.testLastOutboundGroupInvitePayload(sessionId, remoteModuleId)

    internal fun testSendMembershipSnapshotInvite(sessionId: String, remoteModuleId: String): Boolean =
        coordinator.testSendMembershipSnapshotInvite(sessionId, remoteModuleId)

    internal fun testLocalFloorAdmissionState(sessionId: String): LocalFloorAdmissionState? =
        coordinator.testLocalFloorAdmissionState(sessionId)

    internal fun testLocalAdmissionId(sessionId: String): String? =
        coordinator.testLocalAdmissionId(sessionId)

    internal fun testActiveAdmissionId(sessionId: String, moduleId: String): String? =
        coordinator.testActiveAdmissionId(sessionId, moduleId)

    internal fun testAdmissionReadyIsReady(sessionId: String, moduleId: String): Boolean =
        coordinator.testAdmissionReadyIsReady(sessionId, moduleId)

    internal fun testResolveFloorAuthoritySuccessor(sessionId: String): String? =
        coordinator.testResolveFloorAuthoritySuccessor(sessionId)

    internal fun testLocalIsFloorAuthority(sessionId: String): Boolean =
        coordinator.testLocalIsFloorAuthority(sessionId)

    internal fun testReconcileGroupFloorAuthority(sessionId: String, reason: String = "test") {
        coordinator.testReconcileGroupFloorAuthority(sessionId, reason)
    }

    internal fun testAdmissionReadyObservationStatus(sessionId: String, moduleId: String): String? =
        coordinator.testAdmissionReadyObservationStatus(sessionId, moduleId)

    internal fun testClearAdmissionReadyObservations(sessionId: String) =
        coordinator.testClearAdmissionReadyObservations(sessionId)

    internal fun testClearMemberAdmissionFact(sessionId: String, moduleId: String): Boolean =
        coordinator.testClearMemberAdmissionFact(sessionId, moduleId)

    internal fun testGroupFloorControlObserved(sessionId: String): Boolean =
        coordinator.testGroupFloorControlObserved(sessionId)

    internal fun testRebroadcastHello() {
        coordinator.rebroadcastHello()
    }

    internal fun testConfigureSplitGroupAuthority(
        channelId: String,
        anchorModuleId: String,
        floorAuthorityModuleId: String,
    ) = coordinator.testConfigureSplitGroupAuthority(channelId, anchorModuleId, floorAuthorityModuleId)

    internal fun testSetFloorAdmissionResyncDisabled(disabled: Boolean) =
        coordinator.testSetFloorAdmissionResyncDisabled(disabled)

    internal fun testBootstrapAdmissionIntentState(channelId: String, moduleId: String): String? =
        coordinator.testBootstrapAdmissionIntentState(channelId, moduleId)

    // ADR-0057 GBC post-verification / ownership seams
    internal fun testGbcSnapshot(channelId: String) = coordinator.testGbcSnapshot(channelId)

    internal fun testGbcLastEffects(channelId: String) = coordinator.testGbcLastEffects(channelId)

    internal fun testGbcAcceptVerifiedFact(
        channelId: String,
        fact: com.talkback.core.session.gbc.AuthoritativeGenerationFact,
    ) = coordinator.testGbcAcceptVerifiedFact(channelId, fact)

    internal fun testGbcObserveLocalGeneration(
        channelId: String,
        generationIdentity: String?,
        treatedAsCurrent: Boolean,
    ) = coordinator.testGbcObserveLocalGeneration(channelId, generationIdentity, treatedAsCurrent)

    internal fun testGbcObserveAcquisitionIfUnresolved(channelId: String, reason: String) =
        coordinator.testGbcObserveAcquisitionIfUnresolved(channelId, reason)

    internal fun testGbcStubVerifierSuccess(
        candidate: com.talkback.core.session.gbc.GenerationFactCandidate,
    ) = coordinator.testGbcStubVerifierSuccess(candidate)

    internal fun testGbcOnHelloLocate(channelId: String, holderModuleId: String) =
        coordinator.testGbcOnHelloLocate(channelId, holderModuleId)

    internal fun testGbcScheduleAcquisition(channelId: String, correlation: String) =
        coordinator.testGbcScheduleAcquisition(channelId, correlation)

    internal fun testGbcOnCandidateResponse(
        channelId: String,
        correlation: String?,
        candidate: com.talkback.core.session.gbc.GenerationFactCandidate,
        admissiblePath: Boolean,
    ) = coordinator.testGbcOnCandidateResponse(channelId, correlation, candidate, admissiblePath)

    internal fun testSendGenerationFactRequests(channelId: String, correlation: String) =
        coordinator.testSendGenerationFactRequests(channelId, correlation)

    internal fun testPreviewBootstrapEdgeReadyRetry(channelId: String, moduleId: String): String =
        coordinator.testPreviewBootstrapEdgeReadyRetry(channelId, moduleId)

    internal fun testRunPairwiseMeshAdmissionActivation(
        sessionId: String,
        remoteModuleId: String
    ) {
        coordinator.testRunPairwiseMeshAdmissionActivation(sessionId, remoteModuleId)
    }

    internal fun testRunConferenceHealthCleanup(channelId: String) {
        coordinator.testRunConferenceHealthCleanup(channelId)
    }

    internal fun testEdgeRecoveryFacts(sessionId: String) =
        coordinator.testEdgeRecoveryFacts(sessionId)

    internal fun testEdgeObligationOpen(sessionId: String, remoteModuleId: String): Boolean =
        coordinator.testEdgeObligationOpen(sessionId, remoteModuleId)

    internal fun testEdgeObligationClosed(sessionId: String, remoteModuleId: String): Boolean =
        coordinator.testEdgeObligationClosed(sessionId, remoteModuleId)

    internal fun testObligationCloseReason(sessionId: String, remoteModuleId: String) =
        coordinator.testObligationCloseReason(sessionId, remoteModuleId)

    internal fun testCanAuthorityPrune(sessionId: String, remoteModuleId: String): Boolean =
        coordinator.testCanAuthorityPrune(sessionId, remoteModuleId)

    internal fun testAuthorityPruneConferenceMember(sessionId: String, moduleId: String) {
        coordinator.testAuthorityPruneConferenceMember(sessionId, moduleId)
    }

    internal fun testObligationDeadlineAt(sessionId: String, remoteModuleId: String): Long? =
        coordinator.testObligationDeadlineAt(sessionId, remoteModuleId)

    internal fun testIsEdgeRecovering(sessionId: String, remoteModuleId: String): Boolean =
        coordinator.testIsEdgeRecovering(sessionId, remoteModuleId)

    internal fun testConferenceMembershipEpoch(sessionId: String): Long =
        coordinator.testConferenceMembershipEpoch(sessionId)

    internal fun testNotifyRemoteModuleRecovered(moduleId: String) {
        coordinator.testNotifyRemoteModuleRecovered(moduleId)
    }

    internal fun testInjectEndpointText(
        from: EndpointAddress,
        to: EndpointAddress,
        messageId: String,
        text: String,
        fromPeer: PeerTarget
    ) {
        coordinator.testInjectEndpointText(from, to, messageId, text, fromPeer)
    }

    fun debugPr52cCreateDeferredIntent(remoteModuleId: String): String? =
        coordinator.debugPr52cCreateDeferredIntent(remoteModuleId)

    fun debugPr52cBlockDispatch(remoteModuleId: String): Boolean =
        coordinator.debugPr52cBlockDispatch(remoteModuleId)

    fun debugPr52cFireNegotiationCanExecute(remoteModuleId: String): Boolean =
        coordinator.debugPr52cFireNegotiationCanExecute(remoteModuleId)

    fun debugPr52cReleaseDispatch(remoteModuleId: String): Boolean =
        coordinator.debugPr52cReleaseDispatch(remoteModuleId)

    fun debugExplicitSupersedeDeferredIntent(remoteModuleId: String): Boolean =
        coordinator.debugExplicitSupersedeDeferredIntent(remoteModuleId)

    fun debugD1ArmDropRecoveryOfferIngress(): Boolean =
        coordinator.debugD1ArmDropRecoveryOfferIngress()

    fun debugD1ClearIngressMissInjection(): Boolean =
        coordinator.debugD1ClearIngressMissInjection()

    internal fun testProfile01HeadSourceAbsentPeers(sessionId: String): Set<String> =
        coordinator.testProfile01HeadSourceAbsentPeers(sessionId)

    internal fun testMarkProfile01HeadSourceAbsent(sessionId: String, moduleId: String) =
        coordinator.testMarkProfile01HeadSourceAbsent(sessionId, moduleId)

    internal fun testMaybePublishHeadSourceToRejoinedPeer(
        sessionId: String,
        remoteModuleId: String,
        reason: String,
    ) = coordinator.testMaybePublishHeadSourceToRejoinedPeer(sessionId, remoteModuleId, reason)

    internal fun testOnMeetingProfile01LocalShadowWireConsumptionReady(
        sessionId: String,
        reason: String,
    ) = coordinator.onMeetingProfile01LocalShadowWireConsumptionReady(sessionId, reason)

    fun debugP1cRepublishMediaKeyPackageAfterPeerBind(remoteModuleId: String): Boolean =
        coordinator.debugP1cRepublishMediaKeyPackageAfterPeerBind(remoteModuleId)

    fun debugP1cEmitRecipientKeyVersionMismatchFixture(
        remoteModuleId: String,
        wireRecipientKeyVersion: Long? = null,
    ): Boolean =
        coordinator.debugP1cEmitRecipientKeyVersionMismatchFixture(
            remoteModuleId,
            wireRecipientKeyVersion,
        )

    fun debugPaSr5RotateLocalConferenceSource(remoteModuleId: String): Boolean =
        coordinator.debugPaSr5RotateLocalConferenceSource(remoteModuleId)

    fun debugRc1PilotEnable(enabled: Boolean): Boolean =
        coordinator.debugRc1PilotEnable(enabled)

    fun debugRc1ArmCutover(remoteModuleId: String): Boolean =
        coordinator.debugRc1ArmCutover(remoteModuleId)

    fun debugRc1ExecuteCutover(remoteModuleId: String): Boolean =
        coordinator.debugRc1ExecuteCutover(remoteModuleId)

    fun debugRc1Rollback(remoteModuleId: String): Boolean =
        coordinator.debugRc1Rollback(remoteModuleId)

    fun debugSuppressSuccessorAttemptArm(remoteModuleId: String, ttlMs: Long = 180_000L): Boolean =
        coordinator.debugSuppressSuccessorAttemptArm(remoteModuleId, ttlMs)

    fun debugSuppressSuccessorAttemptClear(remoteModuleId: String): Boolean =
        coordinator.debugSuppressSuccessorAttemptClear(remoteModuleId)

    fun debugMembershipFirstPairwiseHarness(
        channelId: String,
        peerModuleId: String,
        triggerActivation: Boolean = true,
        rosterOnly: Boolean = false
    ): Boolean = coordinator.debugMembershipFirstPairwiseHarness(
        channelId,
        peerModuleId,
        triggerActivation,
        rosterOnly
    )

    fun debugPairwiseMeshAdmissionActivate(channelId: String, peerModuleId: String): Boolean =
        coordinator.debugPairwiseMeshAdmissionActivate(channelId, peerModuleId)

    fun debugReleaseP180HarnessMeshPlannerSuppress(): Boolean =
        coordinator.debugReleaseP180HarnessMeshPlannerSuppress()

    fun debugArmP180HarnessMeshPlannerSuppress(ttlMs: Long = 300_000L): Boolean =
        coordinator.debugArmP180HarnessMeshPlannerSuppress(ttlMs)

    fun debugHarnessSyncMembershipView(
        channelId: String,
        memberModuleIdsCsv: String,
        unsatisfiedPeerModuleId: String? = null
    ): Boolean = coordinator.debugHarnessSyncMembershipView(
        channelId,
        memberModuleIdsCsv,
        unsatisfiedPeerModuleId
    )

    fun debugProbePairwiseMeshObligation(channelId: String, peerModuleId: String): Boolean =
        coordinator.debugProbePairwiseMeshObligation(channelId, peerModuleId)
}