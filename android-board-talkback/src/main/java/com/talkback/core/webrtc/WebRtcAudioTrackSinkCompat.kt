package com.talkback.core.webrtc

import com.talkback.core.util.TalkbackLog
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import org.webrtc.AudioTrack

/**
 * Optional [org.webrtc.AudioTrack.addSink] / [org.webrtc.AudioTrackSink] — present on production
 * Talkback WebRTC, absent on step3-lease arm64 AAR. Reflection keeps both AARs compilable.
 */
internal object WebRtcAudioTrackSinkCompat {
    private const val AUDIO_TRACK_SINK_CLASS = "org.webrtc.AudioTrackSink"
    private val addSinkMethodByClass = ConcurrentHashMap<Class<*>, Method?>()
    private val removeSinkMethodByClass = ConcurrentHashMap<Class<*>, Method?>()

    /**
     * @return reflect proxy passed to [AudioTrack.addSink], for paired [detachInboundPcmSink].
     */
    fun attachInboundPcmSink(
        audioTrack: AudioTrack,
        sink: InboundPcmSink,
        diagnosticTag: String?,
    ): Any? {
        val sinkClass =
            runCatching { Class.forName(AUDIO_TRACK_SINK_CLASS) }.getOrNull()
        if (sinkClass == null) {
            logUnavailable(audioTrack, diagnosticTag, "AudioTrackSink_class_missing")
            return null
        }
        val addSinkMethod = resolveAddSinkMethod(audioTrack, sinkClass)
        if (addSinkMethod == null) {
            logUnavailable(audioTrack, diagnosticTag, "addSink_method_missing")
            return null
        }
        val bridge =
            Proxy.newProxyInstance(
                sinkClass.classLoader,
                arrayOf(sinkClass),
                SinkInvocationHandler(sink),
            )
        return try {
            addSinkMethod.invoke(audioTrack, bridge)
            bridge
        } catch (e: UnsatisfiedLinkError) {
            logUnavailable(audioTrack, diagnosticTag, "native_${e.message}")
            null
        } catch (e: ReflectiveOperationException) {
            logUnavailable(audioTrack, diagnosticTag, e.javaClass.simpleName)
            null
        }
    }

    fun detachInboundPcmSink(
        audioTrack: AudioTrack,
        bridge: Any,
        diagnosticTag: String?,
    ) {
        val sinkClass =
            runCatching { Class.forName(AUDIO_TRACK_SINK_CLASS) }.getOrNull() ?: return
        val removeSinkMethod = resolveRemoveSinkMethod(audioTrack, sinkClass) ?: return
        runCatching {
            removeSinkMethod.invoke(audioTrack, bridge)
            TalkbackLog.i(
                "ECHO_REMOTE_PCM_SINK_DETACH track=${audioTrack.id()} " +
                    "tag=${diagnosticTag ?: "unknown"}",
            )
        }.onFailure {
            TalkbackLog.w(
                "ECHO_REMOTE_PCM_SINK_DETACH_FAILED track=${audioTrack.id()} " +
                    "tag=${diagnosticTag ?: "unknown"} reason=${it.message}",
            )
        }
    }

    private fun resolveAddSinkMethod(audioTrack: AudioTrack, sinkClass: Class<*>): Method? =
        addSinkMethodByClass.getOrPut(audioTrack.javaClass) {
            runCatching { audioTrack.javaClass.getMethod("addSink", sinkClass) }.getOrNull()
        }

    private fun resolveRemoveSinkMethod(audioTrack: AudioTrack, sinkClass: Class<*>): Method? =
        removeSinkMethodByClass.getOrPut(audioTrack.javaClass) {
            runCatching { audioTrack.javaClass.getMethod("removeSink", sinkClass) }.getOrNull()
        }

    private fun logUnavailable(
        audioTrack: AudioTrack,
        diagnosticTag: String?,
        reason: String,
    ) {
        TalkbackLog.w(
            "INBOUND_SINK_UNAVAILABLE track=${audioTrack.id()} " +
                "tag=${diagnosticTag ?: "unknown"} reason=$reason",
        )
    }

    private class SinkInvocationHandler(
        private val sink: InboundPcmSink,
    ) : InvocationHandler {
        override fun invoke(
            proxy: Any?,
            method: Method,
            args: Array<out Any>?,
        ): Any? {
            if (method.name == "onData" && args != null && args.size >= 5) {
                sink.onPcm(
                    audioData = args[0] as ByteBuffer,
                    bitsPerSample = args[1] as Int,
                    sampleRate = args[2] as Int,
                    numberOfChannels = args[3] as Int,
                    numberOfFrames = args[4] as Int,
                )
            }
            return null
        }
    }
}