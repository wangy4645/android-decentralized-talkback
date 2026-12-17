package com.talkback.app

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.session.SessionDisposition
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** PR1 — coordinator path for ADR-0053 E2 mesh identity vs foreground suspend. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupSessionIdentityE2IntegrationTest {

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
        val peers = TestTalkbackNode.allPeers(m01 to 50801, m02 to 50802, m03 to 50803)
        nodeM01 = TestTalkbackNode(context, m01, 50801, hub, peers)
        nodeM02 = TestTalkbackNode(context, m02, 50802, hub, peers)
        nodeM03 = TestTalkbackNode(context, m03, 50803, hub, peers)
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

    @Test
    fun authorityHolder_suspended_doesNotTriggerE2OnReconcile() {
        val (channelId, sessionId) = establishM01GroupAuthority()
        nodeM01.runtime.testSetSessionDisposition(sessionId, SessionDisposition.SUSPENDED)
        assertTrue(nodeM01.runtime.testIsGroupSessionIdentityValid(sessionId))

        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        nodeM01.runtime.reconcileGroupMesh(channelId)

        assertEquals("VALID_PRIMARY", nodeM01.runtime.testGroupAuthorityState(channelId))
        assertNotNull(nodeM01.runtime.sessionSnapshotForChannel(channelId))
        assertFalse(
            nodeM01.waitForLogSince(logMark, timeoutMs = 500L) {
                it.contains("GROUP_AUTHORITY_INVALIDATED") ||
                    it.contains("Logically invalidated stale GROUP authority")
            }
        )
    }

    @Test
    fun authorityHolder_resuming_doesNotTriggerE2OnReconcile() {
        val (channelId, sessionId) = establishM01GroupAuthority()
        nodeM01.runtime.testSetSessionDisposition(sessionId, SessionDisposition.RESUMING)
        assertTrue(nodeM01.runtime.testIsGroupSessionIdentityValid(sessionId))

        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        nodeM01.runtime.reconcileGroupMesh(channelId)

        assertEquals("VALID_PRIMARY", nodeM01.runtime.testGroupAuthorityState(channelId))
        assertEquals(sessionId, nodeM01.runtime.sessionSnapshotForChannel(channelId)?.sessionId)
        assertFalse(
            nodeM01.waitForLogSince(logMark, timeoutMs = 500L) {
                it.contains("GROUP_AUTHORITY_INVALIDATED") ||
                    it.contains("Logically invalidated stale GROUP authority")
            }
        )
    }

    @Test
    fun authorityHolder_terminating_triggersStaleInvalidationPath() {
        val (channelId, sessionId) = establishM01GroupAuthority()
        nodeM01.runtime.testSetSessionDisposition(sessionId, SessionDisposition.TERMINATING)
        assertFalse(nodeM01.runtime.testIsGroupSessionIdentityValid(sessionId))

        val logMark = synchronized(nodeM01.logs) { nodeM01.logs.size }
        nodeM01.runtime.reconcileGroupMesh(channelId)

        assertTrue(
            nodeM01.waitForLogSince(logMark, timeoutMs = 3_000L) {
                it.contains("GROUP_AUTHORITY_INVALIDATED")
            }
        )
        assertNullishGroupSessionOnM01(channelId, sessionId)
    }

    private fun establishM01GroupAuthority(): Pair<String, String> {
        val channelId = "IDENTITY-E2-${System.nanoTime()}"
        val sessionId = nodeM01.runtime.groupCall(
            nodeM01.localEndpoint,
            listOf(
                EndpointAddress(m02, EndpointId("E01")),
                EndpointAddress(m03, EndpointId("E01"))
            ),
            channelId
        )
        assertNotNull(sessionId)
        assertTrue(nodeM02.waitForLog { it.contains("invite accepted") })
        assertTrue(nodeM03.waitForLog { it.contains("invite accepted") })
        connectGroupAnchorIce(nodeM01, nodeM02, nodeM03, channelId)
        nodeM01.runtime.reconcileGroupMesh(channelId)
        assertEquals("VALID_PRIMARY", nodeM01.runtime.testGroupAuthorityState(channelId))
        return channelId to sessionId!!
    }

    private fun assertNullishGroupSessionOnM01(channelId: String, formerSessionId: String) {
        val snap = nodeM01.runtime.sessionSnapshotForChannel(channelId)
        if (snap != null) {
            assertFalse("stale session should not remain as authority anchor", snap.sessionId == formerSessionId)
        }
    }
}