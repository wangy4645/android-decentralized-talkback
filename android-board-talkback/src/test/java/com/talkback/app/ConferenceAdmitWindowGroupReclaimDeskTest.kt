package com.talkback.app

import com.talkback.core.model.ModuleId
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Accept short window: pending invite already cleared, session.accepted still false,
 * host QoS still DISCONNECTED from the previous PC. HELLO/reconcile must not hang up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ConferenceAdmitWindowGroupReclaimDeskTest {
    private val channelId = "CH-01"
    private val sessionId = "782408de-ecf3-4395-ad91-021aa985dd1b"
    private val m01 = ModuleId("M01")

    private lateinit var nodeM01: TestTalkbackNode

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val peers = TestTalkbackNode.allPeers(m01 to 50721)
        nodeM01 = TestTalkbackNode(context, m01, 50721, InMemorySignalingHub(), peers)
        nodeM01.start()
        nodeM01.runtime.configureChannelMembership(channelId, listOf("M01", "M03"))
    }

    @After
    fun tearDown() {
        nodeM01.stop()
    }

    @Test
    fun reconcileDuringAdmitWindow_disconnectedHostIce_doesNotReclaim() {
        nodeM01.runtime.testPlantConferenceReclaimFixture(
            channelId = channelId,
            sessionId = sessionId,
            hostModuleId = "M03",
            accepted = false,
            establishingInvite = true,
            hostIceState = "DISCONNECTED"
        )

        nodeM01.runtime.reconcileGroupMeshSync(channelId)

        assertTrue(sessionId in nodeM01.runtime.activeSessionIds())
        assertFalse(
            nodeM01.hasLog {
                it.contains("Ending stale conference on $channelId for GROUP reclaim")
            }
        )
    }

    @Test
    fun reconcileWithoutEstablishingInvite_failedHostIce_reclaims() {
        nodeM01.runtime.testPlantConferenceReclaimFixture(
            channelId = channelId,
            sessionId = sessionId,
            hostModuleId = "M03",
            accepted = false,
            establishingInvite = false,
            hostIceState = "FAILED"
        )

        nodeM01.runtime.reconcileGroupMeshSync(channelId)

        assertFalse(sessionId in nodeM01.runtime.activeSessionIds())
        assertTrue(
            nodeM01.hasLog {
                it.contains("Ending stale conference on $channelId for GROUP reclaim")
            }
        )
    }
}
