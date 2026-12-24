package com.talkback.core.webrtc

import android.content.Context
import com.talkback.core.media.MediaObservabilityLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * One WebRTC peer connection per remote module (module-level media topology).
 */
class ModuleMediaEngineFactory(
    private val context: Context,
    private val useStub: Boolean = false,
    private val onIceConnectionState: ((String, String, WebRtcAudioEngine) -> Unit)? = null
) {
    private val engines = ConcurrentHashMap<String, WebRtcAudioEngine>()

    fun getOrCreate(remoteModuleId: String): WebRtcAudioEngine =
        getOrCreateDetailed(remoteModuleId).engine

    fun getOrCreateDetailed(remoteModuleId: String): EngineFactoryProvision {
        var factoryHit = FactoryHit.REUSE
        val engine = engines.getOrPut(remoteModuleId) {
            factoryHit = FactoryHit.NEW
            if (useStub) {
                StubWebRtcAudioEngine(observedModuleId = remoteModuleId)
            } else {
                // A late native callback must identify its own engine, never the current map occupant.
                val source = AtomicReference<WebRtcAudioEngine>()
                RealWebRtcAudioEngine(context, observedModuleId = remoteModuleId) { state ->
                    source.get()?.let { onIceConnectionState?.invoke(remoteModuleId, state, it) }
                }.also { source.set(it) }
            }
        }
        return EngineFactoryProvision(engine, factoryHit)
    }

    fun get(remoteModuleId: String): WebRtcAudioEngine? = engines[remoteModuleId]

    fun release(remoteModuleId: String) {
        releaseIfSame(remoteModuleId, engines[remoteModuleId])
    }

    /**
     * Release only the engine instance this transaction captured.
     * A later occupant of the same moduleId is left in place.
     */
    fun releaseIfSame(remoteModuleId: String, expected: WebRtcAudioEngine?) {
        if (expected == null) {
            MediaObservabilityLog.pcCloseSkipped(remoteModuleId, "noOwnedEngine")
            return
        }
        if (!engines.remove(remoteModuleId, expected)) {
            MediaObservabilityLog.pcCloseSkipped(remoteModuleId, "staleEngine")
            return
        }
        MediaObservabilityLog.releaseEnter(remoteModuleId)
        expected.release()
    }

    fun releaseAll() {
        engines.keys.toList().forEach { release(it) }
    }
}
