package com.talkback.core.conference.runtime

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

/**
 * Device gate for libtalkback_opus_jni.so. Encode with Concentus, decode with the real JNI seam.
 * Run once on arm64-v8a and once on M01 armeabi-v7a.
 */
class NativeOpusDecoderSeamAndroidTest {
    private lateinit var store: OpusPayloadStore
    private lateinit var seam: NativeOpusDecoderSeam

    @Before
    fun setUp() {
        NativeOpusJni.ensureLoaded()
        store = OpusPayloadStore()
        seam = NativeOpusDecoderSeam(store)
    }

    @After
    fun tearDown() {
        seam.clearAll()
        seam.clearAll()
    }

    @Test
    fun sequentialFrames_keepDecoderStateAndEnergy() {
        val packets = encodeSequentialTone(frames = 6, frequencyHz = 440.0)
        seam.onPoolAllocated("S1", 1L)
        val sequentialLast = decodePacket("S1", 1L, packets.lastIndex.toLong(), packets)
        assertEquals(OpusCodecConstants.FRAME_SAMPLES_20MS, sequentialLast.size)
        assertTrue(energy(sequentialLast) > 0L)

        val coldStore = OpusPayloadStore()
        val coldSeam = NativeOpusDecoderSeam(coldStore)
        coldSeam.onPoolAllocated("S1", 1L)
        coldStore.put("S1", 1L, 0L, packets.last())
        val coldLast =
            coldSeam.decode("S1", 1L, 0L, nowMs = 0L)
                ?: error("cold decode failed")
        coldSeam.clearAll()
        assertTrue(maxAbsDiff(sequentialLast, coldLast.samples) > 0)
    }

    @Test
    fun staleEvict_keepsReplacementIncarnation() {
        val packet = OpusTestVectors.encodeTone(440.0)
        seam.onPoolAllocated("S1", 1L)
        seam.onPoolAllocated("S1", 2L)
        seam.evict("S1", 1L)
        store.put("S1", 2L, 7L, packet)
        val pcm = seam.decode("S1", 2L, 7L, nowMs = 0L)
        assertNotNull(pcm)
        assertEquals(OpusCodecConstants.FRAME_SAMPLES_20MS, pcm!!.samples.size)
        assertEquals(1, seam.physicalDecoderCount)
        seam.evict("S1", 2L)
        assertEquals(0, seam.physicalDecoderCount)
    }

    @Test
    fun fifthSeat_isTheCap() {
        repeat(MediaMixConstants.MAX_LIVE_DECODERS) { index ->
            seam.onPoolAllocated("S$index", 1L)
        }
        assertEquals(MediaMixConstants.MAX_LIVE_DECODERS, seam.physicalDecoderCount)
        seam.onPoolAllocated("S-extra", 1L)
        assertEquals(MediaMixConstants.MAX_LIVE_DECODERS, seam.physicalDecoderCount)
    }

    @Test
    fun corruptAndEmptyPackets_areFailuresWithoutPlc() {
        seam.onPoolAllocated("S1", 1L)
        store.put("S1", 1L, 1L, byteArrayOf(0x00, 0x01, 0x02, 0x03))
        assertNull(seam.decode("S1", 1L, 1L, nowMs = 0L))
        store.put("S1", 1L, 2L, byteArrayOf())
        assertNull(seam.decode("S1", 1L, 2L, nowMs = 0L))
        assertEquals(0L, seam.decodeSuccessCount)
        val packet = OpusTestVectors.encodeTone(880.0)
        store.put("S1", 1L, 3L, packet)
        val pcm = seam.decode("S1", 1L, 3L, nowMs = 0L)
        assertNotNull(pcm)
        assertTrue(energy(pcm!!.samples) > 0L)
    }

    private fun decodePacket(
        source: String,
        incarnationId: Long,
        targetSlot: Long,
        packets: List<ByteArray>,
    ): ShortArray {
        var decoded: ShortArray? = null
        packets.forEachIndexed { index, packet ->
            val slot = index.toLong()
            store.put(source, incarnationId, slot, packet)
            val pcm =
                seam.decode(source, incarnationId, slot, nowMs = 0L)
                    ?: error("decode failed slot=$slot")
            if (slot == targetSlot) {
                decoded = pcm.samples.copyOf()
            }
        }
        return decoded ?: error("missing slot $targetSlot")
    }

    private fun encodeSequentialTone(frames: Int, frequencyHz: Double): List<ByteArray> {
        val encoder = ConcentusOpusEncoderSeam()
        val samples = OpusCodecConstants.FRAME_SAMPLES_20MS
        return List(frames) { frame ->
            val pcm = ShortArray(samples)
            for (i in pcm.indices) {
                val t = (frame * samples + i).toDouble() / OpusCodecConstants.SAMPLE_RATE_HZ
                pcm[i] = (sin(2.0 * Math.PI * frequencyHz * t) * 8_000.0).toInt().toShort()
            }
            encoder.encode(pcm, sourceGeneration = 1L)
        }
    }

    private fun energy(samples: ShortArray): Long {
        var sum = 0L
        for (sample in samples) {
            sum += abs(sample.toInt())
        }
        return sum
    }

    private fun maxAbsDiff(left: ShortArray, right: ShortArray): Int {
        val count = minOf(left.size, right.size)
        var max = 0
        for (i in 0 until count) {
            val delta = abs(left[i].toInt() - right[i].toInt())
            if (delta > max) max = delta
        }
        return max
    }
}
