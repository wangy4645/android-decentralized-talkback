package com.talkback.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import com.talkback.core.discovery.FixedDiscoveryService
import com.talkback.core.discovery.ModuleDiscoveryService
import com.talkback.core.discovery.ModulePresence
import com.talkback.core.model.ModuleId
import com.talkback.core.network.SelectedOperationalNetworkRegistry
import com.talkback.core.signaling.InMemorySignalingChannel
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.session.gbc.wiring.TestGbcTrustWiring
import com.talkback.core.webrtc.WebRtcNetworkBridgeInstall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkInfo
import android.net.NetworkInfo
import java.net.InetAddress
import org.webrtc.NetworkChangeDetector

/** S0: production TalkbackRuntimeFactory default registry path — same-process service restart. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ServiceRestartLifecycleIntegrationTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val hub = InMemorySignalingHub()
    private val port = 50712

    @Before
    fun resetBridge() {
        WebRtcNetworkBridgeInstall.resetForTest()
    }

    @After
    fun tearDown() {
        WebRtcNetworkBridgeInstall.resetForTest()
    }

    private fun productionRuntime(
        registry: SelectedOperationalNetworkRegistry? = null,
        discoveryService: ModuleDiscoveryService? = null,
    ): TalkbackRuntime {
        val discovery = discoveryService ?: FixedDiscoveryService(ModuleId("M01"), emptyList())
        return TalkbackRuntimeFactory.create(
            context = context,
            config =
                TalkbackRuntimeConfig(
                    localModuleId = ModuleId("M01"),
                    signalingPort = port,
                    sharedSecret = "test-secret",
                ),
            mode = AudioEngineMode.STUB,
            discoveryService = discovery,
            signalingChannel = InMemorySignalingChannel(hub, "127.0.0.1", port),
            gbcTrustWiring = TestGbcTrustWiring(),
            selectedOperationalNetworkRegistry = registry,
        )
    }

    private fun capturedNetworkCallback(runtime: TalkbackRuntime): NetworkCallback? {
        val observerField = TalkbackRuntime::class.java.getDeclaredField("networkCapabilityObserver")
        observerField.isAccessible = true
        val observer = observerField.get(runtime) as? NetworkCapabilityObserver ?: return null
        val callbackField = NetworkCapabilityObserver::class.java.getDeclaredField("callback")
        callbackField.isAccessible = true
        return callbackField.get(observer) as? NetworkCallback
    }

    private fun processRegistry(): SelectedOperationalNetworkRegistry {
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return WebRtcNetworkBridgeInstall.getOrCreateRegistry(connectivity)
    }

    @Test
    fun s01_s03_productionPath_sameProcessStopStartTwentyTimes() {
        val first = productionRuntime()
        first.start()
        first.stop()
        val registered = processRegistry()
        repeat(19) {
            val runtime = productionRuntime()
            assertSame(registered, processRegistry())
            runtime.start()
            runtime.stop()
        }
    }

    @Test
    fun s04_binderListenersDoNotAccumulateAfterStop() {
        val registry = processRegistry()
        repeat(4) {
            val runtime = productionRuntime()
            runtime.start()
            runtime.stop()
            assertEquals(0, registry.subscribedListenerCount())
        }
    }

    @Test
    fun s08_explicitDistinctRegistryStillRejected() {
        productionRuntime().also { it.start(); it.stop() }
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val other = SelectedOperationalNetworkRegistry(connectivity)
        assertNotSame(processRegistry(), other)
        assertThrows(IllegalStateException::class.java) {
            productionRuntime(registry = other)
        }
        assertEquals(0, other.subscribedListenerCount())
    }

    @Test
    fun s01_1_factoryCreateFailure_doesNotLeakBinderSubscription() {
        val registry = processRegistry()
        productionRuntime().also { it.start(); it.stop() }
        val baseline = registry.subscribedListenerCount()
        val failingDiscovery =
            object : ModuleDiscoveryService {
                override fun start(
                    localModule: ModuleId,
                    signalingPort: Int,
                ) = Unit

                override fun stop() = Unit

                override fun onPresenceChanged(listener: (List<ModulePresence>) -> Unit) {
                    throw IllegalStateException("probe:onPresenceChanged")
                }
            }
        assertThrows(IllegalStateException::class.java) {
            productionRuntime(discoveryService = failingDiscovery)
        }
        productionRuntime().also { it.start(); it.stop() }
        assertEquals(baseline, registry.subscribedListenerCount())
    }

    @Test
    fun s01_1_staleNetworkCallback_doesNotClearSharedRegistry() {
        val first = productionRuntime()
        first.start()
        val staleCallback = requireNotNull(capturedNetworkCallback(first))
        first.stop()
        val second = productionRuntime()
        second.start()
        try {
            val registry = processRegistry()
            val network = ShadowNetwork.newInstance(832)
            registry.onNetworkAvailable(network)
            assertNotNull(registry.currentSnapshot())
            staleCallback.onLost(network)
            assertNotNull(registry.currentSnapshot())
        } finally {
            second.stop()
        }
    }

    @Test
    fun s01_2_addListenerReplayFailure_doesNotLeaveSubscription() {
        WebRtcNetworkBridgeInstall.resetForTest()
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = ShadowNetwork.newInstance(501)
        val projected =
            NetworkChangeDetector.NetworkInformation(
                "wlan0",
                NetworkChangeDetector.ConnectionType.CONNECTION_WIFI,
                NetworkChangeDetector.ConnectionType.CONNECTION_NONE,
                network.networkHandle,
                arrayOf(
                    NetworkChangeDetector.IPAddress(
                        InetAddress.getByName("192.168.10.23").address,
                    ),
                ),
            )
        val registry =
            SelectedOperationalNetworkRegistry(connectivity) { _, candidate ->
                if (candidate == network) projected else null
            }
        WebRtcNetworkBridgeInstall.register(registry)
        registry.onNetworkAvailable(network)
        assertThrows(IllegalStateException::class.java) {
            registry.addListener { throw IllegalStateException("probe:replay") }
        }
        assertEquals(0, registry.subscribedListenerCount())
        productionRuntime(registry = registry).also { it.start(); it.stop() }
        assertEquals(0, registry.subscribedListenerCount())
    }

    @Test
    fun s01_1_restartReconcile_tracksConnectivityChangesWhileStopped() {
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadow =
            org.robolectric.Shadows.shadowOf(connectivity) as org.robolectric.shadows.ShadowConnectivityManager
        shadow.setDefaultNetworkActive(true)
        for (networkType in intArrayOf(1, 9, -1, 1)) {
            if (networkType < 0) {
                shadow.setActiveNetworkInfo(null)
            } else {
                val info =
                    ShadowNetworkInfo.newInstance(
                        NetworkInfo.DetailedState.CONNECTED,
                        networkType,
                        0,
                        true,
                        true,
                    )
                shadow.addNetwork(ShadowNetwork.newInstance(networkType), info)
                shadow.setActiveNetworkInfo(info)
            }
            val active = connectivity.activeNetwork
            val runtime = productionRuntime()
            val registry = processRegistry()
            val snapshot = registry.currentSnapshot()
            val expectedNetwork = snapshot?.network
            if (active == null) {
                assertEquals(null, expectedNetwork)
            } else {
                assertEquals(active, expectedNetwork)
            }
            runtime.start()
            runtime.stop()
            assertEquals(0, registry.subscribedListenerCount())
        }
    }
}