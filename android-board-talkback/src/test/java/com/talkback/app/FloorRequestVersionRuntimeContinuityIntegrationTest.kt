package com.talkback.app

import com.talkback.core.model.FloorPayload
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalType
import com.talkback.core.ptt.PttState
import com.talkback.core.ptt.ReservedSegmentFloorRequestVersionSource
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.session.TalkbackSession
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.webrtc.SessionMediaRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorRequestVersionRuntimeContinuityIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val ns = mutableListOf<TestTalkbackNode>()
    private lateinit var sid: String
    private val ch = "CH-F133-V01"
    private lateinit var versionSource: ReservedSegmentFloorRequestVersionSource

    @Before
    fun resetVersionSource() {
        TestTalkbackNode.resetSharedFloorRequestVersionSourceForTest()
        FloorRequestVersionSources.resetProductionForTest()
        versionSource = TestTalkbackNode.sharedFloorRequestVersionSourceForTest()
    }

    @After
    fun tearDown() {
        hub.intercept = null
        ns.forEach { it.stop() }
        ns.clear()
        TestTalkbackNode.resetSharedFloorRequestVersionSourceForTest()
        FloorRequestVersionSources.resetProductionForTest()
    }

    private fun start(count: Int = 3, source: com.talkback.core.ptt.FloorRequestVersionSource = versionSource) {
        val ids = (1..count).map { ModuleId("M0$it") }
        val peers = TestTalkbackNode.allPeers(*ids.mapIndexed { i, m -> m to (50301 + i) }.toTypedArray())
        ids.forEachIndexed { i, m ->
            ns += TestTalkbackNode(
                RuntimeEnvironment.getApplication(),
                m,
                50301 + i,
                hub,
                peers,
                heartbeatIntervalMs = 450,
                cleanupIntervalMs = 650,
                floorRequestVersionSource = source,
            )
        }
        ns.forEach { it.start() }
    }

    private val initialInvites = LinkedBlockingQueue<com.talkback.core.model.GroupSessionPayload>()

    private fun call() {
        hub.intercept = { target, msg, sender ->
            if (target.port == ns[2].port && sender.localPort == ns[0].port && msg.type == SignalType.GROUP_INVITE) {
                com.talkback.core.model.GroupSessionPayload.decode(msg.payload)
                    ?.takeIf { it.admissionId != null && it.sdp.isNotBlank() }
                    ?.let { initialInvites.offer(it) }
            }
            false
        }
        val host = ns[0]
        host.runtime.configureChannelMembership(ch, ns.map { it.moduleId.value })
        sid = requireNotNull(
            host.runtime.groupCall(
                host.localEndpoint,
                ns.drop(1).map { it.localEndpoint },
                ch,
            ),
        )
        ns.drop(1).forEach { peer ->
            assertTrue(
                "${peer.moduleId.value} invite accepted",
                peer.waitForLog(timeoutMs = 10_000L) { it.contains("invite accepted") },
            )
        }
    }

    private fun coord(i: Int): TalkbackCoordinator {
        val field = TalkbackRuntime::class.java.getDeclaredField("coordinator")
        field.isAccessible = true
        return field.get(ns[i].runtime) as TalkbackCoordinator
    }

    private fun mediaRegistry(i: Int): SessionMediaRegistry {
        val field = TalkbackCoordinator::class.java.getDeclaredField("mediaRegistry")
        field.isAccessible = true
        return field.get(coord(i)) as SessionMediaRegistry
    }

    private fun <T> read(i: Int, f: (TalkbackSession) -> T): T? {
        val c = coord(i)
        val block: () -> T? = {
            val sessionsField =
                TalkbackCoordinator::class.java.getDeclaredField("sessions").apply { isAccessible = true }
            val sessions = sessionsField.get(c) as Map<*, *>
            (sessions[sid] as? TalkbackSession)?.let(f)
        }
        return TalkbackCoordinator::class.java.getDeclaredMethod(
            "runOnCoordinatorSync",
            Function0::class.java,
        ).apply { isAccessible = true }.invoke(c, block) as T?
    }

    private fun active(i: Int) =
        read(i) { it.localGroupFloorAdmission.state == LocalFloorAdmissionState.ACTIVE } == true

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    private fun maintainMesh() {
        ns.forEach { it.runtime.testConfigureSplitGroupAuthority(ch, "M01", "M02") }
        ns.forEach { it.refreshDiscovery() }
        ns.forEach { it.runtime.reconcileGroupMeshSync(ch) }
        ns.forEach { node ->
            ns.filter { it != node }.forEach { peer ->
                node.runtime.simulateRemoteIceState(peer.moduleId.value, "CONNECTED")
            }
        }
        ns.forEach { it.runtime.testRebroadcastHello() }
        Thread.sleep(150)
    }

    private fun readyMesh(source: com.talkback.core.ptt.FloorRequestVersionSource = versionSource) {
        start(3, source)
        call()
        hub.intercept = null
        assertTrue(
            waitFor(8_000) {
                ns.forEach { it.runtime.reconcileGroupMeshSync(ch) }
                ns.indices.all { active(it) }
            },
        )
        ns.forEach { it.runtime.testForceGroupAnchorTopology(ch) }
        connectGroupAnchorIce(ns[0], ns[1], ns[2], ch)
        maintainMesh()
        assertTrue(ns[2].runtime.testGroupFloorControlObserved(sid))
    }

    private fun floorReleasedOnAuthorityAndRequester(): Boolean =
        read(2) { it.floor.owner() == null } == true && read(1) { it.floor.owner() == null } == true

    private fun m03TalkOnce(round: Int) {
        ns[2].pressPtt(sid)
        val captureReady =
            waitFor(4_000) {
                ns[2].runtime.testIsSessionCapturing(sid) &&
                    read(2) { it.ptt.state } == PttState.TALK
            }
        if (!captureReady) {
            println(
                "V07_DIAG round=$round m03Capture=false " +
                    "capturing=${ns[2].runtime.testIsSessionCapturing(sid)} " +
                    "ptt=${read(2) { it.ptt.state }} " +
                    "floorOwner=${read(2) { it.floor.owner()?.moduleId?.value }} " +
                    "floorObserved=${ns[2].runtime.testGroupFloorControlObserved(sid)}",
            )
            ns.forEachIndexed { idx, node ->
                println(
                    "V07_DIAG node=${node.moduleId.value} logsTail=" +
                        node.snapshotLogs().takeLast(8),
                )
            }
        }
        assertTrue("M03 round $round capture", captureReady)
        ns[2].releasePtt(sid)
        assertTrue(
            "M03 round $round release",
            waitFor(4_000) { floorReleasedOnAuthorityAndRequester() },
        )
    }

    private fun lastM02GrantVersionFor(requesterKey: String): Long {
        val msg =
            ns[1].snapshotLogs().last {
                it.contains("TRY_GRANT ") &&
                    it.contains("requester=$requesterKey ") &&
                    it.contains("result=GRANTED")
            }
        return msg.substringAfter("requestVersion=").substringBefore(" ").toLong()
    }

    private fun ensureM03AnchorTransmitReady() {
        for (peer in listOf("M01", "M02")) {
            val ready = CompletableFuture<Boolean>()
            read(2) {
                mediaRegistry(2).requestGroupEngine(peer, sid, { ready.complete(true) }, { ready.complete(false) })
                true
            }
            assertTrue("$peer stub engine", ready.get(4, TimeUnit.SECONDS))
            assertTrue(coord(2).testHasGroupEngine(peer))
            ns[2].runtime.simulateRemoteIceState(peer, "CONNECTED")
        }
        assertTrue(
            waitFor(8_500) {
                ns.forEach { it.runtime.testRebroadcastHello() }
                ns[2].runtime.reconcileGroupMeshSync(ch)
                ns[2].runtime.isChannelMediaReady(ch) && ns[2].runtime.testGroupFloorControlObserved(sid)
            },
        )
    }

    private fun rejoinM03AfterRuntimeRecreate(
        admissionId: String,
        floorVersions: com.talkback.core.ptt.FloorRequestVersionSource,
    ) {
        val old = ns[2]
        val m03Before = coord(2)
        // Replay M01's admission-bearing invitation into the fresh runtime.
        // The baseline reconnect path only sends a media invite from M02.
        val invite = requireNotNull(initialInvites.poll())
        assertEquals(admissionId, invite.admissionId)
        old.stop()
        val peers = TestTalkbackNode.allPeers(*ns.map { it.moduleId to it.port }.toTypedArray())
        ns[2] =
            TestTalkbackNode(
                RuntimeEnvironment.getApplication(),
                old.moduleId,
                old.port,
                hub,
                peers,
                heartbeatIntervalMs = 450,
                cleanupIntervalMs = 650,
                floorRequestVersionSource = floorVersions,
            )
        ns[2].start()
        ns.forEach { it.replaceDiscoveryPeers(peers); it.refreshDiscovery() }
        ns[2].runtime.configureChannelMembership(ch, ns.map { it.moduleId.value })
        val msg = com.talkback.core.model.SignalEnvelope(
            type = SignalType.GROUP_INVITE,
            from = ns[0].localEndpoint,
            to = ns[2].localEndpoint,
            sessionId = sid,
            timestampMs = System.currentTimeMillis(),
            payload = invite.copy(floorAuthorityModuleId = "M02").encode(),
            nonce = java.util.UUID.randomUUID().toString(),
            signature = "",
        )
        val signed = msg.copy(signature = com.talkback.core.security.SignalSecurity.sign(msg, "test-secret"))
        ns[2].channel.deliver(signed, TestTalkbackNode.peerTarget(ns[0].port))
        assertTrue("M01 invite", ns[2].waitForLog { it.contains("invite accepted") })
        for (i in listOf(1, 0)) {
            ns[i].runtime.simulateRemoteIceState("M03", "DISCONNECTED")
            ns[i].runtime.testTriggerGroupMeshReconnect(sid, "M03")
        }
        assertTrue(
            waitFor(9_000) {
                ns.forEach { it.runtime.reconcileGroupMeshSync(ch) }
                active(2) &&
                    ns[2].runtime.testActiveAdmissionId(sid, "M03") == admissionId &&
                    ns[1].runtime.testActiveAdmissionId(sid, "M03") == admissionId
            },
        )
        ns.forEach { node ->
            ns.filter { it != node }.forEach { peer ->
                node.runtime.simulateRemoteIceState(peer.moduleId.value, "CONNECTED")
            }
        }
        assertTrue(waitFor(3_000) { ns[2].runtime.testGroupFloorControlObserved(sid) })
        assertNotEquals(m03Before, coord(2))
        ensureM03AnchorTransmitReady()
        // The in-memory endpoint keeps its address across the runtime swap.
        // Supply the return route separately from M02's unchanged floor state.
        read(1) {
            it.remotePeersByModule["M03"] = TestTalkbackNode.peerTarget(ns[2].port)
        }
    }

    @Test
    fun v02_v03_v04_withdrawalAndLateMessagesAcrossRuntimeRecreate() {
        val source = FloorRequestVersionSources.production(RuntimeEnvironment.getApplication())
        readyMesh(source)
        val auth = coord(1)
        val id = requireNotNull(ns[1].runtime.testActiveAdmissionId(sid, "M03"))
        val key = ns[2].localEndpoint.key
        val oldRequests = LinkedBlockingQueue<() -> Unit>()
        val oldCancels = LinkedBlockingQueue<() -> Unit>()
        var deferCancel = false
        hub.intercept = { p, m, c ->
            if (p.port == 50302 && m.from.key == key && m.type == SignalType.FLOOR_REQUEST) {
                oldRequests.add { hub.deliver(p, m, c) }
                true
            } else if (
                p.port == 50302 &&
                m.from.key == key &&
                m.type == SignalType.FLOOR_REQUEST_CANCEL &&
                deferCancel
            ) {
                oldCancels.add { hub.deliver(p, m, c) }
                true
            } else {
                false
            }
        }
        ns[2].pressPtt(sid)
        val delayedRequest = requireNotNull(oldRequests.poll(1, TimeUnit.SECONDS))
        val old1 = requireNotNull(ns[2].runtime.testPendingFloorRequestVersion(sid))
        ns[2].releasePtt(sid)
        assertTrue(ns[1].waitForLog { "FLOOR_REQUEST_CANCEL " in it && "version=$old1 " in it })
        deferCancel = true
        ns[2].pressPtt(sid)
        val old2 = requireNotNull(ns[2].runtime.testPendingFloorRequestVersion(sid))
        ns[2].releasePtt(sid)
        val lateCancel = requireNotNull(oldCancels.poll(1, TimeUnit.SECONDS))
        hub.intercept = null
        rejoinM03AfterRuntimeRecreate(id, source)
        assertSame(auth, coord(1))
        val mark = ns[1].snapshotLogs().size
        delayedRequest()
        assertTrue(
            "old request withheld",
            ns[1].waitForLogSince(mark, 2_000L) { "INTENT_WITHDRAWN" in it && "version=$old1" in it },
        )
        assertTrue(floorReleasedOnAuthorityAndRequester())
        ns[2].pressPtt(sid)
        assertTrue("new capture", waitFor(3_500) { ns[2].runtime.testIsSessionCapturing(sid) })
        val fresh = lastM02GrantVersionFor(key)
        assertTrue(fresh > old2 && old2 > old1)
        lateCancel()
        assertTrue(
            "late cancel received",
            ns[1].waitForLogSince(mark, 2_000L) { "FLOOR_REQUEST_CANCEL " in it && "version=$old2 " in it },
        )
        assertEquals(key, read(1) { it.floor.owner()?.key })
        assertTrue(ns[2].runtime.testIsSessionCapturing(sid))
        ns[2].releasePtt(sid)
        assertTrue(waitFor(2_000) { floorReleasedOnAuthorityAndRequester() })
    }

    @Test
    fun v06_floorRetryReusesSameRequestVersion() {
        val source = FloorRequestVersionSources.production(RuntimeEnvironment.getApplication())
        readyMesh(source)
        val q = LinkedBlockingQueue<FloorPayload>()
        val dropped = AtomicInteger()
        hub.intercept = { p, m, c ->
            if (p.port == 50302 && m.from.key == ns[2].localEndpoint.key && m.type == SignalType.FLOOR_REQUEST) {
                q.add(FloorPayload.decode(m.payload))
                dropped.incrementAndGet() == 1
            } else {
                false
            }
        }
        ns[2].pressPtt(sid)
        val a = requireNotNull(q.poll(1, TimeUnit.SECONDS))
        val b = requireNotNull(q.poll(4, TimeUnit.SECONDS))
        assertEquals(a.floorVersion, b.floorVersion)
        assertEquals(a.floorEpoch, b.floorEpoch)
        assertNotNull(a.admissionId)
        assertEquals(a.admissionId, b.admissionId)
        assertEquals(a.priority, b.priority)
        assertTrue(waitFor(3_500) { ns[2].runtime.testIsSessionCapturing(sid) })
        assertEquals(a.floorVersion, lastM02GrantVersionFor(ns[2].localEndpoint.key))
        ns[2].releasePtt(sid)
    }

    @Test
    fun v01_thirteenSequentialGrants_sameCoordinator_keepsMonotonicVersions() {
        readyMesh()
        val admissionBefore = ns[2].runtime.testActiveAdmissionId(sid, "M03")
        assertNotNull(admissionBefore)
        val m02CoordinatorBefore = coord(1)
        val m03CoordinatorBefore = coord(2)
        val requesterKey = ns[2].localEndpoint.key

        repeat(12) { round -> m03TalkOnce(round + 1) }

        assertSame(m02CoordinatorBefore, coord(1))
        assertSame(m03CoordinatorBefore, coord(2))
        val prevVersion = lastM02GrantVersionFor(requesterKey)

        val m02LogMark = synchronized(ns[1].logs) { ns[1].logs.size }
        m03TalkOnce(13)
        val grant =
            ns[1].snapshotLogs().drop(m02LogMark).first {
                it.contains("TRY_GRANT ") &&
                    it.contains("requester=$requesterKey ") &&
                    it.contains("result=GRANTED")
            }
        val newVersion = grant.substringAfter("requestVersion=").substringBefore(" ").toLong()
        assertTrue(newVersion > prevVersion)
        assertEquals(admissionBefore, ns[2].runtime.testActiveAdmissionId(sid, "M03"))
        assertTrue(ns[1].snapshotLogs().drop(m02LogMark).none { it.contains("reason=STALE_REQUEST") })
    }

    @Test
    fun v07_runtimeRecreate_sameAdmission_realFirstPressPttGrants() {
        val context = RuntimeEnvironment.getApplication()
        val productionAllocator =
            FloorRequestVersionSources.createSharedPreferencesSource(
                context,
                "f133-v07-${System.nanoTime()}",
            )
        readyMesh(productionAllocator)
        val m02Authority = coord(1)
        val m03CoordinatorBefore = coord(2)
        val admissionId = requireNotNull(ns[2].runtime.testActiveAdmissionId(sid, "M03"))
        assertEquals(admissionId, ns[1].runtime.testActiveAdmissionId(sid, "M03"))
        val requesterKey = ns[2].localEndpoint.key

        repeat(12) { round -> m03TalkOnce(round + 1) }
        val prevVersion = lastM02GrantVersionFor(requesterKey)

        rejoinM03AfterRuntimeRecreate(admissionId, productionAllocator)
        assertNotEquals(m03CoordinatorBefore, coord(2))
        assertSame(m02Authority, coord(1))

        val m02LogMark = synchronized(ns[1].logs) { ns[1].logs.size }
        m03TalkOnce(13)
        val grant =
            ns[1].snapshotLogs().drop(m02LogMark).first {
                it.contains("TRY_GRANT ") &&
                    it.contains("requester=$requesterKey ") &&
                    it.contains("result=GRANTED")
            }
        val newVersion = grant.substringAfter("requestVersion=").substringBefore(" ").toLong()
        assertTrue(newVersion > prevVersion)
        assertEquals(admissionId, ns[2].runtime.testActiveAdmissionId(sid, "M03"))
    }
}