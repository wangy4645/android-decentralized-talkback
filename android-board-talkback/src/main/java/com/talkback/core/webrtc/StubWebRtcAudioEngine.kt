package com.talkback.core.webrtc

import com.talkback.core.media.MediaObservabilityLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import com.talkback.core.webrtc.conferenceaudio.ConferencePcmFormat

/**
 * Development stub for LAN talkback bring-up.
 * Replace with org.webrtc backed engine in integration phase.
 */
class StubWebRtcAudioEngine(
    private val observedModuleId: String? = null
) : WebRtcAudioEngine {
    private val capturing = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private var remoteOffer: String? = null
    private var remoteAnswer: String? = null
    private var iceListener: ((String) -> Unit)? = null
    @Volatile
    private var remotePlaybackEnabled = false
    @Volatile
    private var iceConnectionStateName = "NEW"
    @Volatile
    private var negotiationSettlingState = NegotiationSettling.NONE
    @Volatile
    private var inboundPcmSink: InboundPcmSink? = null
    @Volatile
    var programRelayMode: ProgramRelayMode = ProgramRelayMode.MICROPHONE
        private set
    val injectedProgramFrames = mutableListOf<ByteArray>()
    override var playbackDiagnosticTag: String? = null
    override var remoteTrackDiagnosticLogger: ((Boolean) -> Unit)? = null
    override var transportDiagnosticOfferLineageId: String? = null
    override var transportDiagnosticPcGeneration: Long? = null
    @Volatile
    private var outstandingOfferLineageId: String? = null
    @Volatile
    private var localOfferSdp: String? = null
    @Volatile
    private var remoteDescriptionApplied = false
    private val localMicTrack: StubSharedLocalAudio.Track = StubSharedLocalAudio.acquire()
    @Volatile
    private var muted = false
    @Volatile
    private var txBytes = 0L
    @Volatile
    private var rxBytes = 0L
    @Volatile
    private var txPackets = 0L
    @Volatile
    private var rxPackets = 0L

    init {
        setLocalMicTrackEnabled(false, "PC_CREATE")
    }

    override fun setOnLocalIceCandidate(listener: (String) -> Unit) {
        iceListener = listener
    }

    override fun createOffer(iceRestart: Boolean): String {
        // INV-NEG-001: do not clear Answerer settling from createOffer.
        val ufrag = "stubLocal${UUID.randomUUID().toString().take(8)}"
        val offer = stubSdp("stub-offer-${if (iceRestart) "restart-" else ""}${UUID.randomUUID()}", ufrag)
        localOfferSdp = offer
        outstandingOfferLineageId = transportDiagnosticOfferLineageId
        remoteDescriptionApplied = false
        remoteAnswer = null
        return offer
    }

    override fun applyRemoteOffer(sdp: String, polite: Boolean): String {
        remoteOffer = sdp
        remoteAnswer = null
        negotiationSettlingState = NegotiationSettling.ANSWERER_SETTLED
        val ufrag = "stubRemote${UUID.randomUUID().toString().take(8)}"
        return stubSdp("stub-answer-${UUID.randomUUID()}", ufrag)
    }

    override fun applyRemoteAnswer(sdp: String, polite: Boolean) {
        val outstanding = outstandingOfferLineageId
        val answerLineage = transportDiagnosticOfferLineageId
        val unicastBound = outstanding?.startsWith("UC:") == true || answerLineage?.startsWith("UC:") == true
        if (unicastBound) {
            val localCreds = IceTransportDiagnostic.extractIceCredentials(localOfferSdp)
            val answerCreds = IceTransportDiagnostic.extractIceCredentials(sdp)
            val decision = SrdAdmissionDecision.evaluate(
                SrdAdmissionInput(
                    signalingState = if (localOfferSdp != null && !remoteDescriptionApplied) {
                        "HAVE_LOCAL_OFFER"
                    } else {
                        "STABLE"
                    },
                    localDescriptionType = if (localOfferSdp != null) "OFFER" else null,
                    remoteDescriptionType = if (remoteDescriptionApplied) "ANSWER" else null,
                    expectedPcGeneration = transportDiagnosticPcGeneration,
                    actualPcGeneration = transportDiagnosticPcGeneration,
                    outstandingOfferLineageId = outstanding,
                    answerOfferLineageId = answerLineage,
                    latestAdmittedTaskId = null,
                    taskId = null,
                    localOfferIceUfrag = localCreds.iceUfrag,
                    answerIceUfrag = answerCreds.iceUfrag,
                    answerIcePwdFingerprint = answerCreds.icePwdFingerprint,
                    previouslyAppliedRemoteIceUfrag = null,
                    remoteDescriptionAlreadyApplied = remoteDescriptionApplied,
                    outstandingOfferAgeMs = 0L,
                    queuedIceCount = 0,
                    iceIngressDuringSrd = false,
                )
            )
            if (!decision.admit) {
                error("SRD_ADMISSION_REJECTED:${decision.violations.joinToString(",")}")
            }
        }
        remoteAnswer = sdp
        remoteDescriptionApplied = true
        negotiationSettlingState = NegotiationSettling.NONE
    }

    fun clearOutstandingOfferLineageForTest() {
        outstandingOfferLineageId = null
    }

    private fun stubSdp(sessionName: String, iceUfrag: String): String =
        "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=$sessionName\r\nt=0 0\r\n" +
            "a=ice-ufrag:$iceUfrag\r\na=ice-pwd:stubPwd${iceUfrag}xxxx\r\n"

    override fun rollbackNegotiation() {
        negotiationSettlingState = NegotiationSettling.NONE
    }

    override fun addIceCandidate(candidate: String) = Unit

    override fun startCapture() {
        capturing.set(true)
        setLocalMicTrackEnabled(!muted, "START_CAPTURE")
        txBytes += 160L
        txPackets += 1L
        rxBytes += 160L
        rxPackets += 1L
    }

    override fun stopCapture() {
        capturing.set(false)
        setLocalMicTrackEnabled(false, "STOP_CAPTURE")
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        if (muted) {
            setLocalMicTrackEnabled(false, "MUTE")
        } else if (capturing.get()) {
            setLocalMicTrackEnabled(true, "UNMUTE")
        }
    }

    override fun localMicTrackEnabled(): Boolean = localMicTrack.enabled && !localMicTrack.disposed

    override fun localMicTrackId(): String = localMicTrack.id

    override fun mediaContinuitySnapshot(): MediaContinuitySnapshot =
        MediaContinuitySnapshot(
            ice = iceConnectionStateName,
            pc = if (iceConnectionStateName == "CONNECTED") "CONNECTED" else "NEW",
            capturing = capturing.get(),
            muted = muted,
            micTrackEnabled = localMicTrackEnabled(),
            remoteTrackEnabled = remotePlaybackEnabled,
            micTrackId = localMicTrack.id,
            txBytes = txBytes,
            rxBytes = rxBytes,
            txPackets = txPackets,
            rxPackets = rxPackets,
            localAudioLevel = if (localMicTrackEnabled()) 0.4f else 0f,
            remoteAudioLevel = if (remotePlaybackEnabled) 0.4f else 0f,
            txAudioEnergy = if (localMicTrackEnabled()) txPackets.toDouble() else 0.0,
            rxAudioEnergy = if (remotePlaybackEnabled) rxPackets.toDouble() else 0.0,
        )

    private fun setLocalMicTrackEnabled(enabled: Boolean, reason: String) {
        val previous = localMicTrack.enabled
        localMicTrack.setEnabled(enabled)
        if (previous != enabled) {
            com.talkback.core.util.TalkbackLog.i(
                "MIC_TRACK_STATE scope=${transportDiagnosticOfferLineageId ?: "STUB"} " +
                    "session=${playbackDiagnosticTag ?: "unknown"} " +
                    "peer=${observedModuleId ?: "unknown"} trackId=${localMicTrack.id} " +
                    "enabled=$enabled reason=$reason"
            )
        }
    }

    override fun setRemotePlaybackEnabled(enabled: Boolean) {
        remotePlaybackEnabled = enabled
    }

    override fun isRemotePlaybackEnabled(): Boolean = remotePlaybackEnabled

    override fun setInboundPcmSink(sink: InboundPcmSink?) {
        inboundPcmSink = sink
    }

    fun simulateInboundPcm(
        frames: Int = ConferencePcmFormat.CANONICAL.samplesPerFrame,
        sampleRate: Int = ConferencePcmFormat.CANONICAL.sampleRateHz,
        channels: Int = ConferencePcmFormat.CANONICAL.channels,
        bitsPerSample: Int = ConferencePcmFormat.CANONICAL.bitsPerSample,
        fill: Short = 1_000
    ) {
        val bytesPerFrame = bitsPerSample / 8 * channels
        val buffer = ByteBuffer.allocate(bytesPerFrame * frames).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { buffer.putShort(fill) }
        buffer.flip()
        inboundPcmSink?.onPcm(buffer, bitsPerSample, sampleRate, channels, frames)
    }

    override fun setProgramRelayMode(mode: ProgramRelayMode) {
        programRelayMode = mode
    }

    override fun feedProgramPcm(
        audioData: ByteBuffer,
        bitsPerSample: Int,
        sampleRate: Int,
        numberOfChannels: Int,
        numberOfFrames: Int
    ) {
        val bytes = ByteArray(audioData.remaining())
        audioData.duplicate().get(bytes)
        injectedProgramFrames.add(bytes)
    }

    override fun programSenderSnapshot(): ProgramSenderSnapshot {
        val programId = "stub-program"
        val currentId = if (programRelayMode == ProgramRelayMode.PROGRAM) programId else "stub-mic"
        return ProgramSenderSnapshot(
            senderId = "stub-sender",
            currentTrackId = currentId,
            expectedTrackId = programId,
            enabled = localMicTrackEnabled(),
            readyState = "LIVE",
            lastReplaceAt = "none"
        )
    }

    override fun release() {
        val moduleTag = observedModuleId ?: "stub"
        if (!released.compareAndSet(false, true)) {
            MediaObservabilityLog.pcCloseSkipped(moduleTag, "alreadyReleased")
            return
        }
        MediaObservabilityLog.pcCloseEnter(moduleTag)
        capturing.set(false)
        setLocalMicTrackEnabled(false, "PC_RELEASE")
        StubSharedLocalAudio.release(localMicTrack)
        remoteOffer = null
        remoteAnswer = null
        iceConnectionStateName = "CLOSED"
        negotiationSettlingState = NegotiationSettling.NONE
        inboundPcmSink = null
        MediaObservabilityLog.pcCloseExit(moduleTag)
        MediaObservabilityLog.sharedFactoryReleaseEnter(moduleTag)
        MediaObservabilityLog.sharedFactoryReleaseExit(moduleTag, stage = "stub")
    }

    override fun diagnosticPeerConnectionHash(): Int = System.identityHashCode(this)

    override fun iceConnectionState(): String = iceConnectionStateName

    override fun negotiationSettling(): NegotiationSettling = negotiationSettlingState

    override fun commitAnswererTransaction(): Boolean {
        if (negotiationSettlingState != NegotiationSettling.ANSWERER_SETTLED) return false
        negotiationSettlingState = NegotiationSettling.NONE
        return true
    }

    override fun negotiationSnapshot(): NegotiationPcSnapshot =
        NegotiationPcSnapshot(
            signalingState = "STABLE",
            iceConnectionState = iceConnectionStateName,
            connectionState = if (iceConnectionStateName == "CONNECTED") "CONNECTED" else "NEW",
            localDescriptionType = when {
                localOfferSdp != null -> "OFFER"
                remoteOffer != null -> "ANSWER"
                else -> null
            },
            remoteDescriptionType = when {
                remoteAnswer != null -> "ANSWER"
                remoteOffer != null -> "OFFER"
                else -> null
            }
        )

    fun simulateIceState(state: String) {
        iceConnectionStateName = state
    }

    override fun refreshAudioLevel() = Unit

    override fun inboundAudioLevel(): Float = 0f

    override fun outboundAudioLevel(): Float = 0f

    override fun isCapturing(): Boolean = capturing.get()

    override fun openBulkDataChannel(): Boolean = !released.get()

    override fun sendBulkDataChannel(data: ByteArray): Boolean = false

    override fun isBulkDataChannelOpen(): Boolean = false
}
