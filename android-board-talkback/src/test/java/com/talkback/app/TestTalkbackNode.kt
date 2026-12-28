package com.talkback.app

import android.content.Context
import android.net.ConnectivityManager
import com.talkback.core.discovery.FixedDiscoveryService
import com.talkback.core.discovery.ModulePresence
import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.ModuleId
import com.talkback.core.network.SelectedOperationalNetworkRegistry
import com.talkback.core.signaling.InMemorySignalingChannel
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.signaling.PeerTarget
import com.talkback.core.ptt.FloorRequestVersionSource
import com.talkback.core.ptt.ReservedSegmentFloorRequestVersionSource
import com.talkback.core.webrtc.WebRtcNetworkBridgeInstall

class TestTalkbackNode(
    context: Context,
    val moduleId: ModuleId,
    val port: Int,
    hub: InMemorySignalingHub,
    allPeers: List<ModulePresence>,
    sharedSecret: String = "test-secret",
    sessionIdleTimeoutMs: Long = 30_000L,
    cleanupIntervalMs: Long = 5_000L,
    heartbeatIntervalMs: Long = 2_000L,
    autoReDialOnModuleRecovery: Boolean = true,
    autoAcceptIncoming: Boolean = true,
    conferenceHostIceReconnectGraceMs: Long = 5_000L,
    conferenceInviteRingTimeoutMs: Long = 20_000L,
    meshNegotiationGraceMs: Long = 15_000L,
    edgeRecoveryAttemptBudgetMs: Long = 15_000L,
    edgeRecoveryObservationWindowMs: Long = 30_000L,
    acquireReleaseTimeoutMs: Long = 500L,
    moduleStaleMs: Long = 15_000L,
    discoveryService: FixedDiscoveryService? = null,
    gbcTrustWiring: com.talkback.core.session.gbc.wiring.GbcTrustWiring =
        com.talkback.core.session.gbc.wiring.TestGbcTrustWiring(),
    floorRequestVersionSource: FloorRequestVersionSource? = null,
) {
    val logs = mutableListOf<String>()
    val channel = InMemorySignalingChannel(hub, TEST_HOST, port)
    private val discovery: FixedDiscoveryService = discoveryService ?: FixedDiscoveryService(moduleId, allPeers)
    val runtime: TalkbackRuntime = TalkbackRuntimeFactory.create(
        context = context,
        config = TalkbackRuntimeConfig(
            localModuleId = moduleId,
            signalingPort = port,
            autoAcceptIncoming = autoAcceptIncoming,
            sessionIdleTimeoutMs = sessionIdleTimeoutMs,
            cleanupIntervalMs = cleanupIntervalMs,
            heartbeatIntervalMs = heartbeatIntervalMs,
            autoReDialOnModuleRecovery = autoReDialOnModuleRecovery,
            sharedSecret = sharedSecret,
            maxGroupModules = 8,
            conferenceHostIceReconnectGraceMs = conferenceHostIceReconnectGraceMs,
            conferenceInviteRingTimeoutMs = conferenceInviteRingTimeoutMs,
            meshNegotiationGraceMs = meshNegotiationGraceMs,
            edgeRecoveryAttemptBudgetMs = edgeRecoveryAttemptBudgetMs,
            edgeRecoveryObservationWindowMs = edgeRecoveryObservationWindowMs,
            acquireReleaseTimeoutMs = acquireReleaseTimeoutMs,
            moduleStaleMs = moduleStaleMs
        ),
        mode = AudioEngineMode.STUB,
        discoveryService = discovery,
        signalingChannel = channel,
        gbcTrustWiring = gbcTrustWiring,
        onLog = { msg -> synchronized(logs) { logs.add(msg) } },
        selectedOperationalNetworkRegistry = sharedOperationalNetworkRegistry(context),
        floorRequestVersionSource =
            floorRequestVersionSource ?: sharedFloorRequestVersionSourceForTest(),
    )

    val localEndpoint = EndpointAddress(moduleId, EndpointId("E01"))

    fun start() {
        runtime.start()
        runtime.upsertLocalEndpoint(localEndpoint.endpointId, "TestHandset", online = true)
        discovery.publishNow()
    }

    fun stop() {
        runtime.stop()
    }

    fun refreshDiscovery() {
        discovery.publishNow()
    }

    fun replaceDiscoveryPeers(peers: List<ModulePresence>) {
        discovery.replacePeers(peers)
    }

    fun waitForLog(timeoutMs: Long = 5_000L, predicate: (String) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            synchronized(logs) {
                if (logs.any(predicate)) return true
            }
            Thread.sleep(50)
        }
        return false
    }

    fun waitForLogSince(mark: Int, timeoutMs: Long = 5_000L, predicate: (String) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            synchronized(logs) {
                if (logs.drop(mark).any(predicate)) return true
            }
            Thread.sleep(50)
        }
        return false
    }

    fun hasLog(predicate: (String) -> Boolean): Boolean = synchronized(logs) { logs.any(predicate) }

    fun snapshotLogs(): List<String> = synchronized(logs) { logs.toList() }

    companion object {
        const val TEST_HOST = "127.0.0.1"

        @Volatile
        private var sharedRegistry: SelectedOperationalNetworkRegistry? = null

        /**
         * Multi-node JVM tests share one F8 registry — process-global
         * [WebRtcNetworkBridgeInstall] rejects a second distinct instance.
         */
        @Synchronized
        fun sharedOperationalNetworkRegistry(context: Context): SelectedOperationalNetworkRegistry {
            sharedRegistry?.let { return it }
            WebRtcNetworkBridgeInstall.resetForTest()
            val connectivity =
                context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            return SelectedOperationalNetworkRegistry(connectivity).also { sharedRegistry = it }
        }

        @Synchronized
        fun resetSharedOperationalNetworkRegistryForTest() {
            sharedRegistry = null
            WebRtcNetworkBridgeInstall.resetForTest()
        }

        fun allPeers(vararg modules: Pair<ModuleId, Int>): List<ModulePresence> {
            val now = System.currentTimeMillis()
            return modules.map { (id, port) ->
                ModulePresence(
                    moduleId = id,
                    host = TEST_HOST,
                    port = port,
                    endpointCount = 1,
                    lastSeenMs = now
                )
            }
        }

        fun peerTarget(port: Int): PeerTarget = PeerTarget(TEST_HOST, port)

        @Volatile
        private var sharedFloorRequestVersionSource: ReservedSegmentFloorRequestVersionSource? = null

        @Synchronized
        fun sharedFloorRequestVersionSourceForTest(): ReservedSegmentFloorRequestVersionSource =
            sharedFloorRequestVersionSource
                ?: FloorRequestVersionSources.createInMemoryForTests().also { sharedFloorRequestVersionSource = it }

        @Synchronized
        fun resetSharedFloorRequestVersionSourceForTest() {
            sharedFloorRequestVersionSource = null
        }
    }
}

