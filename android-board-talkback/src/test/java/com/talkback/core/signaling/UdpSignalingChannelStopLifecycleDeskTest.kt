package com.talkback.core.signaling

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointId
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import java.net.DatagramSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** S0.2: real UDP port lifecycle on stop / late send / rebind. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class UdpSignalingChannelStopLifecycleDeskTest {
    private fun ephemeralPort(): Int =
        DatagramSocket(0).use { it.localPort }

    private fun canBind(port: Int): Boolean =
        runCatching {
            DatagramSocket(port).close()
            true
        }.getOrDefault(false)

    private fun hello(): SignalEnvelope =
        SignalEnvelope(
            type = SignalType.HELLO,
            sessionId = "",
            timestampMs = System.currentTimeMillis(),
            payload = "{}",
            nonce = "n1",
            signature = "s",
            from = EndpointAddress(ModuleId("M01"), EndpointId("E01")),
            to = null,
        )

    private fun boot(channel: UdpSignalingChannel) {
        channel.rebindBinding("desk", "boot")
    }

    @Test
    fun s02_01_stopThenSend_doesNotRecreateSocket() {
        val port = ephemeralPort()
        val channel = UdpSignalingChannel()
        channel.start(port)
        boot(channel)
        channel.stop()
        assertFalse(channel.sendReportingSubmission(PeerTarget("127.0.0.1", port + 1), hello()))
        assertTrue(canBind(port))
    }

    @Test
    fun s02_02_stopThenNetworkRebind_isIgnored() {
        val port = ephemeralPort()
        val channel = UdpSignalingChannel()
        channel.start(port)
        boot(channel)
        channel.stop()
        channel.rebindBinding("desk", "network_available")
        assertTrue(canBind(port))
    }

    @Test
    fun s02_04_rebindRaceWithStop_releasesPort() {
        val port = ephemeralPort()
        val channel = UdpSignalingChannel()
        channel.start(port)
        boot(channel)
        channel.invalidateBinding("desk")
        val gate = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val rebinding =
                pool.submit {
                    gate.await(5, TimeUnit.SECONDS)
                    channel.rebindBinding("desk", "network_available")
                }
            gate.countDown()
            Thread.sleep(5)
            channel.stop()
            rebinding.get(3, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertTrue(canBind(port))
    }

    @Test
    fun s02_03_stopThenConcurrentSend_doesNotHoldPort() {
        val port = ephemeralPort()
        val channel = UdpSignalingChannel()
        channel.start(port)
        boot(channel)
        val gate = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val pending =
                pool.submit {
                    gate.await(5, TimeUnit.SECONDS)
                    channel.sendReportingSubmission(PeerTarget("127.0.0.1", port + 1), hello())
                }
            channel.stop()
            gate.countDown()
            pending.get(3, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertTrue(canBind(port))
    }

    @Test
    fun s02_05_twentyStopStartCycles_releasePortEachTime() {
        val port = ephemeralPort()
        repeat(20) {
            val channel = UdpSignalingChannel()
            channel.start(port)
            boot(channel)
            channel.stop()
            assertTrue("cycle=$it", canBind(port))
        }
    }

    @Test
    fun s02_06_newChannelAfterStop_canBindSamePort() {
        val port = ephemeralPort()
        val first = UdpSignalingChannel()
        first.start(port)
        boot(first)
        first.stop()
        assertTrue(canBind(port))
        val second = UdpSignalingChannel()
        second.start(port)
        boot(second)
        assertFalse(canBind(port))
        second.stop()
        assertTrue(canBind(port))
    }

    @Test
    fun s02_07_discoveryStop_cancelsLateRetry() {
        val port = ephemeralPort()
        val discovery =
            DiscoveryUdpSocket(
                scheduler = Executors.newSingleThreadScheduledExecutor(),
                retryDelaysMs = longArrayOf(50L),
            )
        discovery.start(port) { _, _ -> }
        discovery.rebindBinding("desk", "boot")
        discovery.stop()
        Thread.sleep(120)
        assertTrue(canBind(port))
    }

    @Test
    fun s02_08_foreignSocket_occupancyDoesNotClosePeer() {
        val port = ephemeralPort()
        val foreign = DatagramSocket(port)
        val channel = UdpSignalingChannel()
        channel.start(port)
        channel.rebindBinding("desk", "boot")
        assertFalse(canBind(port))
        assertTrue(foreign.localPort == port)
        channel.stop()
        assertTrue(foreign.localPort == port)
        foreign.close()
        assertTrue(canBind(port))
    }
}