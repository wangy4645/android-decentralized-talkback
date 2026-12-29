package com.talkback.app

import com.talkback.core.channeltask.ChannelTaskAckStatus
import com.talkback.core.model.ChannelTaskPhase
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalType
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ChannelTaskCoordinatorIntegrationTest {
    @Test
    fun allConfirmedFiveOfFiveAndTerminalCloseBounded() {
        runFiveNodes { h, nodes, hub, tick ->
            val closePackets = AtomicInteger()
            hub.intercept = { _, e, from ->
                if (from.localPort == h.port && e.type == SignalType.TASK_CLOSE) {
                    closePackets.incrementAndGet()
                }
                false
            }
            val ch = "CH-01"
            val taskId = h.runtime.issueChannelTask(
                h.localEndpoint,
                ch,
                nodes.drop(1).map { it.localEndpoint },
                "test",
                "",
                System.currentTimeMillis() + 60_000,
            ).getOrThrow().taskId
            waitFor { views(nodes, ch, taskId).all { it != null } }
            for (i in 1..4) {
                nodes[i].runtime.ackChannelTask(nodes[i].localEndpoint, taskId).getOrThrow()
            }
            waitFor { counts(nodes, ch, taskId).all { it == 5 } }
            assertEquals(listOf(5, 5, 5, 5, 5), counts(nodes, ch, taskId))
            h.runtime.closeChannelTask(h.localEndpoint, taskId).getOrThrow()
            Thread.sleep(200)
            val afterFirst = closePackets.get()
            assertEquals(4, afterFirst)
            repeat(4) {
                Thread.sleep(550)
                tick()
            }
            assertTrue(
                "terminal close packets should cap at 12, was ${closePackets.get()}",
                closePackets.get() <= 12,
            )
            val capped = closePackets.get()
            repeat(4) {
                Thread.sleep(550)
                tick()
            }
            assertEquals("no further terminal packets after retry budget", capped, closePackets.get())
        }
    }

    @Test
    fun partialConfirmRecoversDroppedProgress() {
        runFiveNodes { h, nodes, hub, tick ->
            val drop = AtomicBoolean(false)
            hub.intercept = { target, e, from ->
                drop.get() &&
                    target.port == nodes.last().port &&
                    from.localPort == h.port &&
                    e.type == SignalType.TASK_ACK
            }
            val ch = "CH-01"
            val taskId = h.runtime.issueChannelTask(
                h.localEndpoint,
                ch,
                nodes.drop(1).map { it.localEndpoint },
                "test",
                "",
                System.currentTimeMillis() + 60_000,
            ).getOrThrow().taskId
            waitFor { views(nodes, ch, taskId).all { it != null } }
            drop.set(true)
            nodes[1].runtime.ackChannelTask(nodes[1].localEndpoint, taskId).getOrThrow()
            nodes[2].runtime.ackChannelTask(nodes[2].localEndpoint, taskId).getOrThrow()
            waitFor { counts(nodes, ch, taskId)[0] == 3 }
            Thread.sleep(120)
            drop.set(false)
            repeat(4) {
                Thread.sleep(550)
                tick()
            }
            assertEquals(listOf(3, 3, 3, 3, 3), counts(nodes, ch, taskId))
        }
    }

    @Test
    fun naturalExpireAlignsFinalRoster() {
        runFiveNodes { h, nodes, _, tick ->
            val ch = "CH-01"
            val taskId = h.runtime.issueChannelTask(
                h.localEndpoint,
                ch,
                nodes.drop(1).map { it.localEndpoint },
                "test",
                "",
                System.currentTimeMillis() + 2_500,
            ).getOrThrow().taskId
            waitFor { views(nodes, ch, taskId).all { it != null } }
            nodes[1].runtime.ackChannelTask(nodes[1].localEndpoint, taskId).getOrThrow()
            nodes[2].runtime.ackChannelTask(nodes[2].localEndpoint, taskId).getOrThrow()
            waitFor { counts(nodes, ch, taskId)[0] == 3 }
            val deadline = views(nodes, ch, taskId)[0]!!.deadlineEpochMs
            Thread.sleep((deadline - System.currentTimeMillis() + 350).coerceAtLeast(0))
            tick()
            Thread.sleep(300)
            views(nodes, ch, taskId).forEach { snap ->
                assertEquals(ChannelTaskPhase.EXPIRED, snap!!.phase)
            }
            val m04 = views(nodes, ch, taskId).map {
                it!!.members.first { m -> m.moduleId == "M04" }.status
            }
            assertEquals(
                listOf(
                    ChannelTaskAckStatus.UNACKED,
                    ChannelTaskAckStatus.UNACKED,
                    ChannelTaskAckStatus.UNACKED,
                    ChannelTaskAckStatus.UNACKED,
                    ChannelTaskAckStatus.UNACKED,
                ),
                m04,
            )
        }
    }

    private fun runFiveNodes(block: (
        TestTalkbackNode,
        List<TestTalkbackNode>,
        InMemorySignalingHub,
        () -> Unit,
    ) -> Unit) {
        val hub = InMemorySignalingHub()
        val ids = (1..5).map { ModuleId("M0$it") to (52_460 + it) }
        val peers = TestTalkbackNode.allPeers(*ids.toTypedArray())
        val nodes = ids.map {
            TestTalkbackNode(RuntimeEnvironment.getApplication(), it.first, it.second, hub, peers)
        }
        val h = nodes.first()
        val tick = {
            h.runtime.retryOpenChannelTasks(h.localEndpoint)
            Unit
        }
        try {
            nodes.forEach { it.start() }
            Thread.sleep(300)
            block(h, nodes, hub, tick)
        } finally {
            nodes.asReversed().forEach { it.stop() }
        }
    }

    private fun views(nodes: List<TestTalkbackNode>, ch: String, taskId: String) =
        nodes.map { n ->
            n.runtime.listChannelTasks(ch, n.moduleId.value).firstOrNull { it.taskId == taskId }
        }

    private fun counts(nodes: List<TestTalkbackNode>, ch: String, taskId: String) =
        views(nodes, ch, taskId).map { it?.ackedCount }

    private fun waitFor(predicate: () -> Boolean) {
        repeat(100) {
            if (predicate()) return
            Thread.sleep(30)
        }
        assertTrue(predicate())
    }
}