internal fun TestTalkbackNode.pressPtt(sessionId: String) {
    runtime.pressPtt(sessionId, EndpointPriority.NORMAL)
}

internal fun TestTalkbackNode.releasePtt(sessionId: String) {
    runtime.releasePtt(sessionId)
}

internal fun connectGroupAnchorIce(
    anchor: TestTalkbackNode,
    peerM02: TestTalkbackNode,
    peerM03: TestTalkbackNode,
    channelId: String,
    anchorModuleId: String = "M01"
) {
    peerM02.runtime.simulateRemoteIceState(anchorModuleId, "CONNECTED")
    peerM03.runtime.simulateRemoteIceState(anchorModuleId, "CONNECTED")
    anchor.runtime.simulateRemoteIceState("M02", "CONNECTED")
    anchor.runtime.simulateRemoteIceState("M03", "CONNECTED")
    Thread.sleep(200L)
    listOf(anchor, peerM02, peerM03).forEach { it.runtime.testSeedAuthorityDigestForChannel(channelId) }
    anchor.runtime.testRebroadcastHello()
    Thread.sleep(300L)
}

/** ADR-0016: complete host MEETING_START predicate in stub ICE tests. */
internal fun connectConferenceHostIce(
    host: TestTalkbackNode,
    vararg participants: TestTalkbackNode,
    hostModuleId: String = "M01"
) {
    participants.forEach { participant ->
        val peerId = participant.moduleId.value
        host.runtime.simulateRemoteIceState(peerId, "CONNECTED")
        participant.runtime.simulateRemoteIceState(hostModuleId, "CONNECTED")
    }
    Thread.sleep(300L)
}
