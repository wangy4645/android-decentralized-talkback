package com.talkback.app

import com.talkback.core.model.ConferenceJoinIntent
import com.talkback.core.model.ConferenceRejoinPayload
import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.security.SignalSecurity
import com.talkback.core.session.ChannelMode
import com.talkback.core.session.ConferenceRuntimePhase
import com.talkback.core.session.SessionType
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.signaling.PeerTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ConferenceCancelRejoinTest {
    private val m01 = ModuleId("M01")
    private val m02 = ModuleId("M02")
    private val m03 = ModuleId("M03")
    private val hub = InMemorySignalingHub()
    private lateinit var nodeM01: TestTalkbackNode
    private lateinit var nodeM02: TestTalkbackNode
    private lateinit var nodeM03: TestTalkbackNode

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val peers = TestTalkbackNode.allPeers(
            m01 to 51001,
            m02 to 51002,
            m03 to 51003,
        )
        nodeM01 = TestTalkbackNode(context, m01, 51001, hub, peers)
        nodeM02 = TestTalkbackNode(context, m02, 51002, hub, peers)
        nodeM03 = TestTalkbackNode(context, m03, 51003, hub, peers)
        nodeM01.start()
        nodeM02.start()
        nodeM03.start()
    }

    @After
    fun tearDown() {
        nodeM01.stop()
        nodeM02.stop()
        nodeM03.stop()
    }

    private fun signedEnvelope(
        type: SignalType,
        from: EndpointAddress,
        to: EndpointAddress,
        sessionId: String,
        payload: String,
    ): SignalEnvelope {
        val unsigned = SignalEnvelope(
            type = type,
            from = from,
            to = to,
            sessionId = sessionId,
            timestampMs = System.currentTimeMillis(),
            payload = payload,
            nonce = UUID.randomUUID().toString(),
            signature = "",
        )
        return unsigned.copy(signature = SignalSecurity.sign(unsigned, "test-secret"))
    }

    private fun conferenceSessions(node: TestTalkbackNode): List<TalkbackSessionSnapshot> =
        node.runtime.sessionSnapshots().filter { it.type == SessionType.CONFERENCE }

    @Test
    fun cancelWithoutSnapshotOrAccept_preservesActiveHint_andAllowsSubsequentUserRejoin() {
        val channelId = "CH-CANCEL-NO-SNAP"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(nodeM02.waitForLog { it.contains("Conference invite accepted") })
        assertTrue(
            nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") }
        )
        assertNotNull(nodeM03.runtime.pendingConferenceInvite(channelId))
        assertTrue(conferenceSessions(nodeM03).isEmpty())
        Thread.sleep(300L)

        // Cancel before accept (no conference control snapshot, never accepted).
        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )

        assertNull(nodeM03.runtime.pendingConferenceInvite(channelId))
        assertTrue(conferenceSessions(nodeM03).isEmpty())
        assertFalse(
            "Cancel must not leave pendingRejoin / Reconnecting spinner active",
            nodeM03.runtime.isConferenceRejoinInProgress(channelId),
        )
        val hint = nodeM03.runtime.rejoinableConference(channelId)
        assertNotNull("Active meeting hint must remain for Tap to Join", hint)
        assertEquals(hostSessionId, hint?.hostSessionId)
        assertEquals("M01", hint?.hostModuleId)

        // Tap to Join again: dispatches USER_REJOIN and silently joins the host conference.
        val m03Mark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        val sent = nodeM03.runtime.sendConferenceRejoin(
            channelId = channelId,
            authority = nodeM01.localEndpoint,
            hostSessionId = hostSessionId,
        )
        assertTrue("Second join must dispatch USER_REJOIN", sent)
        val m03Accepted = nodeM03.waitForLogSince(m03Mark, timeoutMs = 8_000L) {
            it.contains("Conference invite accepted ch=$channelId")
        }
        val m01Snap = synchronized(nodeM01.logs) {
            nodeM01.logs.filterNot { it.contains("HELLO") || it.contains("LATE_PEER") || it.contains("GROUP_DIGEST") }.takeLast(20)
        }
        val m03Snap = synchronized(nodeM03.logs) {
            nodeM03.logs.drop(m03Mark).filterNot { it.contains("HELLO") || it.contains("LATE_PEER") }.takeLast(20)
        }
        assertTrue(
            "M03 did not accept rejoin invite. M01=$m01Snap M03=$m03Snap",
            m03Accepted,
        )
        assertTrue(conferenceSessions(nodeM03).any { it.sessionId == hostSessionId })
        assertFalse(nodeM03.runtime.isConferenceRejoinInProgress(channelId))
    }

    @Test
    fun cancelWhileWaitingForEngine_secondJoinCompletesSameMeetingDespiteLateCallback() {
        val channelId = "CH-CANCEL-ENGINE-WAIT"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)
        nodeM03.runtime.testHoldConferenceAcceptEngine(true)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(
            nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") }
        )
        assertTrue(nodeM03.runtime.acceptPendingConferenceInvite(channelId))
        assertTrue(
            "First accept must stop on the engine callback",
            waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 1 },
        )
        assertTrue(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertEquals(ConferenceRuntimePhase.IDLE, conferencePhase(nodeM03, hostSessionId))
        assertFalse(
            nodeM03.hasLog { it.contains("Conference invite accepted ch=$channelId") }
        )

        val cancelMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )
        assertTrue(
            nodeM03.waitForLogSince(cancelMark) {
                it.contains("CONFERENCE_JOIN_CANCEL_BEFORE_ACCEPT") &&
                    it.contains(hostSessionId)
            }
        )
        assertFalse(
            "Cancelling an unaccepted join must not announce member leave",
            nodeM03.hasLog { it.contains("GROUP_LEAVE_REQUESTED session=$hostSessionId") },
        )
        assertFalse(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))
        val hint = nodeM03.runtime.rejoinableConference(channelId)
        assertEquals(hostSessionId, hint?.hostSessionId)
        assertFalse(nodeM03.runtime.isConferenceRejoinInProgress(channelId))

        val sent = nodeM03.runtime.sendConferenceRejoin(
            channelId = channelId,
            authority = nodeM01.localEndpoint,
            hostSessionId = hostSessionId,
        )
        assertTrue(sent)
        assertTrue(
            "Host must re-invite the same meeting into a new local accept attempt",
            waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 2 },
        )
        assertTrue(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertEquals(ConferenceRuntimePhase.IDLE, conferencePhase(nodeM03, hostSessionId))

        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceAcceptEngine())
        assertEquals(
            "Late engine callback from the cancelled attempt must not accept the new attempt",
            ConferenceRuntimePhase.IDLE,
            conferencePhase(nodeM03, hostSessionId),
        )
        assertFalse(
            nodeM03.hasLog { it.contains("GROUP_ACCEPT_HANDOFF session=$hostSessionId") }
        )
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))

        val acceptMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceAcceptEngine())
        assertTrue(
            nodeM03.waitForLogSince(acceptMark, timeoutMs = 8_000L) {
                it.contains("Conference invite accepted ch=$channelId")
            }
        )
        assertTrue(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertTrue(conferencePhase(nodeM03, hostSessionId) != ConferenceRuntimePhase.IDLE)
        assertFalse(nodeM03.runtime.isConferenceRejoinInProgress(channelId))
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))
        assertTrue(
            nodeM03.hasLog {
                it.contains("GROUP_ACCEPT_HANDOFF session=$hostSessionId") &&
                    it.contains("result=SUCCESS")
            }
        )
    }

    @Test
    fun secondJoinWhilePriorEngineReleaseInFlight_rejoinsSameMeetingWhenReleaseCompletes() {
        val channelId = "CH-ACCEPT-DURING-RELEASE"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)
        nodeM03.runtime.testHoldConferenceAcceptEngine(true)
        nodeM03.runtime.testHoldConferenceMediaRelease(true)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(
            nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") }
        )
        assertTrue(nodeM03.runtime.acceptPendingConferenceInvite(channelId))
        assertTrue(waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 1 })

        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )
        assertTrue(
            "Cancel must leave the previous peer engine release unfinished",
            waitUntil { nodeM03.runtime.testConferenceReleaseInFlight("M01") },
        )

        assertTrue(
            nodeM03.runtime.sendConferenceRejoin(
                channelId = channelId,
                authority = nodeM01.localEndpoint,
                hostSessionId = hostSessionId,
            )
        )
        assertTrue(waitUntil { nodeM03.runtime.testHasConferenceSession(hostSessionId) })
        assertTrue(nodeM03.runtime.testConferenceReleaseInFlight("M01"))
        assertEquals(ConferenceRuntimePhase.IDLE, conferencePhase(nodeM03, hostSessionId))
        assertEquals(1, nodeM03.runtime.testHeldConferenceAcceptEngineCount())

        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceMediaRelease())
        assertTrue(
            "Second accept must resume after the previous release completes",
            waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 2 },
        )
        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceAcceptEngine())
        assertEquals(ConferenceRuntimePhase.IDLE, conferencePhase(nodeM03, hostSessionId))

        val readyMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceAcceptEngine())
        assertTrue(
            nodeM03.waitForLogSince(readyMark, timeoutMs = 8_000L) {
                it.contains("GROUP_ACCEPT_HANDOFF session=$hostSessionId") &&
                    it.contains("result=SUCCESS")
            }
        )
        assertTrue(
            nodeM03.waitForLogSince(readyMark, timeoutMs = 8_000L) {
                it.contains("Conference invite accepted ch=$channelId")
            }
        )
        assertTrue(waitUntil {
            val phase = conferencePhase(nodeM03, hostSessionId)
            phase != null && phase != ConferenceRuntimePhase.IDLE
        })
        assertTrue(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))
    }

    @Test
    fun watchdogThenLateReleaseSuccess_failsWaitingJoinOnce_andAllowsRetry() {
        val channelId = "CH-WATCHDOG-LATE-RELEASE"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)
        nodeM03.runtime.testHoldConferenceAcceptEngine(true)
        nodeM03.runtime.testHoldConferenceMediaRelease(true)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(
            nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") }
        )
        assertTrue(nodeM03.runtime.acceptPendingConferenceInvite(channelId))
        assertTrue(waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 1 })

        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )
        assertTrue(waitUntil { nodeM03.runtime.testConferenceReleaseInFlight("M01") })
        assertTrue(
            nodeM03.runtime.sendConferenceRejoin(
                channelId = channelId,
                authority = nodeM01.localEndpoint,
                hostSessionId = hostSessionId,
            )
        )
        assertTrue(waitUntil { nodeM03.runtime.testHasConferenceSession(hostSessionId) })
        assertEquals(ChannelMode.CONFERENCE, nodeM03.runtime.channelMode(channelId))
        assertEquals(1, nodeM03.runtime.testHeldConferenceAcceptEngineCount())

        val failedMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        assertTrue(nodeM03.runtime.testFireReleaseWatchdog("M01"))
        assertTrue(
            nodeM03.waitForLogSince(failedMark, timeoutMs = 8_000L) {
                it.contains("CONFERENCE_ACCEPT_PROVISION_FAILED_BEFORE_ACCEPT") &&
                    it.contains(hostSessionId) &&
                    it.contains("hintKept=true")
            }
        )
        assertFalse(nodeM03.runtime.isConferenceRejoinInProgress(channelId))
        assertFalse(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertEquals(ChannelMode.IDLE, nodeM03.runtime.channelMode(channelId))
        assertEquals(hostSessionId, nodeM03.runtime.rejoinableConference(channelId)?.hostSessionId)
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))
        assertFalse(
            nodeM03.hasLog {
                it.contains("GROUP_ACCEPT_HANDOFF session=$hostSessionId") &&
                    it.contains("result=SUCCESS")
            }
        )
        assertFalse(
            nodeM03.hasLog { it.contains("GROUP_LEAVE_REQUESTED session=$hostSessionId") }
        )
        assertEquals(1, nodeM03.runtime.testHeldConferenceAcceptEngineCount())

        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceMediaRelease())
        assertFalse(
            "A late release success must not resume the join the watchdog already failed",
            waitUntil(timeoutMs = 1_500L) {
                nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 2
            },
        )
        assertEquals(
            1,
            synchronized(nodeM03.logs) {
                nodeM03.logs.count {
                    it.contains("CONFERENCE_ACCEPT_PROVISION_FAILED_BEFORE_ACCEPT") &&
                        it.contains(hostSessionId)
                }
            },
        )
        assertEquals(hostSessionId, nodeM03.runtime.rejoinableConference(channelId)?.hostSessionId)
        assertFalse(nodeM03.runtime.isConferenceRejoinInProgress(channelId))

        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceAcceptEngine())
        assertFalse(
            nodeM03.hasLog {
                it.contains("GROUP_ACCEPT_HANDOFF session=$hostSessionId") &&
                    it.contains("result=SUCCESS")
            }
        )

        assertTrue(
            nodeM03.runtime.sendConferenceRejoin(
                channelId = channelId,
                authority = nodeM01.localEndpoint,
                hostSessionId = hostSessionId,
            )
        )
        assertTrue(waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 1 })
        assertTrue(
            nodeM03.hasLog {
                it.contains("MEDIA_OWNERSHIP_RECOVERED") &&
                    it.contains("reason=conference_accept_retry")
            }
        )
        val retryMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceAcceptEngine())
        assertTrue(
            nodeM03.waitForLogSince(retryMark, timeoutMs = 8_000L) {
                it.contains("GROUP_ACCEPT_HANDOFF session=$hostSessionId") &&
                    it.contains("result=SUCCESS")
            }
        )
        assertTrue(waitUntil {
            val phase = conferencePhase(nodeM03, hostSessionId)
            phase != null && phase != ConferenceRuntimePhase.IDLE
        })
        assertTrue(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))
        assertEquals(
            1,
            synchronized(nodeM03.logs) {
                nodeM03.logs.count {
                    it.contains("CONFERENCE_ACCEPT_PROVISION_FAILED_BEFORE_ACCEPT") &&
                        it.contains(hostSessionId)
                }
            },
        )
    }

    @Test
    fun cancelAfterEligibilityBeforeEngineCreate_doesNotRegisterEngineOrAccept() {
        val channelId = "CH-CANCEL-BEFORE-PROVISION"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)
        nodeM03.runtime.testHoldConferenceAcceptEngine(true)
        nodeM03.runtime.testHoldConferenceMediaRelease(true)
        nodeM03.runtime.testHoldDeferredContinuationProvision(true)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(
            nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") }
        )
        assertTrue(nodeM03.runtime.acceptPendingConferenceInvite(channelId))
        assertTrue(waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 1 })

        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )
        assertTrue(waitUntil { nodeM03.runtime.testConferenceReleaseInFlight("M01") })
        assertTrue(
            nodeM03.runtime.sendConferenceRejoin(
                channelId = channelId,
                authority = nodeM01.localEndpoint,
                hostSessionId = hostSessionId,
            )
        )
        assertTrue(waitUntil { nodeM03.runtime.testHasConferenceSession(hostSessionId) })

        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceMediaRelease())
        assertTrue(
            "Eligibility must pass and park engine creation before cancel",
            waitUntil { nodeM03.runtime.testHeldDeferredContinuationCount() >= 1 },
        )
        assertNull(nodeM03.runtime.testMeshEngineScope("M01"))
        assertEquals(1, nodeM03.runtime.testHeldConferenceAcceptEngineCount())

        nodeM03.runtime.testHoldConferenceMediaRelease(false)
        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )
        assertTrue(nodeM03.runtime.testReleaseNextDeferredContinuation())
        assertFalse(
            waitUntil(timeoutMs = 1_500L) {
                nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 2 ||
                    nodeM03.runtime.testMeshEngineScope("M01") == "CONFERENCE"
            },
        )
        assertNull(nodeM03.runtime.testMeshEngineScope("M01"))
        assertFalse(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertEquals(hostSessionId, nodeM03.runtime.rejoinableConference(channelId)?.hostSessionId)
        assertFalse(
            nodeM03.hasLog {
                it.contains("GROUP_ACCEPT_HANDOFF session=$hostSessionId") &&
                    it.contains("result=SUCCESS")
            }
        )
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))
    }

    @Test
    fun supersededAcceptTicket_doesNotRegisterEngineForQueuedCreate() {
        val channelId = "CH-SUPERSEDED-ACCEPT-TICKET"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)
        nodeM03.runtime.testHoldConferenceAcceptEngine(true)
        nodeM03.runtime.testHoldConferenceMediaRelease(true)
        nodeM03.runtime.testHoldDeferredContinuationProvision(true)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(
            nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") }
        )
        assertTrue(nodeM03.runtime.acceptPendingConferenceInvite(channelId))
        assertTrue(waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 1 })
        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )
        assertTrue(waitUntil { nodeM03.runtime.testConferenceReleaseInFlight("M01") })
        assertTrue(
            nodeM03.runtime.sendConferenceRejoin(
                channelId = channelId,
                authority = nodeM01.localEndpoint,
                hostSessionId = hostSessionId,
            )
        )
        assertTrue(waitUntil { nodeM03.runtime.testHasConferenceSession(hostSessionId) })
        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceMediaRelease())
        assertTrue(waitUntil { nodeM03.runtime.testHeldDeferredContinuationCount() >= 1 })
        assertNull(nodeM03.runtime.testMeshEngineScope("M01"))

        nodeM03.runtime.testHoldConferenceMediaRelease(false)
        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )
        assertTrue(
            nodeM03.runtime.sendConferenceRejoin(
                channelId = channelId,
                authority = nodeM01.localEndpoint,
                hostSessionId = hostSessionId,
            )
        )
        assertTrue(
            "The third join must take its own ticket and engine before the second create runs",
            waitUntil {
                nodeM03.runtime.testHasConferenceSession(hostSessionId) &&
                    nodeM03.runtime.testDeliveredEngineCount("M01") >= 2 &&
                    nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 2
            },
        )
        val delivered = nodeM03.runtime.testDeliveredEngineCount("M01")
        val held = nodeM03.runtime.testHeldConferenceAcceptEngineCount()
        assertTrue(nodeM03.runtime.testReleaseNextDeferredContinuation())
        assertFalse(
            "The second join's queued create must not register another engine",
            waitUntil(timeoutMs = 1_500L) {
                nodeM03.runtime.testDeliveredEngineCount("M01") > delivered ||
                    nodeM03.runtime.testHeldConferenceAcceptEngineCount() > held
            },
        )
        assertFalse(
            nodeM03.hasLog {
                it.contains("GROUP_ACCEPT_HANDOFF session=$hostSessionId") &&
                    it.contains("result=SUCCESS")
            }
        )
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))
    }

    @Test
    fun rejoinWaitTimeout_keepsSameMeetingHintAndAllowsAnotherJoin() {
        val channelId = "CH-REJOIN-WAIT-BOUND"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)
        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(
            nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") }
        )
        nodeM03.runtime.cancelConferenceJoin(
            channelId = channelId,
            sessionId = hostSessionId,
            reason = "USER_CANCEL_JOIN",
            caller = "test",
        )
        assertEquals(hostSessionId, nodeM03.runtime.rejoinableConference(channelId)?.hostSessionId)

        nodeM01.runtime.testBlockPeerControlSignalingSync("M03", true)
        val sent = nodeM03.runtime.sendConferenceRejoin(
            channelId = channelId,
            authority = nodeM01.localEndpoint,
            hostSessionId = hostSessionId,
        )
        assertTrue(sent)
        assertTrue(nodeM03.runtime.isConferenceRejoinInProgress(channelId))
        assertTrue(nodeM03.runtime.testExpireConferenceRejoinWait(channelId))
        assertFalse(nodeM03.runtime.isConferenceRejoinInProgress(channelId))
        assertEquals(hostSessionId, nodeM03.runtime.rejoinableConference(channelId)?.hostSessionId)
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))

        nodeM01.runtime.testBlockPeerControlSignalingSync("M03", false)
        nodeM03.runtime.testHoldConferenceAcceptEngine(true)
        val retried = nodeM03.runtime.sendConferenceRejoin(
            channelId = channelId,
            authority = nodeM01.localEndpoint,
            hostSessionId = hostSessionId,
        )
        assertTrue(retried)
        assertTrue(waitUntil { nodeM03.runtime.testHeldConferenceAcceptEngineCount() >= 1 })
        assertTrue(nodeM03.runtime.testReleaseNextHeldConferenceAcceptEngine())
        assertTrue(
            nodeM03.waitForLog(timeoutMs = 8_000L) {
                it.contains("Conference invite accepted ch=$channelId")
            }
        )
        assertTrue(nodeM03.runtime.testHasConferenceSession(hostSessionId))
        assertTrue(nodeM01.runtime.testHasConferenceSession(hostSessionId))
    }

    private fun waitUntil(timeoutMs: Long = 8_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private fun conferencePhase(node: TestTalkbackNode, sessionId: String): ConferenceRuntimePhase? =
        node.runtime.sessionSnapshots()
            .firstOrNull { it.sessionId == sessionId }
            ?.conferenceRuntimeState
            ?.phase

    @Test
    fun leaveAndSendFailure_doNotPollutePendingRejoin() {
        val channelId = "CH-PENDING-CLEAN"
        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(nodeM02.waitForLog { it.contains("Conference invite accepted") })
        Thread.sleep(1_500L)

        // Voluntary leave must save rejoinable hint without polluting pendingRejoinByChannel.
        val m02SessionId = conferenceSessions(nodeM02).single().sessionId
        nodeM02.runtime.leaveConference(m02SessionId, reason = "USER_LEAVE_MEETING", caller = "test")
        Thread.sleep(600L)

        assertNotNull(nodeM02.runtime.rejoinableConference(channelId))
        assertFalse(
            "Voluntary leave must not mark rejoin as in progress (Reconnecting…)",
            nodeM02.runtime.isConferenceRejoinInProgress(channelId),
        )

        // Attempt rejoin to an unreachable/unknown authority: send fails and does not lock spinner.
        val bogusAuthority = EndpointAddress(ModuleId("M99"), EndpointId("E01"))
        assertFalse(nodeM02.runtime.sendConferenceRejoin(channelId, bogusAuthority, hostSessionId))
        assertFalse(nodeM02.runtime.isConferenceRejoinInProgress(channelId))
        assertNotNull(nodeM02.runtime.rejoinableConference(channelId))
    }

    @Test
    fun cancelA_suppressesLateInvite_andJoinB_succeeds() {
        val channelId = "CH-LATE-INVITE"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(nodeM02.waitForLog { it.contains("Conference invite accepted") })
        assertTrue(
            nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") }
        )

        // User cancels Join A.
        nodeM03.runtime.cancelConferenceJoin(channelId, hostSessionId, "USER_CANCEL_JOIN", "test")
        assertTrue(conferenceSessions(nodeM03).isEmpty())
        assertNull(nodeM03.runtime.pendingConferenceInvite(channelId))

        // Late catch-up invite from Host for Join A arrives after Cancel: must be suppressed.
        val lateMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        nodeM01.runtime.sendConferenceRejoinInvites(
            hostSessionId,
            listOf(nodeM03.localEndpoint),
        )
        val lateSuppressed = nodeM03.waitForLogSince(lateMark, timeoutMs = 5_000L) {
            it.contains("Conference late invite suppressed after cancel ch=$channelId")
        }
        val m01LateSnap = synchronized(nodeM01.logs) {
            nodeM01.logs.filterNot { it.contains("HELLO") || it.contains("LATE_PEER") || it.contains("GROUP_DIGEST") }.takeLast(15)
        }
        val m03LateSnap = synchronized(nodeM03.logs) {
            nodeM03.logs.filterNot { it.contains("HELLO") || it.contains("LATE_PEER") }.takeLast(15)
        }
        assertTrue(
            "Late invite not suppressed. lateMark=$lateMark M01=$m01LateSnap M03=$m03LateSnap",
            lateSuppressed,
        )
        assertTrue("Late invite must not pull cancelled user back into meeting", conferenceSessions(nodeM03).isEmpty())
        assertNull("Late invite must not re-arm pending invite banner", nodeM03.runtime.pendingConferenceInvite(channelId))
        assertNotNull("Active conference hint must remain available", nodeM03.runtime.rejoinableConference(channelId))

        // Immediately start Join B: clears cancel guard and succeeds.
        val joinBMark = synchronized(nodeM03.logs) { nodeM03.logs.size }
        assertTrue(
            nodeM03.runtime.sendConferenceRejoin(
                channelId = channelId,
                authority = nodeM01.localEndpoint,
                hostSessionId = hostSessionId,
            )
        )
        assertTrue(
            nodeM03.waitForLogSince(joinBMark, timeoutMs = 8_000L) {
                it.contains("Conference invite accepted ch=$channelId")
            }
        )
        assertTrue(conferenceSessions(nodeM03).any { it.sessionId == hostSessionId })
    }

    @Test
    fun hostAdmission_acceptsTrustedChannelMemberUserRejoin_rejectsUntrustedStaleAndRecoveryReattach() {
        val channelId = "CH-HOST-ADMISSION"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)

        // Start a meeting with M01 + M02 only (M03 is NOT in memberModules and NOT in channelManager yet).
        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(EndpointAddress(m02, EndpointId("E01"))),
                channelId,
            )
        )
        assertTrue(nodeM02.waitForLog { it.contains("Conference invite accepted") })
        Thread.sleep(800L)

        // 1) Untrusted M03 (neither wasMember nor in channelManager) sends USER_REJOIN(empty session): denied.
        val denyMark1 = synchronized(nodeM01.logs) { nodeM01.logs.size }
        val untrustedRejoin = signedEnvelope(
            type = SignalType.CONFERENCE_REJOIN,
            from = nodeM03.localEndpoint,
            to = nodeM01.localEndpoint,
            sessionId = UUID.randomUUID().toString(),
            payload = ConferenceRejoinPayload(
                channelId = channelId,
                hostSessionId = "",
                endpointId = "E01",
                intent = ConferenceJoinIntent.USER_REJOIN,
            ).encode(),
        )
        nodeM03.channel.send(PeerTarget(TestTalkbackNode.TEST_HOST, nodeM01.port), untrustedRejoin)
        assertTrue(
            nodeM01.waitForLogSince(denyMark1, timeoutMs = 5_000L) {
                it.contains("Conference rejoin denied: M03 was not a prior member")
            }
        )

        // Register M03 as a trusted member of channelId on Host (e.g. via channel membership sync).
        val coordinatorField = TalkbackRuntime::class.java.getDeclaredField("coordinator")
        coordinatorField.isAccessible = true
        val hostCoordinator = coordinatorField.get(nodeM01.runtime) as TalkbackCoordinator
        hostCoordinator.configureChannelMembership(channelId, listOf("M01", "M02", "M03"))

        // 2) Non-wasMember M03 sends RECOVERY_REATTACH: still strictly denied.
        val denyMark2 = synchronized(nodeM01.logs) { nodeM01.logs.size }
        val recoveryReattach = signedEnvelope(
            type = SignalType.CONFERENCE_REJOIN,
            from = nodeM03.localEndpoint,
            to = nodeM01.localEndpoint,
            sessionId = hostSessionId,
            payload = ConferenceRejoinPayload(
                channelId = channelId,
                hostSessionId = hostSessionId,
                endpointId = "E01",
                intent = ConferenceJoinIntent.RECOVERY_REATTACH,
            ).encode(),
        )
        nodeM03.channel.send(PeerTarget(TestTalkbackNode.TEST_HOST, nodeM01.port), recoveryReattach)
        assertTrue(
            nodeM01.waitForLogSince(denyMark2, timeoutMs = 5_000L) {
                it.contains("Conference rejoin denied: M03 was not a prior member")
            }
        )

        // 3) USER_REJOIN with stale non-empty hostSessionId must NOT fall back to the active meeting.
        val staleMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        val staleSessionRejoin = signedEnvelope(
            type = SignalType.CONFERENCE_REJOIN,
            from = nodeM03.localEndpoint,
            to = nodeM01.localEndpoint,
            sessionId = "stale-prior-session-id",
            payload = ConferenceRejoinPayload(
                channelId = channelId,
                hostSessionId = "stale-prior-session-id",
                endpointId = "E01",
                intent = ConferenceJoinIntent.USER_REJOIN,
            ).encode(),
        )
        nodeM03.channel.send(PeerTarget(TestTalkbackNode.TEST_HOST, nodeM01.port), staleSessionRejoin)
        assertTrue(
            nodeM01.waitForLogSince(staleMark, timeoutMs = 5_000L) {
                it.contains("Conference rejoin ignored: no host session on $channelId from M03")
            }
        )

        // 4) Trusted channel member M03 sends USER_REJOIN with empty hostSessionId: Host admits & pulls in.
        val acceptMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        val validUserRejoin = signedEnvelope(
            type = SignalType.CONFERENCE_REJOIN,
            from = nodeM03.localEndpoint,
            to = nodeM01.localEndpoint,
            sessionId = UUID.randomUUID().toString(),
            payload = ConferenceRejoinPayload(
                channelId = channelId,
                hostSessionId = "",
                endpointId = "E01",
                intent = ConferenceJoinIntent.USER_REJOIN,
            ).encode(),
        )
        nodeM03.channel.send(PeerTarget(TestTalkbackNode.TEST_HOST, nodeM01.port), validUserRejoin)
        assertTrue(
            nodeM01.waitForLogSince(acceptMark, timeoutMs = 5_000L) {
                it.contains("JOIN_RESTORE_STARTED remote=M03 intent=USER_REJOIN")
            }
        )
    }

    @Test
    fun staleMeetingEndedFromPriorSession_doesNotClearNewConferenceHint() {
        val channelId = "CH-TWO-MEETINGS"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)

        // Meeting A
        val sessionA = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") })
        nodeM03.runtime.cancelConferenceJoin(channelId, sessionA, "USER_CANCEL_JOIN", "test")
        assertEquals(sessionA, nodeM03.runtime.rejoinableConference(channelId)?.hostSessionId)

        // Host ends A and starts B.
        nodeM01.runtime.hangup(sessionA)
        Thread.sleep(600L)

        val m03MarkB = synchronized(nodeM03.logs) { nodeM03.logs.size }
        val sessionB = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(
            nodeM03.waitForLogSince(m03MarkB, timeoutMs = 5_000L) {
                it.contains("Conference invite pending user confirmation")
            }
        )
        assertEquals(sessionB, nodeM03.runtime.rejoinableConference(channelId)?.hostSessionId)

        // Delayed MEETING_ENDED for sessionA arrives on M03: must NOT clear sessionB's hint.
        val staleEnded = signedEnvelope(
            type = SignalType.CALL_REJECT,
            from = nodeM01.localEndpoint,
            to = nodeM03.localEndpoint,
            sessionId = sessionA,
            payload = "MEETING_ENDED",
        )
        nodeM01.channel.send(PeerTarget(TestTalkbackNode.TEST_HOST, nodeM03.port), staleEnded)
        Thread.sleep(400L)

        assertEquals(
            "Delayed MEETING_ENDED for old session A must not clear active hint for session B",
            sessionB,
            nodeM03.runtime.rejoinableConference(channelId)?.hostSessionId,
        )
    }

    @Test
    fun hostEndsMeetingAfterParticipantCancel_clearsRejoinableHintViaMeetingEnded() {
        val channelId = "CH-CANCEL-THEN-END"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") })
        nodeM03.runtime.cancelConferenceJoin(channelId, hostSessionId, "USER_CANCEL_JOIN", "test")
        assertNotNull(nodeM03.runtime.rejoinableConference(channelId))

        // Host ends the meeting: M03 (never accepted) must still receive MEETING_ENDED and clear its hint.
        nodeM01.runtime.hangup(hostSessionId)
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline && nodeM03.runtime.rejoinableConference(channelId) != null) {
            Thread.sleep(50L)
        }
        assertNull(
            "Cancelled never-accepted participant must clear rejoin hint when host ends meeting",
            nodeM03.runtime.rejoinableConference(channelId),
        )
    }

    @Test
    fun hostHelloSwitchedToGroup_clearsStaleRejoinableHintIfMeetingEndedDropped() {
        val channelId = "CH-HELLO-GROUP-CLEAR"
        nodeM03.runtime.setAutoAcceptConferenceInvites(false)

        val hostSessionId = requireNotNull(
            nodeM01.runtime.conferenceCall(
                nodeM01.localEndpoint,
                listOf(
                    EndpointAddress(m02, EndpointId("E01")),
                    EndpointAddress(m03, EndpointId("E01")),
                ),
                channelId,
            )
        )
        assertTrue(nodeM03.waitForLog { it.contains("Conference invite pending user confirmation") })
        nodeM03.runtime.cancelConferenceJoin(channelId, hostSessionId, "USER_CANCEL_JOIN", "test")
        assertNotNull(nodeM03.runtime.rejoinableConference(channelId))

        // Simulate Host HELLO reporting GROUP mode on the same channel (e.g. MEETING_ENDED was dropped).
        val groupHello = signedEnvelope(
            type = SignalType.HELLO,
            from = nodeM01.localEndpoint,
            to = nodeM03.localEndpoint,
            sessionId = "hello",
            payload = com.talkback.core.model.HelloPayload(
                moduleId = "M01",
                endpoints = emptyList(),
                channelId = channelId,
                membershipSessionId = "group-session-after-meeting",
                membershipSessionType = SessionType.GROUP.name,
            ).encode(),
        )
        nodeM01.channel.send(PeerTarget(TestTalkbackNode.TEST_HOST, nodeM03.port), groupHello)

        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline && nodeM03.runtime.rejoinableConference(channelId) != null) {
            Thread.sleep(50L)
        }
        assertNull(
            "Host HELLO in GROUP mode must clear stale rejoinable conference hint",
            nodeM03.runtime.rejoinableConference(channelId),
        )
    }
}
