package org.webrtc

import com.talkback.core.webrtc.PostApmPcmDispatcher
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Verifies production bridge forwards POST PCM into PostApmPcmDispatcher (not a no-op stub). */
@RunWith(RobolectricTestRunner::class)
class TalkbackApmPcmProductionBridgeDeskTest {
    @Test
    fun onPcm16Frame_forwardsToRegisteredSink() {
        var sinkFrames = 0
        var sinkSamples = 0
        val release =
            PostApmPcmDispatcher.acquire(
                object : com.talkback.core.webrtc.LocalOutboundPcmSink {
                    override fun onPcm(
                        buffer: ByteBuffer,
                        bitsPerSample: Int,
                        sampleRate: Int,
                        channels: Int,
                        frames: Int,
                    ) {
                        sinkFrames++
                        sinkSamples += frames * channels
                    }
                },
            )
        try {
            val frames = 480
            val pcm = ShortArray(frames) { (it % 97).toShort() }
            val bytes = ByteArray(frames * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm)
            TalkbackApmPcmProduction.onPcm16Frame(bytes, 48_000, 1, frames)
            assertEquals(1, sinkFrames)
            assertEquals(frames, sinkSamples)
        } finally {
            release.invoke()
        }
        assertTrue(sinkFrames > 0)
    }
}