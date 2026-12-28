package com.talkback.appprod.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.talkback.app.TalkbackSessionSnapshot
import com.talkback.appprod.R
import com.talkback.appprod.conference.JoinMeetingIntent
import com.talkback.appprod.TalkbackApp
import com.talkback.appprod.data.AppConfig
import com.talkback.appprod.data.AppConfigStore
import com.talkback.appprod.data.ChannelMode
import com.talkback.appprod.runtime.ChannelWarmupPolicy
import com.talkback.appprod.endpointtext.ChannelConversationStore
import com.talkback.appprod.endpointtext.ChannelConversationSummary
import com.talkback.appprod.endpointtext.ChannelTextRecord
import com.talkback.appprod.endpointtext.ConversationSummary
import com.talkback.appprod.endpointtext.EndpointTextInboundNotifier
import com.talkback.appprod.endpointtext.EndpointTextDirection
import com.talkback.appprod.endpointtext.EndpointTextRecord
import com.talkback.appprod.endpointtext.InboundAttachmentPersistence
import com.talkback.appprod.endpointtext.MessageAttachmentInfo
import com.talkback.appprod.endpointtext.MessageAttachmentStorage
import android.net.Uri
import com.talkback.core.endpointattachment.AttachmentChunker
import com.talkback.core.endpointattachment.bulk.EndpointBulkAttachmentEvent
import com.talkback.appprod.endpointtext.AttachmentTransferStage
import com.talkback.appprod.endpointtext.BulkOutboxItem
import com.talkback.appprod.endpointtext.StreamingFileHasher
import java.io.File
import java.util.UUID
import com.talkback.core.endpointattachment.AttachmentKind
import com.talkback.core.endpointattachment.ChannelAttachmentEvent
import com.talkback.core.endpointattachment.EndpointAttachmentEvent
import com.talkback.core.endpointtext.EndpointTextEvent
import com.talkback.core.channeltext.ChannelTextEvent
import com.talkback.core.session.ChannelReadiness
import com.talkback.core.session.ConferenceRuntimePhase
import com.talkback.core.session.UnicastCallPhase
import com.talkback.appprod.data.TaskProfile
import com.talkback.appprod.data.TaskProfileManager
import com.talkback.appprod.service.TalkbackForegroundService
import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.ptt.PttEmitTracer
import com.talkback.core.ptt.PttState
import com.talkback.core.session.CppMembership
import com.talkback.core.session.ConferencePresenceUiBind
import com.talkback.core.session.ConferenceParticipantViewState
import com.talkback.core.session.SessionType
import com.talkback.core.util.ChannelObservabilityLog
import com.talkback.core.util.TalkbackLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TalkViewModel(
    private val appContext: Context,
    private val configStore: AppConfigStore
) : ViewModel() {
    private val app = TalkbackApp.get(appContext)
    private val localizedContext: Context
        get() = AppLocaleController.localizedContext(appContext)
    private val manager get() = app.runtimeManager
    private val conversationStore = app.conversationStore
    private val channelConversationStore = app.channelConversationStore
    private val messagePersistence = app.messagePersistence
    private val attachmentStorage: MessageAttachmentStorage = app.messageAttachmentStorage
    private val taskProfileManager = TaskProfileManager(appContext)

    private val _uiState = MutableStateFlow(buildIdleState(configStore.load()))
    val uiState: StateFlow<TalkUiState> = _uiState.asStateFlow()

    private var pollJob: Job? = null
    private var pollConsumerCount = 0
    private var serviceRunning = false
    private var serviceDetail = ""
    private val pttMutex = Mutex()
    @Volatile
    private var armedPttSessionId: String? = null
    @Volatile
    private var pttInteractionGeneration = 0L
    @Volatile
    private var meetingStartedAtMs: Long? = null
    @Volatile
    private var wasConferenceActive = false
    @Volatile
    private var conferenceEndReason: ConferenceEndReason = ConferenceEndReason.NONE
    @Volatile
    private var lastSyncedMeetingPreferred: Boolean? = null
    @Volatile
    private var lastKnownConferenceSessionId: String? = null
    @Volatile
    private var lastKnownConferenceHost: Boolean = false
    @Volatile
    private var meetingLeaveInFlight: Boolean = false
    /** Talk page PTT/Meeting tab selection — navigation only; does not drive input binding. */
    @Volatile
    private var userSelectedTab: UserSelectedTab = UserSelectedTab.PTT
    /**
     * Accept succeeded: keep meeting overlay/CONNECTING until a refresh started
     * after commit observes coordinator state. Drops stale pre-accept snapshots.
     */
    @Volatile
    private var meetingAcceptHoldSessionId: String? = null
    @Volatile
    private var meetingAcceptCommittedAtMs: Long = 0L

    private val _openMeetingEvents = MutableSharedFlow<MeetingNavigation>(extraBufferCapacity = 1)
    val openMeetingEvents: SharedFlow<MeetingNavigation> = _openMeetingEvents.asSharedFlow()

    private val _toastMessageRes = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val toastMessageRes: SharedFlow<Int> = _toastMessageRes.asSharedFlow()

    private val _liveRemoteTrack = MutableStateFlow<org.webrtc.VideoTrack?>(null)
    val liveRemoteTrack: StateFlow<org.webrtc.VideoTrack?> = _liveRemoteTrack.asStateFlow()

    private val _channelTasks =
        MutableStateFlow<List<com.talkback.core.channeltask.ChannelTaskSnapshot>>(emptyList())
    val channelTasks: StateFlow<List<com.talkback.core.channeltask.ChannelTaskSnapshot>> =
        _channelTasks.asStateFlow()
    private val _selectedChannelTaskId = MutableStateFlow<String?>(null)
    val selectedChannelTaskId: StateFlow<String?> = _selectedChannelTaskId.asStateFlow()

    private val _endpointTextReceived =
        MutableSharedFlow<EndpointTextUiEvent>(extraBufferCapacity = 16)
    val endpointTextReceived: SharedFlow<EndpointTextUiEvent> =
        _endpointTextReceived.asSharedFlow()

    private val _conversationUi = MutableStateFlow(ConversationListUiState())
    val conversationUi: StateFlow<ConversationListUiState> = _conversationUi.asStateFlow()

    private val _bulkOutbox = MutableStateFlow<List<BulkOutboxItem>>(emptyList())
    val bulkOutbox: StateFlow<List<BulkOutboxItem>> = _bulkOutbox.asStateFlow()

    private val inboundNotifier = app.endpointTextInboundNotifier

    private val endpointTextSink: (EndpointTextEvent) -> Unit = { event ->
        conversationStore.append(
            EndpointTextRecord(
                endpointKey = event.from.key,
                text = event.text,
                timestampMs = System.currentTimeMillis(),
                direction = EndpointTextDirection.INBOUND
            )
        )
        refreshConversationUi()
        val label = endpointLabelForKey(event.from.key)
        val team = teamDisplayName()
        inboundNotifier.onInbound(event.from.key, label, team)
        _endpointTextReceived.tryEmit(
            EndpointTextUiEvent(
                fromKey = event.from.key,
                fromLabel = label,
                teamName = team
            )
        )
    }

    private val channelTextSink: (ChannelTextEvent) -> Unit = { event ->
        val label = endpointLabelForKey(event.from.key)
        channelConversationStore.append(
            ChannelTextRecord(
                channelId = event.channelId,
                text = event.text,
                timestampMs = System.currentTimeMillis(),
                direction = EndpointTextDirection.INBOUND,
                senderKey = event.from.key,
                senderLabel = label
            )
        )
        refreshConversationUi()
        val team = teamDisplayName()
        if (!channelConversationStore.isOpen(event.channelId)) {
            inboundNotifier.onChannelInbound(event.channelId, team)
        }
    }

    private val endpointBulkAttachmentSink: (EndpointBulkAttachmentEvent) -> Unit = sink@{ event ->
        val info = MessageAttachmentInfo(
            kind = event.kind,
            mimeType = event.mimeType,
            fileName = event.fileName,
            localPath = event.localFile.absolutePath,
            sizeBytes = event.localFile.length(),
        )
        val persisted = InboundAttachmentPersistence.persistAfterCommit(
            attachmentLocalPath = event.localFile.absolutePath,
            storage = attachmentStorage,
            persistence = messagePersistence,
        ) {
            conversationStore.append(
                EndpointTextRecord(
                    endpointKey = event.from.key,
                    text = event.caption.orEmpty(),
                    timestampMs = System.currentTimeMillis(),
                    direction = EndpointTextDirection.INBOUND,
                    attachment = info,
                )
            )
        }
        if (!persisted) return@sink
        refreshConversationUi()
        val label = endpointLabelForKey(event.from.key)
        inboundNotifier.onInbound(event.from.key, label, teamDisplayName())
    }

    private val endpointAttachmentSink: (EndpointAttachmentEvent) -> Unit = sink@{ event ->
        val file = attachmentStorage.commitVerified(
            event.attachmentId,
            event.fileName,
            event.bytes,
            event.sha256
        ) ?: return@sink
        val info = MessageAttachmentInfo(
            kind = event.kind,
            mimeType = event.mimeType,
            fileName = event.fileName,
            localPath = file.absolutePath,
            sizeBytes = file.length()
        )
        val persisted = InboundAttachmentPersistence.persistAfterCommit(
            attachmentLocalPath = file.absolutePath,
            storage = attachmentStorage,
            persistence = messagePersistence
        ) {
            conversationStore.append(
                EndpointTextRecord(
                    endpointKey = event.from.key,
                    text = event.caption.orEmpty(),
                    timestampMs = System.currentTimeMillis(),
                    direction = EndpointTextDirection.INBOUND,
                    attachment = info
                )
            )
        }
        if (!persisted) return@sink
        refreshConversationUi()
        val label = endpointLabelForKey(event.from.key)
        val team = teamDisplayName()
        inboundNotifier.onInbound(event.from.key, label, team)
    }

    private val channelAttachmentSink: (ChannelAttachmentEvent) -> Unit = sink@{ event ->
        val file = attachmentStorage.commitVerified(
            event.attachmentId,
            event.fileName,
            event.bytes,
            event.sha256
        ) ?: return@sink
        val info = MessageAttachmentInfo(
            kind = event.kind,
            mimeType = event.mimeType,
            fileName = event.fileName,
            localPath = file.absolutePath,
            sizeBytes = file.length()
        )
        val label = endpointLabelForKey(event.from.key)
        val persisted = InboundAttachmentPersistence.persistAfterCommit(
            attachmentLocalPath = file.absolutePath,
            storage = attachmentStorage,
            persistence = messagePersistence
        ) {
            channelConversationStore.append(
                ChannelTextRecord(
                    channelId = event.channelId,
                    text = event.caption.orEmpty(),
                    timestampMs = System.currentTimeMillis(),
                    direction = EndpointTextDirection.INBOUND,
                    senderKey = event.from.key,
                    senderLabel = label,
                    attachment = info
                )
            )
        }
        if (!persisted) return@sink
        refreshConversationUi()
        val team = teamDisplayName()
        if (!channelConversationStore.isOpen(event.channelId)) {
            inboundNotifier.onChannelInbound(event.channelId, team)
        }
    }

    init {
        MeetingPresenceDisplay.receivePathLivenessProvider =
            RuntimeReceivePathLivenessProvider { manager.getRuntime() }
        manager.onEndpointTextReceived = endpointTextSink
        manager.onChannelTextReceived = channelTextSink
        manager.onEndpointAttachmentReceived = endpointAttachmentSink
        manager.onEndpointBulkAttachmentReceived = endpointBulkAttachmentSink
        manager.onChannelAttachmentReceived = channelAttachmentSink
        manager.onRemoteLiveVideoTrack = { track ->
            _liveRemoteTrack.value = track
        }
        manager.onChannelTaskUpdated = {
            viewModelScope.launch(Dispatchers.Default) { refreshInternal() }
        }
        refreshConversationUi()
        taskProfileManager.ensureInitialized()
        val config = configStore.load()
        if (config.isConferenceMode()) {
            configStore.save(config.copy(channelMode = ChannelMode.GROUP_PTT))
        }
    }

    fun listTaskProfiles(): List<TaskProfile> = taskProfileManager.listProfiles()

    fun activeTaskProfile(): TaskProfile? = taskProfileManager.activeProfile()

    fun switchTaskProfile(profileId: String): Result<TaskProfile> {
        val restart = serviceRunning
        return taskProfileManager.applyProfile(profileId, restartService = restart).also { result ->
            if (result.isSuccess) {
                viewModelScope.launch(Dispatchers.Default) { refreshInternal() }
            }
        }
    }

    fun startPolling() {
        pollConsumerCount++
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                refreshInternal()
                delay(1_000L)
            }
        }
    }

    fun stopPolling() {
        if (pollConsumerCount > 0) pollConsumerCount--
        if (pollConsumerCount > 0) return
        pollJob?.cancel()
        pollJob = null
    }

    fun onServiceState(state: String, detail: String) {
        serviceRunning = state == TalkbackForegroundService.STATE_RUNNING
        serviceDetail = detail
        if (serviceRunning) {
            lastSyncedMeetingPreferred = null
        }
        viewModelScope.launch(Dispatchers.Default) { refreshInternal() }
    }

    fun syncServiceState() {
        val appRunning = TalkbackApp.get(appContext).serviceRunning
        val runtimeUp = manager.isRunning()
        serviceRunning = appRunning && runtimeUp
    }

    fun isServiceReady(): Boolean {
        syncServiceState()
        return serviceRunning && manager.getRuntime() != null
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.Default) { refreshInternal() }
    }

    private suspend fun refreshInternal() {
        val refreshStartedAtMs = System.currentTimeMillis()
        syncServiceState()
        var config = configStore.load()
        var activeSession = if (serviceRunning && manager.getRuntime() != null) {
            manager.activeChannelSession(config)
        } else {
            null
        }
        manager.applyMeetingAutoJoinPolicy(config.meetingAutoJoin)
        val conferenceActive = activeSession?.type == SessionType.CONFERENCE
        syncMeetingPreferredToCoordinator(
            config,
            userSelectedTab == UserSelectedTab.MEETING || conferenceActive
        )
        if (serviceRunning && manager.getRuntime() != null && manager.activeUnicastSession() == null) {
            val channelId = config.defaultChannelId
            when (activeSession?.type) {
                SessionType.GROUP -> manager.refreshStaleGroupSession(channelId)
                SessionType.CONFERENCE -> manager.refreshStaleConferenceSession(channelId)
                else -> Unit
            }
            activeSession = manager.activeChannelSession(config)
            val meetingPreferred = userSelectedTab == UserSelectedTab.MEETING || conferenceActive
            if (ChannelWarmupPolicy.shouldWarmup(
                    config,
                    manager,
                    userSelectedTab == UserSelectedTab.PTT,
                    meetingPreferred,
                    manager.activeUnicastSession() != null,
                    activeSession
                )
            ) {
                runCatching { manager.warmupChannel(config) }
            } else if (
                userSelectedTab == UserSelectedTab.PTT &&
                !meetingPreferred &&
                activeSession == null &&
                manager.hasReachableTeammates(config)
            ) {
                runCatching { manager.ensureChannelSession(config) }
            }
        }
        config = configStore.load()
        activeSession = if (serviceRunning && manager.getRuntime() != null) {
            manager.activeChannelSession(config)
        } else {
            null
        }
        activeSession?.sessionId?.let { sessionId ->
            if (manager.consumeFloorPreempted(sessionId)) {
                _toastMessageRes.emit(R.string.ptt_floor_preempted)
            }
            if (manager.consumeAcquireTimedOut(sessionId)) {
                _toastMessageRes.emit(R.string.floor_acquire_timeout)
            }
        }
        val raw = buildState(config)
        if (meetingLeaveInFlight && !raw.conferenceActive) {
            meetingLeaveInFlight = false
        }
        val state = if (meetingLeaveInFlight && raw.conferenceActive) {
            overlayMeetingEnding(raw)
        } else {
            raw
        }
        val endReason = if (wasConferenceActive && !raw.conferenceActive) {
            val reason = conferenceEndReason
            conferenceEndReason = ConferenceEndReason.NONE
            if (reason != ConferenceEndReason.NONE) reason else ConferenceEndReason.REMOTE_ENDED
        } else if (meetingLeaveInFlight) {
            ConferenceEndReason.USER_LEFT
        } else {
            ConferenceEndReason.NONE
        }
        val displayState = if (endReason == ConferenceEndReason.REMOTE_ENDED) {
            returnTabToPttAfterRemoteMeetingEnd(config)
            buildState(config)
        } else {
            state
        }
        if (raw.conferenceActive && !wasConferenceActive && !meetingLeaveInFlight && config.meetingAutoJoin) {
            _openMeetingEvents.emit(MeetingNavigation.MAIN)
        }
        val published = applyMeetingAcceptHold(
            displayState.copy(conferenceEndReason = endReason),
            refreshStartedAtMs
        )
        wasConferenceActive = published.conferenceActive
        _uiState.value = published
    }

    fun isConferenceHost(): Boolean = lastKnownConferenceHost

    suspend fun onPttDown(): PttDownResult {
        val awaitGrant =
            pttMutex.withLock {
                syncServiceState()
                val config = configStore.load()
                val local = config.moduleId.trim().uppercase()
                val initialSessionId =
                    manager.activeChannelSession(config)?.sessionId ?: "ch:${config.defaultChannelId}"
                PttEmitTracer.recordUiTrigger(initialSessionId, local, source = "UI_ON_PTT_DOWN")
                if (!serviceRunning || manager.getRuntime() == null) {
                    PttEmitTracer.recordBlocked(initialSessionId, local, "UI", "SERVICE_STOPPED")
                    return@withLock PttDownImmediate(PttDownResult.ServiceStopped)
                }
                val beforeSession = manager.activeChannelSession(config)
                if (beforeSession?.type == SessionType.CONFERENCE) {
                    PttEmitTracer.recordBlocked(
                        beforeSession?.sessionId ?: initialSessionId,
                        local,
                        "UI",
                        "MEETING_ACTIVE",
                    )
                    return@withLock PttDownImmediate(PttDownResult.MeetingActive)
                }
                manager.clearConferencePttCooldown(config.defaultChannelId)
                manager.prioritizeNextMeshCall()
                manager.refreshStaleGroupSession(config.defaultChannelId)
                runCatching { manager.ensureChannelSession(config) }
                val localKey = localEndpointKey(config)
                val before = manager.activeChannelSession(config) ?: run {
                    PttEmitTracer.recordBlocked(initialSessionId, local, "UI", "NO_TEAMMATES")
                    return@withLock PttDownImmediate(PttDownResult.NoTeammates)
                }
                floorBusySpeaker(before, localKey, config.localPriority)?.let { busy ->
                    PttEmitTracer.recordBlocked(before.sessionId, local, "UI", "FLOOR_BUSY", "speaker=$busy")
                    return@withLock PttDownImmediate(PttDownResult.FloorBusy(busy))
                }

                val sessionId = before.sessionId
                val ready = manager.isChannelMediaReady(config)
                manager.pressPtt(sessionId)
                val after = manager.activeChannelSession(config) ?: run {
                    PttEmitTracer.recordBlocked(sessionId, local, "UI", "SESSION_LOST_AFTER_PRESS")
                    return@withLock PttDownImmediate(PttDownResult.NoTeammates)
                }
                when (after.localPttState) {
                    PttState.IDLE -> {
                        floorBusySpeaker(after, localKey, config.localPriority)?.let { busy ->
                            PttEmitTracer.recordBlocked(
                                sessionId,
                                local,
                                "UI",
                                "FLOOR_BUSY_AFTER_PRESS",
                                "speaker=$busy",
                            )
                            return@withLock PttDownImmediate(PttDownResult.FloorBusy(busy))
                        }
                        armedPttSessionId = sessionId
                        refreshInternal()
                        PttDownImmediate(if (ready) PttDownResult.Ok else PttDownResult.Connecting)
                    }
                    PttState.REQUEST_FLOOR -> {
                        armedPttSessionId = sessionId
                        PttDownAwait(
                            interactionGen = pttInteractionGeneration,
                            sessionId = sessionId,
                            config = config,
                            localKey = localKey,
                            mediaReady = ready,
                        )
                    }
                    else -> {
                        armedPttSessionId = sessionId
                        refreshInternal()
                        PttDownImmediate(if (ready) PttDownResult.Ok else PttDownResult.Connecting)
                    }
                }
            }
        return when (awaitGrant) {
            is PttDownImmediate -> awaitGrant.result
            is PttDownAwait -> {
                val decision = awaitFloorDecision(awaitGrant.config, awaitGrant.localKey)
                pttMutex.withLock {
                    if (awaitGrant.interactionGen != pttInteractionGeneration) {
                        return PttDownResult.Ok
                    }
                    when (decision) {
                        is FloorDecision.Denied -> {
                            armedPttSessionId = null
                            PttDownResult.FloorBusy(formatEndpointLabel(decision.ownerKey))
                        }
                        FloorDecision.Granted,
                        FloorDecision.Timeout,
                        FloorDecision.Lost,
                        -> {
                            armedPttSessionId = awaitGrant.sessionId
                            refreshInternal()
                            if (awaitGrant.mediaReady) PttDownResult.Ok else PttDownResult.Connecting
                        }
                    }
                }
            }
        }
    }

    suspend fun onPttUp() = pttMutex.withLock {
        pttInteractionGeneration++
        val config = configStore.load()
        if (config.isConferenceMode()) {
            return@withLock
        }
        val sessionId = armedPttSessionId ?: manager.activeChannelSession(config)?.sessionId
        armedPttSessionId = null
        if (sessionId != null) {
            manager.releasePtt(sessionId)
        }
        refreshInternal()
    }

    suspend fun toggleMeetingMute(): PttDownResult = pttMutex.withLock {
        toggleConferenceMute()
    }

    private suspend fun toggleConferenceMute(): PttDownResult {
        val config = configStore.load()
        val session = manager.activeChannelSession(config) ?: return PttDownResult.NoPeers
        if (session.type != SessionType.CONFERENCE) return PttDownResult.NoPeers
        val nextMuted = !session.muted
        manager.setCallMuted(session.sessionId, nextMuted, "toggleMeetingMute")
        refreshInternal()
        return if (manager.isChannelMediaReady(config)) PttDownResult.Ok else PttDownResult.Connecting
    }

    fun resetTalkTabToPtt() {
        if (userSelectedTab == UserSelectedTab.PTT) return
        userSelectedTab = UserSelectedTab.PTT
        viewModelScope.launch(Dispatchers.Default) { refreshInternal() }
    }

    private fun returnTabToPttAfterRemoteMeetingEnd(config: AppConfig) {
        if (userSelectedTab == UserSelectedTab.PTT) return
        userSelectedTab = UserSelectedTab.PTT
        lastSyncedMeetingPreferred = false
        manager.setMeetingPreferred(false, config.defaultChannelId)
    }

    fun selectPttMode() {
        viewModelScope.launch(Dispatchers.Default) {
            if (userSelectedTab == UserSelectedTab.PTT) {
                refreshInternal()
                return@launch
            }
            val config = configStore.load()
            val active = manager.activeChannelSession(config)
            userSelectedTab = UserSelectedTab.PTT
            lastSyncedMeetingPreferred = false
            manager.setMeetingPreferred(false, config.defaultChannelId)
            if (active?.type == SessionType.CONFERENCE) {
                _toastMessageRes.emit(R.string.meeting_ptt_tab_blocked)
                refreshInternal()
                return@launch
            }
            manager.refreshStaleGroupSession(config.defaultChannelId)
            refreshInternal()
        }
    }

    fun selectMeetingMode() {
        viewModelScope.launch(Dispatchers.Default) {
            val config = configStore.load()
            userSelectedTab = UserSelectedTab.MEETING
            lastSyncedMeetingPreferred = true
            manager.setMeetingPreferred(true, config.defaultChannelId)
            refreshInternal()
            val active = manager.activeChannelSession(config)
            if (active?.type == SessionType.CONFERENCE ||
                manager.pendingConferenceInvite(config.defaultChannelId) != null
            ) {
                _openMeetingEvents.emit(MeetingNavigation.MAIN)
            }
        }
    }

    fun requestMeetingScreen(target: MeetingNavigation = MeetingNavigation.MAIN) {
        val config = configStore.load()
        val conferenceSessionActive =
            manager.activeChannelSession(config)?.type == SessionType.CONFERENCE
        ChannelObservabilityLog.meetingNavigationTrace(
            target = target.name,
            channelId = config.defaultChannelId,
            conferenceSessionActive = conferenceSessionActive,
            localModuleId = config.moduleId.trim().uppercase()
        )
        viewModelScope.launch {
            _openMeetingEvents.emit(target)
        }
    }

    private fun traceJoinMeetingIntent(
        config: AppConfig,
        intent: JoinMeetingIntent,
        conferenceSessionActive: Boolean
    ) {
        ChannelObservabilityLog.admissionIntentReceived(
            intent = intent.traceName,
            channelId = config.defaultChannelId,
            conferenceSessionActive = conferenceSessionActive,
            localModuleId = config.moduleId.trim().uppercase()
        )
        ChannelObservabilityLog.joinMeetingTrace(
            intent = intent.traceName,
            channelId = config.defaultChannelId,
            talkTabMode = userSelectedTab.name,
            meetingPreferred = lastSyncedMeetingPreferred,
            coordinatorChannelMode = manager.getRuntime()?.channelMode(config.defaultChannelId)?.name,
            configChannelMode = config.channelMode.name,
            conferenceSessionActive = conferenceSessionActive,
            phase = "intent",
            localModuleId = config.moduleId.trim().uppercase(),
            authorityModuleId = manager.conferenceAuthorityModuleId(config),
            shouldLocalInitiateConference = manager.shouldLocalInitiateConference(config)
        )
    }

    private fun traceJoinMeetingOutcome(
        config: AppConfig,
        intent: JoinMeetingIntent,
        chosenPath: String,
        pathReason: String,
        conferenceSessionActive: Boolean = manager.activeChannelSession(config)?.type == SessionType.CONFERENCE
    ) {
        ChannelObservabilityLog.joinMeetingTrace(
            intent = intent.traceName,
            channelId = config.defaultChannelId,
            talkTabMode = userSelectedTab.name,
            meetingPreferred = lastSyncedMeetingPreferred,
            coordinatorChannelMode = manager.getRuntime()?.channelMode(config.defaultChannelId)?.name,
            configChannelMode = config.channelMode.name,
            conferenceSessionActive = conferenceSessionActive,
            phase = "outcome",
            localModuleId = config.moduleId.trim().uppercase(),
            authorityModuleId = manager.conferenceAuthorityModuleId(config),
            shouldLocalInitiateConference = manager.shouldLocalInitiateConference(config),
            chosenPath = chosenPath,
            pathReason = pathReason
        )
    }

    suspend fun joinMeeting(intent: JoinMeetingIntent): PttDownResult = pttMutex.withLock {
        syncServiceState()
        val config = configStore.load()
        val activeBefore = manager.activeChannelSession(config)
        traceJoinMeetingIntent(config, intent, activeBefore?.type == SessionType.CONFERENCE)
        if (!serviceRunning || manager.getRuntime() == null) {
            traceJoinMeetingOutcome(config, intent, "WAIT", "SERVICE_STOPPED", conferenceSessionActive = false)
            return PttDownResult.ServiceStopped
        }
        val meetingConfig = meetingSessionConfig(config)
        lastSyncedMeetingPreferred = true
        manager.setMeetingPreferred(true, meetingConfig.defaultChannelId)
        manager.prioritizeNextMeshCall()
        var existing = manager.activeChannelSession(config)
        if (existing != null && existing.type != SessionType.CONFERENCE) {
            manager.leaveChannelSession(
                config,
                reason = "SWITCH_TO_CONFERENCE",
                caller = "TalkViewModel.joinMeeting"
            )
            existing = manager.activeChannelSession(config)
        }
        if (existing?.type == SessionType.CONFERENCE) {
            if (manager.isChannelMediaReady(config)) {
                refreshInternal()
                TalkbackLog.i(
                    "joinMeeting: reuse conference ready=true visible=${existing.visibleParticipantCount}"
                )
                traceJoinMeetingOutcome(config, intent, "REUSE_EXISTING", "CONFERENCE_ALREADY_READY")
                return PttDownResult.Ok
            }
            TalkbackLog.i(
                "joinMeeting: conference connecting visible=${existing.visibleParticipantCount}, waiting for mesh"
            )
            val resumePath = when {
                manager.pendingConferenceInvite(meetingConfig.defaultChannelId) != null -> {
                    if (!acceptPendingOrRejoinConference(meetingConfig)) {
                        traceJoinMeetingOutcome(config, intent, "ACCEPT_PENDING", "ACCEPT_FAILED")
                        return PttDownResult.NoPeers
                    }
                    "ACCEPT_PENDING"
                }
                manager.hasRejoinableConference(meetingConfig) -> {
                    manager.requestConferenceRejoin(meetingConfig)
                    "REJOIN"
                }
                manager.isConferenceReconnectFailed(meetingConfig) -> {
                    manager.requestConferenceRejoin(meetingConfig)
                    "REJOIN"
                }
                manager.shouldLocalInitiateConference(meetingConfig) -> {
                    manager.ensureChannelSession(meetingConfig)
                    "CREATE"
                }
                else -> {
                    manager.requestConferenceRejoin(meetingConfig)
                    "REJOIN"
                }
            }
            refreshInternal()
            val ready = manager.isChannelMediaReady(configStore.load())
            val visible = manager.activeChannelSession(configStore.load())?.visibleParticipantCount ?: 0
            TalkbackLog.i("joinMeeting: resume conference ready=$ready visible=$visible")
            traceJoinMeetingOutcome(
                config,
                intent,
                resumePath,
                if (ready) "RESUME_READY" else "RESUME_CONNECTING"
            )
            return if (ready || manager.isConferenceHost(configStore.load())) {
                PttDownResult.Ok
            } else {
                PttDownResult.Connecting
            }
        }
        val newPath = when {
            manager.pendingConferenceInvite(meetingConfig.defaultChannelId) != null -> {
                if (!acceptPendingOrRejoinConference(meetingConfig)) {
                    traceJoinMeetingOutcome(config, intent, "ACCEPT_PENDING", "ACCEPT_FAILED")
                    return PttDownResult.NoPeers
                }
                "ACCEPT_PENDING"
            }
            manager.hasRejoinableConference(meetingConfig) -> {
                TalkbackLog.i("joinMeeting: silent rejoin into prior host conference")
                manager.requestConferenceRejoin(meetingConfig)
                "REJOIN"
            }
            manager.shouldLocalInitiateConference(meetingConfig) -> {
                manager.ensureChannelSession(meetingConfig)
                "CREATE"
            }
            else -> {
                manager.requestConferenceRejoin(meetingConfig)
                "REJOIN"
            }
        }
        refreshInternal()
        val joined = manager.activeChannelSession(configStore.load())
        if (joined?.type != SessionType.CONFERENCE) {
            if (manager.isConferenceRejoinInProgress(meetingConfig)) {
                TalkbackLog.i("joinMeeting: rejoin in progress, waiting for host pull-in")
                traceJoinMeetingOutcome(config, intent, "WAIT", "REJOIN_IN_PROGRESS")
                return PttDownResult.Connecting
            }
            traceJoinMeetingOutcome(config, intent, newPath, "NO_CONFERENCE_SESSION")
            return PttDownResult.NoPeers
        }
        val ready = manager.isChannelMediaReady(configStore.load())
        val joinedRemotes = joined.visibleParticipantCount
        TalkbackLog.i("joinMeeting: new conference ready=$ready visible=$joinedRemotes")
        traceJoinMeetingOutcome(
            config,
            intent,
            newPath,
            if (ready) "NEW_CONFERENCE_READY" else "NEW_CONFERENCE_CONNECTING"
        )
        return if (ready || manager.isConferenceHost(configStore.load())) {
            PttDownResult.Ok
        } else {
            PttDownResult.Connecting
        }
    }

    fun leaveMeeting() {
        beginLocalMeetingLeave("USER_LEAVE_MEETING")
        viewModelScope.launch(Dispatchers.Default) {
            completeMeetingLeave(
                reason = "USER_LEAVE_MEETING",
                caller = "TalkViewModel.leaveMeeting"
            )
        }
    }

    fun cancelMeetingJoin() {
        val sessionId = _uiState.value.meeting.sessionId ?: lastKnownConferenceSessionId
        meetingAcceptHoldSessionId = null
        conferenceEndReason = ConferenceEndReason.USER_LEFT
        TalkbackLog.i("MEETING_JOIN_CANCEL_UI_ACCEPTED session=${sessionId ?: "none"}")
        _uiState.value = overlayMeetingEnding(_uiState.value).copy(
            conferenceRejoinInProgress = false
        )
        viewModelScope.launch(Dispatchers.Default) {
            val config = configStore.load()
            manager.cancelConferenceJoin(
                config = config,
                sessionId = sessionId,
                reason = "USER_CANCEL_JOIN",
                caller = "TalkViewModel.cancelMeetingJoin"
            )
            manager.clearConferencePttCooldown(config.defaultChannelId)
            lastSyncedMeetingPreferred = false
            manager.setMeetingPreferred(false, config.defaultChannelId)
            manager.prioritizeNextMeshCall()
            runCatching { manager.ensureChannelSession(config) }
            refreshInternal()
        }
    }

    fun acceptIncomingMeeting() {
        viewModelScope.launch(Dispatchers.Default) {
            val config = configStore.load()
            val meetingConfig = meetingSessionConfig(config)
            val acceptedSessionId =
                manager.pendingConferenceInvite(meetingConfig.defaultChannelId)?.sessionId
            acceptedSessionId?.let { sessionId ->
                MeetingInviteUiObservability.log(sessionId, "ACCEPT_DISPATCHED")
            }
            userSelectedTab = UserSelectedTab.MEETING
            lastSyncedMeetingPreferred = true
            manager.setMeetingPreferred(true, meetingConfig.defaultChannelId)
            if (!acceptPendingOrRejoinConference(meetingConfig)) {
                _toastMessageRes.emit(R.string.meeting_invite_accept_failed)
                return@launch
            }
            val holdId = acceptedSessionId.orEmpty().ifBlank { "accepted" }
            meetingAcceptHoldSessionId = holdId
            meetingAcceptCommittedAtMs = System.currentTimeMillis()
            _uiState.value = projectMeetingAcceptOpened(_uiState.value, acceptedSessionId)
            if (!acceptedSessionId.isNullOrBlank()) {
                MeetingInviteUiObservability.log(acceptedSessionId, "MEETING_OPEN_REQUESTED")
            }
            _openMeetingEvents.emit(MeetingNavigation.MAIN)
            refreshInternal()
        }
    }

    fun rejectIncomingMeeting() {
        viewModelScope.launch(Dispatchers.Default) {
            manager.rejectPendingConferenceInvite(configStore.load().defaultChannelId)
            refreshInternal()
        }
    }

    fun meetingSessionId(): String? = _uiState.value.meeting.sessionId

    /** WebRTC audio level 0..1 for the current meeting center speaker. */
    fun meetingSpeakerAudioLevel(): Float {
        val state = _uiState.value
        if (!state.conferenceActive ||
            state.meeting.runtimePhase != ConferenceRuntimePhase.ACTIVE ||
            state.conferenceMuted
        ) {
            return 0f
        }
        val speaker = state.endpoints.firstOrNull { it.status == EndpointStatus.SPEAKING } ?: return 0f
        return manager.meetingSpeakerAudioLevel(configStore.load(), speaker.key)
    }

    /** WebRTC audio levels for active unicast: remote inbound, local outbound (0..1). */
    fun unicastCallAudioLevels(): Pair<Float, Float> {
        val call = _uiState.value.call
        val sessionId = call.sessionId ?: return 0f to 0f
        if (call.phase != UnicastCallPhase.CONNECTED) return 0f to 0f
        return manager.unicastCallAudioLevels(sessionId)
    }

    fun endMeetingForAll() {
        beginLocalMeetingLeave("HOST_END_FOR_ALL")
        viewModelScope.launch(Dispatchers.Default) {
            completeMeetingLeave(
                reason = "HOST_END_FOR_ALL",
                caller = "TalkViewModel.endMeetingForAll"
            )
        }
    }

    private fun beginLocalMeetingLeave(reason: String) {
        val sessionId = _uiState.value.meeting.sessionId ?: lastKnownConferenceSessionId
        if (sessionId != null) {
            lastKnownConferenceSessionId = sessionId
        }
        conferenceEndReason = ConferenceEndReason.USER_LEFT
        meetingLeaveInFlight = true
        TalkbackLog.i("MEETING_LEAVE_UI_ACCEPTED session=${sessionId ?: "none"} reason=$reason")
        _uiState.value = overlayMeetingEnding(_uiState.value)
    }

    private suspend fun completeMeetingLeave(reason: String, caller: String) {
        val config = configStore.load()
        manager.leaveChannelSession(
            config,
            reason = reason,
            caller = caller,
            sessionId = lastKnownConferenceSessionId,
            conference = true
        )
        manager.clearConferencePttCooldown(config.defaultChannelId)
        lastSyncedMeetingPreferred = false
        manager.setMeetingPreferred(false, config.defaultChannelId)
        manager.prioritizeNextMeshCall()
        runCatching { manager.ensureChannelSession(config) }
        refreshInternal()
    }

    private fun applyMeetingAcceptHold(state: TalkUiState, refreshStartedAtMs: Long): TalkUiState {
        val holdId = meetingAcceptHoldSessionId ?: return state
        if (state.conferenceActive) {
            meetingAcceptHoldSessionId = null
            return state.copy(incomingMeetingInvite = null)
        }
        if (refreshStartedAtMs >= meetingAcceptCommittedAtMs) {
            meetingAcceptHoldSessionId = null
            return state
        }
        return projectMeetingAcceptOpened(state, holdId.takeUnless { it == "accepted" })
    }

    private fun projectMeetingAcceptOpened(current: TalkUiState, sessionId: String?): TalkUiState {
        val display = ConferenceDisplayStateResolver.resolve(
            lifecycle = ConferenceLifecycleFacts(
                conferenceActive = true,
                conferenceMode = true,
                sessionActive = true,
                runtimePhase = current.meeting.runtimePhase
            ),
            connectivity = ConferenceConnectivityFacts(
                channelReady = false,
                channelConnecting = true,
                awaitingRejoin = false
            ),
            membership = ConferenceMembershipFacts(),
            muted = current.conferenceMuted
        )
        return current.copy(
            conferenceMode = true,
            conferenceActive = true,
            incomingMeetingInvite = null,
            rejoinableMeeting = null,
            channelReady = false,
            channelConnecting = true,
            userSelectedTab = UserSelectedTab.MEETING,
            conferenceDisplay = display,
            meeting = current.meeting.copy(
                sessionId = sessionId?.takeIf { it.isNotBlank() } ?: current.meeting.sessionId
            )
        )
    }

    private fun overlayMeetingEnding(current: TalkUiState): TalkUiState {
        val endingDisplay = ConferenceDisplayStateResolver.resolve(
            lifecycle = ConferenceLifecycleFacts(
                conferenceActive = false,
                conferenceMode = current.conferenceMode,
                sessionActive = false,
                runtimePhase = null
            ),
            connectivity = ConferenceConnectivityFacts(channelReady = false)
        )
        return current.copy(
            conferenceActive = false,
            sessionActive = false,
            conferenceEndReason = ConferenceEndReason.USER_LEFT,
            conferenceReconnecting = false,
            conferenceReconnectFailed = false,
            conferenceDisplay = endingDisplay,
            meeting = current.meeting.copy(sessionId = lastKnownConferenceSessionId)
        )
    }

    fun inviteMeetingMembers(moduleIds: List<String>): Result<Int> {
        val config = configStore.load()
        val result = manager.invitePeersToMeeting(config, moduleIds)
        if (result.isSuccess) {
            viewModelScope.launch(Dispatchers.Default) { refreshInternal() }
        }
        return result
    }

    fun inviteCandidates(): List<EndpointUiItem> {
        val state = _uiState.value
        val memberModules = state.meeting.memberKeys
            .map { key ->
                val dash = key.indexOf('-')
                if (dash <= 0) key.uppercase() else key.substring(0, dash).uppercase()
            }
            .toSet()
        return state.endpoints.filter { item ->
            if (item.isLocal) return@filter false
            val dash = item.key.indexOf('-')
            val module = if (dash <= 0) item.key.uppercase() else item.key.substring(0, dash).uppercase()
            item.status != EndpointStatus.OFFLINE && module !in memberModules
        }
    }

    fun setMeetingLocked(locked: Boolean) {
        val config = configStore.load()
        configStore.save(config.copy(meetingLocked = locked))
        refresh()
    }

    fun setMeetingAutoGain(enabled: Boolean) {
        val config = configStore.load()
        configStore.save(config.copy(meetingAutoGain = enabled))
        refresh()
    }

    fun setMeetingNoiseSuppression(enabled: Boolean) {
        val config = configStore.load()
        configStore.save(config.copy(meetingNoiseSuppression = enabled))
        refresh()
    }

    fun buildMeetingLink(): String {
        val config = configStore.load()
        val sessionId = meetingSessionId() ?: "pending"
        return "voxa://meeting/${config.defaultChannelId}/$sessionId"
    }

    fun initiateGroupCall(): String? {
        val config = configStore.load()
        return runCatching { manager.prepareChannelSession(config) }.getOrNull()
    }

    fun pressPtt(sessionId: String) {
        manager.pressPtt(sessionId)
    }

    fun releasePtt(sessionId: String) {
        manager.releasePtt(sessionId)
    }

    fun currentSessionId(): String? {
        val config = configStore.load()
        return manager.activeChannelSession(config)?.sessionId
    }

    fun toggleLivePublish() {
        val sessionId = currentSessionId() ?: initiateGroupCall() ?: return
        if (manager.liveVideoUiState().localPublishing) {
            manager.liveVideoStop(sessionId)
            _liveRemoteTrack.value = null
        } else if (!manager.liveVideoPublish(sessionId)) {
            viewModelScope.launch { _toastMessageRes.emit(R.string.live_busy) }
        }
        refresh()
    }

    fun watchLive() {
        val sessionId = currentSessionId() ?: return
        if (!manager.liveVideoWatch(sessionId)) {
            viewModelScope.launch { _toastMessageRes.emit(R.string.live_watch_failed) }
        }
        refresh()
    }

    fun issueChannelTask(title: String, body: String, deadlineMinutes: Int = 5): String? {
        val config = configStore.load()
        if (!isServiceReady()) return "SERVICE_STOPPED"
        val deadline = System.currentTimeMillis() + deadlineMinutes * 60_000L
        val result = manager.issueChannelTask(config, title, body, deadline)
        result.onSuccess { snap ->
            _selectedChannelTaskId.value = snap.taskId
            refresh()
        }
        return result.exceptionOrNull()?.message
    }

    fun ackChannelTask(taskId: String) {
        val config = configStore.load()
        manager.ackChannelTask(config, taskId)
        refresh()
    }

    fun closeChannelTask(taskId: String) {
        val config = configStore.load()
        manager.closeChannelTask(config, taskId)
        refresh()
    }

    fun selectChannelTask(taskId: String?) {
        _selectedChannelTaskId.value = taskId
    }

    fun localModuleId(): String = configStore.load().moduleId.trim().uppercase()

    private fun channelTaskBanner(config: AppConfig): ChannelTaskBannerUi {
        runCatching { manager.retryOpenChannelTasks(config) }
        val list = manager.listChannelTasks(config)
        _channelTasks.value = list
        val local = config.moduleId.trim().uppercase()
        val needs = list.firstOrNull { it.needsLocalAck }
        val open = needs ?: list.firstOrNull {
            it.phase == com.talkback.core.model.ChannelTaskPhase.OPEN
        }
        if (_selectedChannelTaskId.value == null) {
            _selectedChannelTaskId.value = open?.taskId ?: list.firstOrNull()?.taskId
        }
        val openCount = list.count {
            it.phase == com.talkback.core.model.ChannelTaskPhase.OPEN
        }
        val pendingAckCount = list.count { it.needsLocalAck }
        return ChannelTaskBannerUi(
            visible = open != null,
            taskId = open?.taskId,
            title = open?.title.orEmpty(),
            needsAck = open?.needsLocalAck == true,
            collecting = open != null && open.issuerModuleId == local &&
                open.phase == com.talkback.core.model.ChannelTaskPhase.OPEN,
            ackedCount = open?.ackedCount ?: 0,
            targetCount = open?.targetCount ?: 0,
            tileBadge = list.any { it.needsLocalAck },
            openTaskCount = openCount,
            pendingAckCount = pendingAckCount,
            totalTaskCount = list.size,
        )
    }

    fun unwatchLive() {
        currentSessionId()?.let { manager.liveVideoUnwatch(it) }
        _liveRemoteTrack.value = null
        refresh()
    }

    fun attachLocalLivePreview(sink: org.webrtc.VideoSink) {
        manager.attachLocalLivePreview(sink)
    }

    fun detachLocalLivePreview(sink: org.webrtc.VideoSink) {
        manager.detachLocalLivePreview(sink)
    }

    fun preparePttSession(): String? = initiateGroupCall()

    fun precheckPrivateCall(remoteKey: String): String? {
        syncServiceState()
        if (!isServiceReady()) {
            return "SERVICE_STOPPED"
        }
        val item = _uiState.value.endpoints.find { it.key == remoteKey }
        if (item == null || item.status == EndpointStatus.OFFLINE) {
            return "OFFLINE"
        }
        return null
    }

    fun placeCall(remoteKey: String): String? {
        val config = configStore.load()
        if (!isServiceReady()) {
            return "SERVICE_STOPPED"
        }
        val remote = endpointAddressFromKey(config, remoteKey) ?: return "INVALID_PEER"
        val result = manager.placeCall(config, remote)
        if (result.isSuccess) {
            viewModelScope.launch(Dispatchers.Default) { refreshInternal() }
            return null
        }
        val message = result.exceptionOrNull()?.message.orEmpty()
        return when {
            message.contains("BUSY_ACTIVE_SESSION", ignoreCase = true) ||
                message.contains("BUSY", ignoreCase = true) ||
                message.contains("session limit", ignoreCase = true) -> "BUSY"
            message.contains("not discovered", ignoreCase = true) -> "UNREACHABLE"
            else -> "FAILED"
        }
    }

    /**
     * Send Endpoint Text to [remoteKey]. Returns null on success (including silent rate-limit drop);
     * otherwise a UI error code: SERVICE_STOPPED, UNREACHABLE, TEXT_TOO_LONG, SEND_FAILED, FAILED.
     */
    fun sendEndpointText(remoteKey: String, text: String): String? {
        val config = configStore.load()
        if (!isServiceReady()) {
            return "SERVICE_STOPPED"
        }
        val remote = endpointAddressFromKey(config, remoteKey) ?: return "INVALID_PEER"
        val error = EndpointTextSendErrorMapper.map(manager.sendEndpointText(config, remote, text))
        if (error == null) {
            conversationStore.append(
                EndpointTextRecord(
                    endpointKey = remoteKey,
                    text = text,
                    timestampMs = System.currentTimeMillis(),
                    direction = EndpointTextDirection.OUTBOUND
                )
            )
            refreshConversationUi()
        }
        return error
    }

    fun sendChannelText(text: String): String? {
        val config = configStore.load()
        if (!isServiceReady()) {
            return "SERVICE_STOPPED"
        }
        val channelId = config.defaultChannelId
        val error = EndpointTextSendErrorMapper.map(
            manager.sendChannelText(config, channelId, text)
        )
        if (error == null) {
            val localKey = "${config.moduleId.trim().uppercase()}-${config.endpointId.trim().uppercase()}"
            channelConversationStore.append(
                ChannelTextRecord(
                    channelId = channelId,
                    text = text,
                    timestampMs = System.currentTimeMillis(),
                    direction = EndpointTextDirection.OUTBOUND,
                    senderKey = localKey,
                    senderLabel = localizedContext.getString(R.string.conversation_sender_you)
                )
            )
            refreshConversationUi()
        }
        return error
    }

    fun sendEndpointAttachment(
        remoteKey: String,
        bytes: ByteArray,
        kind: AttachmentKind,
        mimeType: String,
        fileName: String,
        caption: String?
    ): String? {
        val config = configStore.load()
        if (!isServiceReady()) return "SERVICE_STOPPED"
        val remote = endpointAddressFromKey(config, remoteKey) ?: return "INVALID_PEER"
        val attachmentId = MessageAttachmentStorage.newAttachmentId()
        val sha256 = AttachmentChunker.sha256Hex(bytes)
        val error = EndpointTextSendErrorMapper.map(
            manager.sendEndpointAttachment(
                config,
                remote,
                bytes,
                kind,
                mimeType,
                fileName,
                caption
            )
        )
        if (error == null) {
            val localFile = attachmentStorage.commitVerified(
                attachmentId,
                fileName,
                bytes,
                sha256
            ) ?: return "FAILED"
            conversationStore.append(
                EndpointTextRecord(
                    endpointKey = remoteKey,
                    text = caption.orEmpty(),
                    timestampMs = System.currentTimeMillis(),
                    direction = EndpointTextDirection.OUTBOUND,
                    attachment = MessageAttachmentInfo(
                        kind = kind,
                        mimeType = mimeType,
                        fileName = fileName,
                        localPath = localFile.absolutePath,
                        sizeBytes = localFile.length()
                    )
                )
            )
            refreshConversationUi()
        }
        return error
    }

    /**
     * Starts a bulk send on a background thread. Returns a quick UI error code, or null if accepted.
     * Progress appears in [bulkOutbox] until success (persisted message) or failure.
     */
    fun enqueueEndpointBulkAttachment(
        remoteKey: String,
        uri: Uri,
        kind: AttachmentKind,
        mimeType: String,
        fileName: String,
        sizeBytes: Long,
        caption: String?,
    ): String? {
        syncServiceState()
        if (!isServiceReady()) return "SERVICE_STOPPED"
        val config = configStore.load()
        val remote = endpointAddressFromKey(config, remoteKey) ?: return "INVALID_PEER"
        val localId = UUID.randomUUID().toString()
        val workTemp = File(appContext.cacheDir, "bulk_tx_$localId.part")
        val outbox = BulkOutboxItem(
            localId = localId,
            endpointKey = remoteKey,
            kind = kind,
            mimeType = mimeType,
            fileName = fileName,
            localPath = workTemp.absolutePath,
            sizeBytes = sizeBytes,
            caption = caption,
            timestampMs = System.currentTimeMillis(),
            progressPercent = 0,
            stage = AttachmentTransferStage.PREPARING,
        )
        upsertOutbox(outbox)
        viewModelScope.launch(Dispatchers.IO) {
            val sha256 = StreamingFileHasher.sha256Hex(appContext, uri)
            if (sha256 == null) {
                markOutboxFailed(localId)
                return@launch
            }
            val copied = runCatching {
                StreamingFileHasher.copyToTempFile(appContext, uri, workTemp)
            }.getOrElse {
                workTemp.delete()
                markOutboxFailed(localId)
                return@launch
            }
            if (copied != sizeBytes) {
                workTemp.delete()
                markOutboxFailed(localId)
                return@launch
            }
            upsertOutbox(
                outbox.copy(
                    progressPercent = 0,
                    localPath = workTemp.absolutePath,
                    stage = AttachmentTransferStage.WAITING_PEER,
                ),
            )
            var lastUiPct = -1
            val result = manager.sendEndpointBulkAttachment(
                config,
                remote,
                workTemp,
                sizeBytes,
                sha256,
                kind,
                mimeType,
                fileName,
                caption,
            ) { sent, total ->
                val pct = if (total <= 0L) 100 else ((sent * 100L) / total).toInt().coerceIn(0, 99)
                val stage = if (sent <= 0L) {
                    AttachmentTransferStage.WAITING_PEER
                } else {
                    AttachmentTransferStage.SENDING
                }
                if (stage == AttachmentTransferStage.WAITING_PEER ||
                    pct >= 99 ||
                    pct - lastUiPct >= 5
                ) {
                    lastUiPct = pct
                    upsertOutboxProgress(localId, pct, stage)
                }
            }
            val error = EndpointTextSendErrorMapper.map(result)
            if (error != null) {
                markOutboxFailed(localId)
                return@launch
            }
            val attachmentId = MessageAttachmentStorage.newAttachmentId()
            val localFile = attachmentStorage.commitVerifiedFile(
                attachmentId,
                fileName,
                workTemp,
                sha256,
            )
            if (localFile == null) {
                markOutboxFailed(localId)
                return@launch
            }
            conversationStore.append(
                EndpointTextRecord(
                    endpointKey = remoteKey,
                    text = caption.orEmpty(),
                    timestampMs = System.currentTimeMillis(),
                    direction = EndpointTextDirection.OUTBOUND,
                    attachment = MessageAttachmentInfo(
                        kind = kind,
                        mimeType = mimeType,
                        fileName = fileName,
                        localPath = localFile.absolutePath,
                        sizeBytes = localFile.length(),
                    ),
                ),
            )
            removeOutbox(localId)
            withContext(Dispatchers.Main.immediate) { refreshConversationUi() }
        }
        return null
    }

    fun bulkOutboxFor(endpointKey: String): List<BulkOutboxItem> =
        _bulkOutbox.value.filter { it.endpointKey == endpointKey }

    private fun upsertOutbox(item: BulkOutboxItem) {
        _bulkOutbox.update { list ->
            val without = list.filterNot { it.localId == item.localId }
            without + item
        }
        refreshConversationUi()
    }

    private fun upsertOutboxProgress(
        localId: String,
        percent: Int,
        stage: AttachmentTransferStage = AttachmentTransferStage.SENDING,
    ) {
        _bulkOutbox.update { list ->
            list.map {
                if (it.localId == localId && !it.failed) {
                    it.copy(progressPercent = percent, stage = stage)
                } else {
                    it
                }
            }
        }
        refreshConversationUi()
    }

    private fun markOutboxFailed(localId: String) {
        _bulkOutbox.update { list ->
            list.map {
                if (it.localId == localId) it.copy(failed = true, progressPercent = 0) else it
            }
        }
        refreshConversationUi()
    }

    private fun removeOutbox(localId: String) {
        _bulkOutbox.update { list -> list.filterNot { it.localId == localId } }
    }

    fun sendChannelAttachment(
        bytes: ByteArray,
        kind: AttachmentKind,
        mimeType: String,
        fileName: String,
        caption: String?
    ): String? {
        val config = configStore.load()
        if (!isServiceReady()) return "SERVICE_STOPPED"
        val channelId = config.defaultChannelId
        val attachmentId = MessageAttachmentStorage.newAttachmentId()
        val sha256 = AttachmentChunker.sha256Hex(bytes)
        val error = EndpointTextSendErrorMapper.map(
            manager.sendChannelAttachment(
                config,
                channelId,
                bytes,
                kind,
                mimeType,
                fileName,
                caption
            )
        )
        if (error == null) {
            val localFile = attachmentStorage.commitVerified(
                attachmentId,
                fileName,
                bytes,
                sha256
            ) ?: return "FAILED"
            val localKey =
                "${config.moduleId.trim().uppercase()}-${config.endpointId.trim().uppercase()}"
            channelConversationStore.append(
                ChannelTextRecord(
                    channelId = channelId,
                    text = caption.orEmpty(),
                    timestampMs = System.currentTimeMillis(),
                    direction = EndpointTextDirection.OUTBOUND,
                    senderKey = localKey,
                    senderLabel = localizedContext.getString(R.string.conversation_sender_you),
                    attachment = MessageAttachmentInfo(
                        kind = kind,
                        mimeType = mimeType,
                        fileName = fileName,
                        localPath = localFile.absolutePath,
                        sizeBytes = localFile.length()
                    )
                )
            )
            refreshConversationUi()
        }
        return error
    }

    fun conversationSummaries(): List<ConversationSummary> = conversationStore.summaries()

    fun conversationMessages(endpointKey: String): List<EndpointTextRecord> =
        conversationStore.recent(endpointKey)

    fun channelMessages(channelId: String = configStore.load().defaultChannelId): List<ChannelTextRecord> =
        channelConversationStore.recent(channelId)

    fun setOpenConversation(endpointKey: String?) {
        conversationStore.setOpenConversation(endpointKey)
        if (endpointKey != null) {
            channelConversationStore.setOpenChannel(null)
        }
        refreshConversationUi()
    }

    fun setOpenChannelConversation(channelId: String?) {
        channelConversationStore.setOpenChannel(channelId)
        if (channelId != null) {
            conversationStore.setOpenConversation(null)
        }
        refreshConversationUi()
    }

    fun isConversationOpenFor(endpointKey: String): Boolean =
        conversationStore.openConversationKey() == endpointKey

    fun isChannelConversationOpen(channelId: String = configStore.load().defaultChannelId): Boolean =
        channelConversationStore.isOpen(channelId)

    fun channelMemberStats(): Pair<Int, Int> {
        val online = _uiState.value.endpoints.count { it.status != EndpointStatus.OFFLINE }
        val total = _uiState.value.endpoints.size.coerceAtLeast(online)
        return total to online
    }

    fun bindInboundToastHandler(
        handler: ((EndpointTextInboundNotifier.ForegroundBatch) -> Unit)?
    ) {
        inboundNotifier.foregroundToastHandler = handler
    }

    fun clearInboundNotification() {
        inboundNotifier.clearNotification()
    }

    fun endpointLabelForKey(key: String): String {
        val youSuffix = localizedContext.getString(R.string.you_suffix)
        val fromState = _uiState.value.endpoints.find { it.key == key }?.displayLabel
        if (!fromState.isNullOrBlank() && !fromState.endsWith(youSuffix)) {
            return fromState
        }
        return formatEndpointLabel(key)
    }

    private fun refreshConversationUi() {
        val config = configStore.load()
        _conversationUi.value = ConversationListUiState(
            summaries = conversationStore.summaries(),
            totalUnread = conversationStore.totalUnread() + channelConversationStore.totalUnread(),
            channelSummary = channelConversationStore.summary(config.defaultChannelId),
            channelUnread = channelConversationStore.unread(config.defaultChannelId),
            channelId = config.defaultChannelId,
            channelDisplayName = config.channelDisplayName
        )
    }

    override fun onCleared() {
        if (manager.onEndpointTextReceived === endpointTextSink) {
            manager.onEndpointTextReceived = null
        }
        if (manager.onChannelTextReceived === channelTextSink) {
            manager.onChannelTextReceived = null
        }
        if (manager.onEndpointAttachmentReceived === endpointAttachmentSink) {
            manager.onEndpointAttachmentReceived = null
        }
        if (manager.onEndpointBulkAttachmentReceived === endpointBulkAttachmentSink) {
            manager.onEndpointBulkAttachmentReceived = null
        }
        if (manager.onChannelAttachmentReceived === channelAttachmentSink) {
            manager.onChannelAttachmentReceived = null
        }
        manager.onRemoteLiveVideoTrack = null
        manager.onChannelTaskUpdated = null
        super.onCleared()
    }

    fun acceptIncomingCall() {
        val sessionId = manager.activeUnicastSession()?.sessionId ?: return
        viewModelScope.launch(Dispatchers.Default) {
            runCatching { manager.acceptCall(sessionId) }
            refreshInternal()
        }
    }

    fun rejectIncomingCall() {
        val sessionId = manager.activeUnicastSession()?.sessionId ?: return
        viewModelScope.launch(Dispatchers.Default) {
            runCatching { manager.rejectCall(sessionId) }
            refreshInternal()
        }
    }

    fun hangupActiveCall() {
        val sessionId = manager.activeUnicastSession()?.sessionId ?: return
        viewModelScope.launch(Dispatchers.Default) {
            runCatching { manager.hangupCall(sessionId) }
            refreshInternal()
        }
    }

    fun toggleCallMute() {
        val session = manager.activeUnicastSession() ?: return
        viewModelScope.launch(Dispatchers.Default) {
            runCatching { manager.setCallMuted(session.sessionId, !session.muted, "toggleCallMute") }
            refreshInternal()
        }
    }

    fun loadConfig(): AppConfig = configStore.load()

    private fun endpointAddressFromKey(config: AppConfig, key: String): EndpointAddress? {
        val dash = key.indexOf('-')
        if (dash <= 0) return null
        val moduleId = key.substring(0, dash).trim().uppercase()
        if (moduleId == config.moduleId.trim().uppercase()) return null
        val endpointId = key.substring(dash + 1).trim().uppercase()
        if (endpointId == "—" || endpointId == "?") {
            val rt = manager.getRuntime() ?: return null
            val resolved = rt.primaryEndpointIdForModule(moduleId) ?: return null
            return EndpointAddress(ModuleId(moduleId), EndpointId(resolved))
        }
        return EndpointAddress(ModuleId(moduleId), EndpointId(endpointId))
    }

    private fun meetingSessionConfig(config: AppConfig): AppConfig =
        config.copy(channelMode = ChannelMode.CONFERENCE)

    /** Accept a pending host invite, or signal the host to pull us in if the invite timed out. */
    private fun acceptPendingOrRejoinConference(meetingConfig: AppConfig): Boolean {
        val channelId = meetingConfig.defaultChannelId
        if (manager.pendingConferenceInvite(channelId) != null) {
            if (manager.acceptPendingConferenceInvite(channelId)) return true
            TalkbackLog.i("Pending conference accept failed on $channelId, trying rejoin")
        }
        return manager.requestConferenceRejoin(meetingConfig) != null
    }

    private fun syncMeetingPreferredToCoordinator(config: AppConfig, preferred: Boolean) {
        if (lastSyncedMeetingPreferred == preferred) return
        lastSyncedMeetingPreferred = preferred
        manager.setMeetingPreferred(preferred, config.defaultChannelId)
    }

    private fun conferenceModePreferred(config: AppConfig): Boolean =
        userSelectedTab == UserSelectedTab.MEETING ||
            manager.pendingConferenceInvite(config.defaultChannelId) != null

    private fun localEndpointKey(config: AppConfig): String = EndpointAddress(
        ModuleId(config.moduleId),
        EndpointId(config.endpointId)
    ).key

    private fun floorBusySpeaker(
        session: com.talkback.app.TalkbackSessionSnapshot,
        localKey: String,
        localPriority: com.talkback.core.model.EndpointPriority,
    ): String? {
        val ownerKey = session.protocolFloorOwnerKey ?: return null
        if (ownerKey == localKey) return null
        if (session.localPttState == PttState.TALK) return null
        val holder = session.protocolFloorOwnerPriority ?: com.talkback.core.model.EndpointPriority.NORMAL
        if (com.talkback.core.ptt.FloorPriorityPolicy.canPreempt(localPriority, holder)) {
            return null
        }
        return moduleLabel(ownerKey)
    }

    private sealed class PttDownPhase
    private data class PttDownImmediate(val result: PttDownResult) : PttDownPhase()
    private data class PttDownAwait(
        val interactionGen: Long,
        val sessionId: String,
        val config: AppConfig,
        val localKey: String,
        val mediaReady: Boolean,
    ) : PttDownPhase()

    private sealed class FloorDecision {
        data object Granted : FloorDecision()
        data class Denied(val ownerKey: String) : FloorDecision()
        data object Timeout : FloorDecision()
        data object Lost : FloorDecision()
    }

    private suspend fun awaitFloorDecision(
        config: AppConfig,
        localKey: String,
        timeoutMs: Long = 500L
    ): FloorDecision {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(30L)
            val session = manager.activeChannelSession(config) ?: return FloorDecision.Lost
            when (session.localPttState) {
                PttState.TALK -> return FloorDecision.Granted
                PttState.IDLE -> {
                    val ownerKey = session.protocolFloorOwnerKey
                    return if (ownerKey != null && ownerKey != localKey) {
                        FloorDecision.Denied(ownerKey)
                    } else {
                        FloorDecision.Timeout
                    }
                }
                else -> Unit
            }
        }
        return FloorDecision.Timeout
    }

    private fun profileUiFields(): Pair<String, String> {
        val profile = taskProfileManager.activeProfile()
        return (profile?.name ?: "") to (profile?.rfKeyLabel ?: "")
    }

    private fun buildIdleState(config: AppConfig): TalkUiState {
        val (taskName, rfLabel) = profileUiFields()
        return TalkUiState(
        serviceRunning = false,
        serviceDetail = "",
        taskProfileName = taskName,
        rfKeyLabel = rfLabel,
        channelTitle = config.channelTitle(),
        channelSubtitle = taskName.ifBlank { config.channelDisplayName },
        onlineCount = 0,
        floorOwner = "--",
        localEndpointKey = localEndpointKey(config),
        talking = "--",
        networkLabel = "N/A",
        sessionActive = false,
        pttActive = false,
        endpoints = emptyList()
        )
    }

    private fun buildState(config: AppConfig): TalkUiState {
        val (taskName, rfLabel) = profileUiFields()
        val runtime = manager.getRuntime()
        if (!serviceRunning || runtime == null) {
            return buildIdleState(config).copy(
                serviceRunning = serviceRunning,
                serviceDetail = serviceDetail
            )
        }

        val session = manager.activeChannelSession(config)
        val conferenceActive = session?.type == SessionType.CONFERENCE
        if (conferenceActive && session != null) {
            lastKnownConferenceSessionId = session.sessionId
            lastKnownConferenceHost = manager.isConferenceHost(config)
        } else if (!meetingLeaveInFlight) {
            lastKnownConferenceHost = false
        }
        val conferenceMode = userSelectedTab == UserSelectedTab.MEETING
        val conferenceMuted = session?.muted == true
        val localRawKey = EndpointAddress(
            ModuleId(config.moduleId),
            EndpointId(config.endpointId)
        ).key
        val floorOwnerKey = session?.protocolFloorOwnerKey
        val localPttActive = session?.localPttState == PttState.TALK ||
            session?.localPttState == PttState.REQUEST_FLOOR
        // Control plane: who holds the floor, derived ONLY from floor protocol (never ICE).
        val floorPresentation = buildFloorPresentation(config, session, localRawKey, conferenceActive)
        val floorOwner = when {
            conferenceActive -> localizedContext.getString(R.string.conference_floor_all)
            floorPresentation is FloorPresentation.Acquiring -> {
                if (floorPresentation.degraded) {
                    localizedContext.getString(R.string.floor_acquiring_degraded)
                } else {
                    localizedContext.getString(R.string.floor_acquiring)
                }
            }
            floorPresentation is FloorPresentation.Speaking -> moduleLabel(floorPresentation.moduleId)
            else -> "--"
        }
        val talking = when {
            conferenceActive && conferenceMuted -> localizedContext.getString(R.string.conference_status_muted)
            conferenceActive && manager.isChannelMediaReady(config) -> localizedContext.getString(R.string.conference_status_live)
            conferenceActive -> localizedContext.getString(R.string.conference_status_connecting)
            floorPresentation is FloorPresentation.Acquiring -> moduleLabel(localRawKey)
            localPttActive -> moduleLabel(localRawKey)
            floorPresentation is FloorPresentation.Speaking -> moduleLabel(floorPresentation.moduleId)
            else -> "--"
        }

        // UI identity is the module: endpoint keys never participate in matching.
        val speakingModuleId = when {
            conferenceActive && !conferenceMuted && manager.isChannelMediaReady(config) ->
                resolveConferenceSpeakingKey(config, localRawKey, session)?.let { moduleIdFromKey(it) }
            localPttActive -> moduleIdFromKey(localRawKey)
            floorPresentation is FloorPresentation.Speaking -> floorPresentation.moduleId
            else -> null
        }
        val localLanOnline = serviceRunning && LocalNetworkHelper.hasLanLink(appContext)
        val endpoints = buildEndpointList(
            config,
            localRawKey,
            speakingModuleId,
            localLanOnline,
            conferenceMuted
        )

        val unicast = manager.activeUnicastSession()
        val callState = if (unicast != null) {
            val remoteKey = unicast.remoteKey
            val moduleId = remoteKey?.let { moduleIdFromKey(it) }
            val qos = moduleId?.let { runtime.qosSnapshotForModule(it) }
            CallUiState(
                active = true,
                sessionId = unicast.sessionId,
                remoteKey = remoteKey,
                remoteLabel = remoteKey?.let(::formatEndpointLabel),
                teamName = config.channelDisplayName,
                phase = unicast.callPhase,
                localInitiated = unicast.localInitiated,
                muted = unicast.muted,
                networkLabel = runtime.conferenceNetworkIndicator().toQualityLabel(),
                rttMs = qos?.rttMs?.takeIf { it >= 0 },
                packetLossPercent = qos?.packetLossPercent?.takeIf { it >= 0.0 }
            )
        } else {
            CallUiState()
        }

        val channelReady = manager.isChannelMediaReady(config)
        val channelConnecting = !channelReady && manager.isChannelConnecting(config)
        val channelReadiness = manager.channelReadiness(
            config,
            meetingTabPreferred = conferenceModePreferred(config)
        )
        val channelAwaitingHost =
            channelReadiness == ChannelReadiness.AWAITING_PRIMARY && session == null

        val runtimePhase = session?.conferenceRuntimeState?.phase
        val healthUi = session?.conferenceHealthUi
        val conferenceMediaLive = conferenceActive && channelReady

        if (conferenceMediaLive) {
            if (meetingStartedAtMs == null) {
                meetingStartedAtMs = System.currentTimeMillis()
            }
        } else if (!conferenceActive) {
            meetingStartedAtMs = null
        }
        val meetingQos = if (conferenceActive) manager.channelMeetingQos(config) else null
        val pendingInvite = manager.pendingConferenceInvite(config.defaultChannelId)
        val incomingMeetingInvite = pendingInvite?.let { invite ->
            IncomingMeetingInviteUi(
                sessionId = invite.sessionId,
                hostLabel = formatEndpointLabel(invite.hostKey),
                channelTitle = config.channelTitle()
            )
        }
        val rejoinableMeeting = if (!conferenceActive && incomingMeetingInvite == null) {
            manager.rejoinableConference(config)?.let { hint ->
                RejoinableMeetingUi(
                    hostSessionId = hint.hostSessionId,
                    hostLabel = formatEndpointLabel(hint.hostKey),
                    channelTitle = config.channelTitle()
                )
            }
        } else {
            null
        }
        val conferenceRejoinInProgress = manager.isConferenceRejoinInProgress(config)
        val conferenceReconnecting = conferenceActive &&
            healthUi?.roomOnline != true &&
            runtimePhase == ConferenceRuntimePhase.RECOVERING &&
            !manager.isConferenceReconnectFailed(config)
        val conferenceReconnectFailed = conferenceActive &&
            healthUi?.roomOnline != true &&
            runtimePhase == ConferenceRuntimePhase.RECOVERING &&
            manager.isConferenceReconnectFailed(config)
        val effectiveInteractionMode = EffectiveInteractionModeResolver.resolve(
            conferenceActive = conferenceActive,
            runtimePhase = runtimePhase,
            hasPendingInvite = pendingInvite != null,
            roomOnline = healthUi?.roomOnline
        )
        val primaryInteractionAction = PrimaryInteractionActionResolver.resolve(
            userSelectedTab = userSelectedTab,
            effectiveInteractionMode = effectiveInteractionMode
        )

        if (conferenceMediaLive) {
            val presence = session?.conferencePresenceProjection
            val connected = presence?.connectedCount ?: 0
            val joined = presence?.joinedCount ?: 0
            val failureModuleIds = ConferencePresenceUiFuse.classifiedFailureModuleIds(
                session?.visibleParticipants.orEmpty()
            )
            val recovering = presence?.recoveringPeers?.joinToString(",") ?: ""
            val awaiting = session?.awaitingAdditionalParticipants == true
            val display = MeetingPresenceDisplay.participantCountLabel(localizedContext, joined)
            val connectingHint = presence?.let {
                ConferencePresenceUiFuse.joiningHint(localizedContext, it, failureModuleIds, conferenceMuted)
            }
            TalkbackLog.i(
                "Meeting pill: display=$display connected=$connected joined=$joined " +
                    "connectingHint=$connectingHint recovering=[$recovering] awaiting=$awaiting " +
                    "phase=$runtimePhase channelReady=$channelReady"
            )
        }
        if (conferenceActive && session != null) {
            logReachabilityProbe(session, speakingModuleId, conferenceMuted, localRawKey)
        }

        val conferencePresence = session?.conferencePresenceProjection
        val meetingConnectedCount = conferencePresence?.connectedCount ?: 0
        val meetingJoinedCount = conferencePresence?.joinedCount ?: 0
        val meetingRecoveringPeers = conferencePresence?.recoveringPeers ?: emptySet()
        val meetingParticipantLabel = MeetingPresenceDisplay.participantCountLabel(localizedContext, meetingJoinedCount)
        val awaitingAdditionalParticipants = session?.awaitingAdditionalParticipants == true
        val failureModuleIdsForHint = ConferencePresenceUiFuse.classifiedFailureModuleIds(
            session?.visibleParticipants.orEmpty()
        )
        val connectingParticipantHint = if (conferenceMediaLive && conferencePresence != null) {
            ConferencePresenceUiFuse.joiningHint(
                localizedContext,
                conferencePresence,
                failureModuleIdsForHint,
                conferenceMuted
            )
        } else {
            null
        }
        val meetingNetworkLabel = meetingQos?.networkLabel ?: "N/A"
        val conferenceNetworkPresentation = if (conferenceMediaLive && session != null && conferencePresence != null) {
            val localModuleId = moduleIdFromKey(localRawKey)
            val peerConnectivity = ConferenceNetworkPresentation.peerConnectivityFromProjection(
                projection = conferencePresence,
                localModuleId = localModuleId
            )
            ConferenceNetworkPresentation.resolve(
                conferenceLive = conferenceMediaLive,
                localLanOnline = localLanOnline,
                joinedParticipantCount = meetingJoinedCount,
                peerConnectivity = peerConnectivity
            )
        } else {
            ConferenceNetworkPresentation.State()
        }
        val conferenceDisplay = ConferenceDisplayStateResolver.resolve(
            lifecycle = ConferenceLifecycleFacts(
                conferenceActive = conferenceActive,
                conferenceMode = conferenceMode,
                sessionActive = session != null,
                runtimePhase = runtimePhase
            ),
            connectivity = ConferenceConnectivityFacts(
                channelReady = channelReady,
                channelConnecting = channelConnecting,
                reconnecting = conferenceReconnecting,
                reconnectFailed = conferenceReconnectFailed,
                awaitingRejoin = conferenceMode && !conferenceActive
            ),
            membership = ConferenceMembershipFacts(
                awaitingAdditionalParticipants = awaitingAdditionalParticipants,
                connectingParticipantHint = connectingParticipantHint
            ),
            muted = conferenceMuted,
            poorNetwork = conferenceNetworkPresentation.showPoorNetworkStatusPill,
            healthUi = healthUi
        )

        return TalkUiState(
            serviceRunning = true,
            serviceDetail = serviceDetail,
            taskProfileName = taskName,
            rfKeyLabel = rfLabel,
            channelTitle = config.channelTitle(),
            channelSubtitle = if (taskName.isNotBlank()) taskName else config.channelDisplayName,
            onlineCount = if (conferenceActive) {
                meetingJoinedCount.coerceAtLeast(1)
            } else {
                endpoints.count { it.status != EndpointStatus.OFFLINE }
            },
            floorOwner = floorOwner,
            floorOwnerKey = floorOwnerKey,
            floorPresentation = floorPresentation,
            localEndpointKey = localRawKey,
            talking = talking,
            networkLabel = runtime.conferenceNetworkIndicator().toQualityLabel(),
            sessionActive = session != null,
            pttActive = if (conferenceActive) {
                conferenceMuted
            } else {
                session?.localPttState == PttState.TALK || session?.localPttState == PttState.REQUEST_FLOOR
            },
            localTransmitting = !conferenceActive && session?.localPttState == PttState.TALK,
            channelReady = channelReady,
            channelConnecting = channelConnecting,
            channelReadiness = channelReadiness,
            channelAwaitingHost = channelAwaitingHost,
            userSelectedTab = userSelectedTab,
            effectiveInteractionMode = effectiveInteractionMode,
            primaryInteractionAction = primaryInteractionAction,
            conferenceMode = conferenceMode,
            conferenceActive = conferenceActive,
            conferenceMuted = conferenceMuted,
            incomingMeetingInvite = incomingMeetingInvite,
            rejoinableMeeting = rejoinableMeeting,
            conferenceRejoinInProgress = conferenceRejoinInProgress,
            conferenceReconnecting = conferenceReconnecting,
            conferenceReconnectFailed = conferenceReconnectFailed,
            channelMemberModuleIds = session?.channelMemberModuleIds.orEmpty(),
            sessionMemberKeys = session?.memberKeys.orEmpty(),
            endpoints = endpoints,
            call = callState,
            meeting = MeetingUiState(
                sessionId = session?.sessionId?.takeIf { conferenceActive },
                memberKeys = session?.memberKeys.orEmpty(),
                visibleParticipantCount = session?.visibleParticipantCount ?: 0,
                joinedParticipantCount = meetingJoinedCount,
                connectedParticipantCount = meetingConnectedCount,
                recoveringPeers = meetingRecoveringPeers,
                participantCountLabel = meetingParticipantLabel,
                connectingParticipantHint = connectingParticipantHint,
                awaitingAdditionalParticipants = awaitingAdditionalParticipants,
                runtimePhase = runtimePhase,
                healthUi = healthUi,
                startedAtMs = meetingStartedAtMs,
                networkLabel = meetingNetworkLabel,
                rttMs = meetingQos?.rttMs,
                packetLossPercent = meetingQos?.packetLossPercent,
                autoGain = config.meetingAutoGain,
                noiseSuppression = config.meetingNoiseSuppression,
                locked = config.meetingLocked
            ),
            conferenceDisplay = conferenceDisplay,
            conferenceNetworkPresentation = conferenceNetworkPresentation,
            live = manager.liveVideoUiState(),
            task = channelTaskBanner(config)
        )
    }

    private fun buildEndpointList(
        config: AppConfig,
        localRawKey: String,
        speakingModuleId: String?,
        localLanOnline: Boolean,
        conferenceMuted: Boolean
    ): List<EndpointUiItem> {
        val runtime = manager.getRuntime() ?: return emptyList()
        val items = mutableListOf<EndpointUiItem>()
        val seenKeys = mutableSetOf<String>()
        val seenModules = mutableSetOf<String>()

        fun addItem(item: EndpointUiItem) {
            if (seenKeys.add(item.key)) {
                items += item
            }
        }

        val session = manager.activeChannelSession(config)
        val conferenceActive = session?.type == SessionType.CONFERENCE
        val roster = runtime.peerDisplayRoster()
        val rosterOnlineByModule = roster.associate { moduleIdFromKey(it.endpointKey) to it.online }

        fun addMemberKey(key: String) {
            if (key == localRawKey) return
            val moduleId = moduleIdFromKey(key)
            if (moduleId in seenModules) return
            seenModules.add(moduleId)
            val online = rosterOnlineByModule[moduleId] ?: false
            val displayKey = roster.firstOrNull { moduleIdFromKey(it.endpointKey) == moduleId }?.endpointKey
                ?: runtime.primaryEndpointIdForModule(moduleId)?.let { "$moduleId-$it" }
                ?: key
            addItem(endpointItem(displayKey, online, speakingModuleId, localRawKey))
        }

        if (conferenceActive) {
            val presence = session?.conferencePresenceProjection
            val localModuleId = moduleIdFromKey(localRawKey)
            val joinedPresence = presence?.participants.orEmpty()
                .filter { it.membership == CppMembership.JOINED }
            // List domain is CPP JOINED (same as the pill), not pairwise invite/media.
            if (presence != null && joinedPresence.isNotEmpty()) {
                val conferenceUi = MeetingPresenceDisplay.renderFromProjection(
                    context = localizedContext,
                    projection = presence,
                    localModuleId = localModuleId,
                    speakingModuleId = speakingModuleId,
                    localCaptureBlocked = conferenceMuted
                )
                val presentationByModule = conferenceUi.participantStates.associateBy { it.moduleId }
                joinedPresence.forEach { record ->
                        val moduleId = record.moduleId
                        if (moduleId in seenModules) return@forEach
                        seenModules.add(moduleId)
                        val displayKey = roster.firstOrNull { moduleIdFromKey(it.endpointKey) == moduleId }?.endpointKey
                            ?: runtime.primaryEndpointIdForModule(moduleId)?.let { "$moduleId-$it" }
                            ?: session?.memberKeys?.firstOrNull { moduleIdFromKey(it) == moduleId }
                            ?: moduleId
                        val presentation = presentationByModule[moduleId]
                            ?: return@forEach
                        addItem(
                            EndpointUiItem(
                                key = displayKey,
                                displayLabel = if (presentation.isLocal) {
                                    localYouLabel(displayKey)
                                } else {
                                    moduleLabel(displayKey)
                                },
                                status = presentation.endpointStatus,
                                signalBars = ConferenceEndpointStatusMapper.signalBarsFor(
                                    presentation.endpointStatus
                                ),
                                isLocal = presentation.isLocal
                            )
                        )
                    }
            } else {
                addItem(
                    EndpointUiItem(
                        key = localRawKey,
                        displayLabel = localYouLabel(localRawKey),
                        status = if (localLanOnline) EndpointStatus.ONLINE else EndpointStatus.OFFLINE,
                        signalBars = if (localLanOnline) 3 else 0,
                        isLocal = true
                    )
                )
            }
        } else {
            val localModuleId = moduleIdFromKey(localRawKey)
            addItem(
                EndpointUiItem(
                    key = localRawKey,
                    displayLabel = localYouLabel(localRawKey),
                    status = when {
                        !localLanOnline -> EndpointStatus.OFFLINE
                        speakingModuleId == localModuleId -> EndpointStatus.SPEAKING
                        else -> EndpointStatus.ONLINE
                    },
                    signalBars = if (localLanOnline) 3 else 0,
                    isLocal = true
                )
            )
            seenModules.add(localModuleId)
            roster.forEach { row ->
                val moduleId = moduleIdFromKey(row.endpointKey)
                if (moduleId in seenModules) return@forEach
                seenModules.add(moduleId)
                addItem(endpointItem(row.endpointKey, row.online, speakingModuleId, localRawKey))
            }
            session?.memberKeys?.forEach(::addMemberKey)
        }

        return items
    }

    /**
     * Build the floor presentation from the control plane only.
     *
     * Per Presentation Rule #5, ownership comes exclusively from
     * [TalkbackSessionSnapshot.protocolFloorOwnerKey];
     * reachability is an independent media-plane attribute fetched via the Runtime semantic API
     * ([TalkbackRuntime.isCurrentSpeakerReachable]) and never used to suppress a present owner.
     * Conference active-speaker is a different (multi-speaker) model and is not represented here.
     */
    private fun buildFloorPresentation(
        config: AppConfig,
        session: com.talkback.app.TalkbackSessionSnapshot?,
        localRawKey: String,
        conferenceActive: Boolean
    ): FloorPresentation {
        if (conferenceActive) return FloorPresentation.Idle
        val localModuleId = moduleIdFromKey(localRawKey)
        if (session?.localPttState == PttState.REQUEST_FLOOR &&
            session.protocolFloorOwnerKey != localRawKey
        ) {
            return FloorPresentation.Requesting
        }
        val ownerKey = session?.protocolFloorOwnerKey ?: return FloorPresentation.Idle
        val ownerModuleId = moduleIdFromKey(ownerKey)
        if (ownerModuleId == localModuleId) {
            val uplinkGrant = manager.modulePresenceSnapshot()?.localUplinkGrant ?: false
            if (!uplinkGrant) {
                val degraded = !manager.isChannelMediaReady(config)
                return FloorPresentation.Acquiring(degraded = degraded)
            }
        }
        val reachable = if (ownerModuleId == localModuleId) {
            true
        } else {
            manager.getRuntime()?.isCurrentSpeakerReachable(config.defaultChannelId) ?: false
        }
        return FloorPresentation.Speaking(ownerModuleId, reachable)
    }

    /** UI label for a floor/endpoint key: always the module, never the endpoint. */
    private fun moduleLabel(key: String): String = moduleIdFromKey(key)

    private fun resolveConferenceSpeakingKey(
        config: AppConfig,
        localRawKey: String,
        session: TalkbackSessionSnapshot?
    ): String? {
        val threshold = 0.02f
        val keys = LinkedHashSet<String>()
        keys.add(localRawKey)
        session?.memberKeys.orEmpty().forEach { keys.add(it) }
        session?.conferencePresenceProjection?.participants
            ?.filter { it.membership == CppMembership.JOINED }
            ?.forEach { record ->
                session.memberKeys.firstOrNull { moduleIdFromKey(it) == record.moduleId }?.let { keys.add(it) }
            }
        return keys
            .mapNotNull { key ->
                val level = manager.meetingSpeakerAudioLevel(config, key)
                if (level >= threshold) key to level else null
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun localYouLabel(key: String): String =
        "${moduleLabel(key)} ${localizedContext.getString(R.string.you_suffix)}"

    private fun isLocalEndpointKey(key: String, localRawKey: String): Boolean =
        moduleIdFromKey(key).equals(moduleIdFromKey(localRawKey), ignoreCase = true)

    fun teamDisplayName(): String = configStore.load().channelDisplayName

    private fun moduleIdFromKey(key: String): String {
        val dash = key.indexOf('-')
        return if (dash <= 0) key.uppercase() else key.substring(0, dash).uppercase()
    }

    private fun formatEndpointLabel(key: String): String {
        val dash = key.indexOf('-')
        if (dash <= 0 || dash >= key.length - 1) return key
        val module = key.substring(0, dash)
        val endpoint = key.substring(dash + 1)
        if (endpoint == "—" || endpoint == "?") return module
        return "$module / $endpoint"
    }

    // [DEBUG-rprobe] Diagnostic instrumentation — see logReachabilityProbe.

    companion object {
        /**
         * [DEBUG-rprobe] Reachability probe switch — ADR-0030 reference instrument.
         * Resident diagnostic for presence projection issues (mesh pruning, anchor
         * failover, backup standby). Keep OFF in normal builds; flip to true when
         * diagnosing presence/reachability regressions.
         */
        private const val ENABLE_REACHABILITY_PROBE = true
    }

    /**
     * [DEBUG-rprobe] REACHABILITY_PROBE — temporary instrumentation to split Bug B fork A
     * (media staleness: ICE lost but receivePathLive still true) from fork B (projection
     * drops the module from visibleParticipants). Iterates the canonical roster, NOT
     * visibleParticipants, so a dropped module still gets a probe line with visible=false.
     * Read-only; no behavior change. Remove via grep DEBUG-rprobe.
     */
    private fun logReachabilityProbe(
        session: TalkbackSessionSnapshot,
        speakingModuleId: String?,
        conferenceMuted: Boolean,
        localRawKey: String
    ) {
        if (!ENABLE_REACHABILITY_PROBE) return
        val runtime = manager.getRuntime() ?: return
        val localModuleId = moduleIdFromKey(localRawKey)
        val presence = session.conferencePresenceProjection
        val recoveringPeers = presence?.recoveringPeers.orEmpty()
        val everConnectedModules = session.conferenceEverConnectedModuleIds
        val visibleByModule = session.visibleParticipants.associateBy { it.moduleId }
        val rosterModules = session.memberKeys.map(::moduleIdFromKey).toSet()
        // Canonical iteration domain: roster ∪ visible ∪ recovering ∪ transportEverConnected,
        // so no layer can hide a module from the probe.
        val allModules = rosterModules + visibleByModule.keys + recoveringPeers + everConnectedModules
        val authorityId = session.channelId?.let { runtime.conferenceAuthorityModuleId(it) }
        val authorityReachable = runtime.conferenceAuthorityReachable(session.sessionId)
        val hostIce = authorityId?.let { runtime.qosSnapshotForModule(it)?.iceState } ?: "-"
        allModules.sorted().forEach { moduleId ->
            if (moduleId == localModuleId) return@forEach
            val rosterContains = moduleId in rosterModules
            val participantRecordExists =
                runtime.conferenceParticipantRecordExists(session.sessionId, moduleId)
            val rawMedia = runtime.conferenceParticipantMedia(session.sessionId, moduleId)
            val iceConnectionState = runtime.qosSnapshotForModule(moduleId)?.iceState ?: "UNKNOWN"
            val sessionEdgeRecovering = session.conferenceRuntimeState?.edgeRecovering == true
            val recoveringPeer = edgeRecoveringPeer(runtime, session.sessionId, moduleId)
            val mediaUnavailablePeer = edgeMediaUnavailablePeer(runtime, session.sessionId, moduleId)
            val transportEverConnected = moduleId in everConnectedModules
            val mediaEverLive = runtime.mediaEverLive(session.sessionId, moduleId)
            val receivePathLive = runtime.receivePathLive(session.sessionId, moduleId)
            val edgeLineage = runtime.conferenceEdgeRecoveryLineage(session.sessionId, moduleId)
            val edgeRecoveryPhase = edgeLineage?.phase?.name ?: "-"
            val obligationOpen = edgeLineage?.obligationOpen ?: false
            val viewState = visibleByModule[moduleId]
            val cppAvatar = presence?.let { proj ->
                ConferencePresenceUiBind.avatarRows(
                    projection = proj,
                    localModuleId = localModuleId,
                    speakingModuleId = speakingModuleId,
                    localCaptureBlocked = conferenceMuted
                ).firstOrNull { it.moduleId == moduleId }
            }
            val finalPresence = cppAvatar?.availability?.name
                ?: viewState?.displayState?.name
                ?: "NOT_PROJECTED"
            TalkbackLog.i(
                "[DEBUG-rprobe] REACHABILITY_PROBE session=${session.sessionId}" +
                    " authorityId=${authorityId ?: "-"}" +
                    " authorityReachable=$authorityReachable" +
                    " hostIce=$hostIce" +
                    " module=$moduleId" +
                    " rosterContains=$rosterContains" +
                    " participantRecordExists=$participantRecordExists" +
                    " media=$rawMedia" +
                    " sessionEdgeRecovering=$sessionEdgeRecovering" +
                    " mediaUnavailable=$mediaUnavailablePeer" +
                    " iceConnectionState=$iceConnectionState" +
                    " inRecoveringPeers=${moduleId in recoveringPeers}" +
                    " edgeRecoveryPhase=$edgeRecoveryPhase" +
                    " obligationOpen=$obligationOpen" +
                    " controllerEdgeRecovering=$recoveringPeer" +
                    " transportEverConnected=$transportEverConnected" +
                    " mediaEverLive=$mediaEverLive" +
                    " receivePathLive=$receivePathLive" +
                    " visible=${viewState != null}" +
                    " displayState=${viewState?.displayState?.name ?: "-"}" +
                    " finalPresence=$finalPresence"
            )
        }
    }

    private fun edgeRecoveringPeer(
        runtime: com.talkback.app.TalkbackRuntime,
        sessionId: String,
        moduleId: String
    ): Boolean = runtime.conferenceEdgeRecovering(sessionId, moduleId)

    /**
     * UVCP media-axis input (INV-PRES-006; RCA-003 R5 / IC): current path unavailability
     * from live MediaState only — not FAILED_MEDIA incident residency.
     */
    private fun edgeMediaUnavailablePeer(
        runtime: com.talkback.app.TalkbackRuntime,
        sessionId: String,
        moduleId: String
    ): Boolean = runtime.conferenceMediaUnavailable(sessionId, moduleId)

    private fun endpointItem(
        key: String,
        online: Boolean,
        speakingModuleId: String?,
        localRawKey: String
    ): EndpointUiItem {
        val status = when {
            !online -> EndpointStatus.OFFLINE
            speakingModuleId == moduleIdFromKey(key) -> EndpointStatus.SPEAKING
            else -> EndpointStatus.ONLINE
        }
        return EndpointUiItem(
            key = key,
            displayLabel = moduleLabel(key),
            status = status,
            signalBars = if (online) 3 else 0,
            isLocal = isLocalEndpointKey(key, localRawKey)
        )
    }
}
