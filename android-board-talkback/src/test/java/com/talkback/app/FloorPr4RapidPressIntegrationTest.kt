package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.ptt.PttState
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.session.TalkbackSession
import com.talkback.core.signaling.InMemorySignalingHub
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Mirrors [com.talkback.appprod.ui.TalkViewModel] PTT press lifecycle (generation + lock-outside-wait).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorPr4RapidPressIntegrationTest {
    val hub = InMemorySignalingHub()
    val ns = mutableListOf<TestTalkbackNode>()
    lateinit var sid: String
    val ch = "G-A12"

    fun start(n: Int) {
        val ids = (1..n).map { ModuleId("M0$it") }
        val peers = TestTalkbackNode.allPeers(*ids.mapIndexed { i, m -> m to (50301 + i) }.toTypedArray())
        ids.forEachIndexed { i, m ->
            ns.add(
                TestTalkbackNode(
                    RuntimeEnvironment.getApplication(),
                    m,
                    50301 + i,
                    hub,
                    peers,
                    heartbeatIntervalMs = 450,
                    cleanupIntervalMs = 650,
                ),
            )
        }
        ns.forEach { it.start() }
    }

    fun call(host: Int = 0) {
        val h = ns[host]
        h.runtime.configureChannelMembership(ch, ns.map { it.moduleId.value })
        sid = requireNotNull(h.runtime.groupCall(h.localEndpoint, ns.filter { it != h }.map { it.localEndpoint }, ch))
    }

    @After
    fun stop() {
        hub.intercept = null
        ns.forEach { it.stop() }
    }

    fun coord(i: Int) =
        TalkbackRuntime::class.java.getDeclaredField("coordinator").apply { isAccessible = true }
            .get(ns[i].runtime) as TalkbackCoordinator

    fun <T> read(i: Int, f: (TalkbackSession) -> T): T? {
        val c = coord(i)
        val block: () -> T? = {
            val m =
                TalkbackCoordinator::class.java.getDeclaredField("sessions").apply { isAccessible = true }
                    .get(c) as Map<*, *>
            (m[sid] as? TalkbackSession)?.let(f)
        }
        return TalkbackCoordinator::class.java.getDeclaredMethod(
            "runOnCoordinatorSync",
            Function0::class.java,
        ).apply { isAccessible = true }.invoke(c, block) as T?
    }

    fun active(i: Int) = read(i) { it.localGroupFloorAdmission.state == LocalFloorAdmissionState.ACTIVE } == true

    fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val d = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < d)
        return false
    }

    fun ready() {
        start(3)
        call()
        assertTrue(waitFor(6500) { ns.forEach { it.runtime.reconcileGroupMeshSync(ch) }; ns.indices.all { active(it) } })
        ns.forEach { it.runtime.testForceGroupAnchorTopology(ch) }
        connectGroupAnchorIce(ns[0], ns[1], ns[2], ch)
        ns.forEach { n -> ns.filter { it != n }.forEach { n.runtime.simulateRemoteIceState(it.moduleId.value, "CONNECTED") } }
    }

    private sealed class HarnessDownResult
    private data object HarnessOk : HarnessDownResult()
    private data object HarnessConnecting : HarnessDownResult()

    private class UiConfig {
        val moduleId = "M03"
        val endpointId = "E01"
        val localPriority = EndpointPriority.DISPATCH
        val defaultChannelId = "G-A12"
        fun isConferenceMode() = false
    }

    private class RuntimeBridge(val rt: TalkbackRuntime) {
        var releaseCalls = 0
        fun activeChannelSession(c: UiConfig) = rt.sessionSnapshotForChannel(c.defaultChannelId)
        fun clearConferencePttCooldown(channelId: String) = Unit
        fun prioritizeNextMeshCall() = Unit
        fun refreshStaleGroupSession(channelId: String) = Unit
        fun ensureChannelSession(c: UiConfig) = Unit
        fun isChannelMediaReady(c: UiConfig) = true
        fun pressPtt(sessionId: String) = rt.pressPtt(sessionId, EndpointPriority.DISPATCH)
        fun releasePtt(sessionId: String) {
            releaseCalls++
            rt.releasePtt(sessionId)
        }
    }

    private class ViewModelHarness(val bridge: RuntimeBridge) {
        private val manager get() = bridge
        private val configStore = UiConfig()
        private val pttMutex = Mutex()
        @Volatile private var armedPttSessionId: String? = null
        @Volatile private var pttInteractionGeneration = 0L

        suspend fun onPttDown(): HarnessDownResult {
            val phase =
                pttMutex.withLock {
                    val config = configStore
                    val localKey =
                        EndpointAddress(ModuleId(config.moduleId), EndpointId(config.endpointId)).key
                    val before =
                        manager.activeChannelSession(config) ?: return@withLock HarnessImmediate(HarnessOk)
                    val sessionId = before.sessionId
                    val ready = manager.isChannelMediaReady(config)
                    manager.pressPtt(sessionId)
                    val after =
                        manager.activeChannelSession(config) ?: return@withLock HarnessImmediate(HarnessOk)
                    when (after.localPttState) {
                        PttState.REQUEST_FLOOR -> {
                            armedPttSessionId = sessionId
                            HarnessAwait(
                                interactionGen = pttInteractionGeneration,
                                sessionId = sessionId,
                                localKey = localKey,
                                mediaReady = ready,
                            )
                        }
                        else -> {
                            armedPttSessionId = sessionId
                            HarnessImmediate(if (ready) HarnessOk else HarnessConnecting)
                        }
                    }
                }
            return when (phase) {
                is HarnessImmediate -> phase.result
                is HarnessAwait -> {
                    awaitFloorDecision(phase.localKey)
                    pttMutex.withLock {
                        if (phase.interactionGen != pttInteractionGeneration) {
                            return HarnessOk
                        }
                        armedPttSessionId = phase.sessionId
                        if (phase.mediaReady) HarnessOk else HarnessConnecting
                    }
                }
            }
        }

        suspend fun onPttUp() =
            pttMutex.withLock {
                pttInteractionGeneration++
                val sessionId = armedPttSessionId ?: manager.activeChannelSession(configStore)?.sessionId
                armedPttSessionId = null
                if (sessionId != null) {
                    manager.releasePtt(sessionId)
                }
            }

        private suspend fun awaitFloorDecision(localKey: String, timeoutMs: Long = 500L) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                delay(30L)
                val session = manager.activeChannelSession(configStore) ?: return
                when (session.localPttState) {
                    PttState.TALK -> return
                    PttState.IDLE -> return
                    else -> Unit
                }
            }
        }

        private sealed class HarnessPhase
        private data class HarnessImmediate(val result: HarnessDownResult) : HarnessPhase()
        private data class HarnessAwait(
            val interactionGen: Long,
            val sessionId: String,
            val localKey: String,
            val mediaReady: Boolean,
        ) : HarnessPhase()
    }

    @Test
    fun rapidPress_secondHoldSurvivesStaleAwaitCoroutine() =
        runBlocking {
            ready()
            val node = ns[2]
            node.runtime.upsertLocalEndpoint(node.localEndpoint.endpointId, "Dispatch", true, EndpointPriority.DISPATCH)
            Thread.sleep(180)
            val ui = ViewModelHarness(RuntimeBridge(node.runtime))
            val captured = LinkedBlockingQueue<SignalEnvelope>()
            hub.intercept = { p, m, _ ->
                p.port == 50301 && m.type == SignalType.FLOOR_REQUEST && captured.add(m)
            }
            val first = async(start = CoroutineStart.UNDISPATCHED) { ui.onPttDown() }
            assertNotNull(captured.poll(800, TimeUnit.MILLISECONDS))
            assertFalse(first.isCompleted)
            ui.onPttUp()
            assertEquals(1, ui.bridge.releaseCalls)
            assertNull(read(2) { it.floorOwner.pendingRequest() })
            hub.intercept = null
            val second = async(start = CoroutineStart.UNDISPATCHED) { ui.onPttDown() }
            assertTrue(waitFor(1500) { node.runtime.testIsSessionCapturing(sid) })
            first.await()
            second.await()
            Thread.sleep(70)
            assertTrue(node.runtime.testIsSessionCapturing(sid))
            assertEquals(1, ui.bridge.releaseCalls)
            ui.onPttUp()
        }
}