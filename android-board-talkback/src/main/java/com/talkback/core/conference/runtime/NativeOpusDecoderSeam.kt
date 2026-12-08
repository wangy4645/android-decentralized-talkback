package com.talkback.core.conference.runtime

/**
 * Pool-bound libopus decoder. Same seat, incarnation, and failure rules as [ConcentusOpusDecoderSeam].
 * The lock covers lookup, decode, and destroy so a handle cannot be freed while decode is in JNI.
 */
class NativeOpusDecoderSeam(
    private val payloadStore: OpusPayloadStore,
) : ProductOpusDecoderSeam {
    private data class DecoderEntry(
        val incarnationId: Long,
        val handle: Long,
    )

    private val lock = Any()
    private val decoders = linkedMapOf<String, DecoderEntry>()

    var decodeInvocationCount: Long = 0
        private set
    override var decodeSuccessCount: Long = 0
        private set
    var lastDecodeDurationUs: Long = 0
        private set

    val physicalDecoderCount: Int
        get() =
            synchronized(lock) {
                decoders.size
            }

    override fun onPoolAllocated(
        sourceIdentity: String,
        incarnationId: Long,
    ) {
        synchronized(lock) {
            val existing = decoders[sourceIdentity]
            if (existing != null && existing.incarnationId == incarnationId) {
                return
            }
            if (existing == null && decoders.size >= MediaMixConstants.MAX_LIVE_DECODERS) {
                return
            }
            if (existing != null) {
                NativeOpusJni.nativeDestroy(existing.handle)
                decoders.remove(sourceIdentity)
            }
            val handle =
                NativeOpusJni.nativeCreate(
                    OpusCodecConstants.SAMPLE_RATE_HZ,
                    OpusCodecConstants.CHANNELS,
                )
            if (handle == 0L) {
                return
            }
            decoders[sourceIdentity] =
                DecoderEntry(
                    incarnationId = incarnationId,
                    handle = handle,
                )
        }
    }

    override fun evict(
        sourceIdentity: String,
        incarnationId: Long,
    ) {
        synchronized(lock) {
            val cur = decoders[sourceIdentity]
            if (cur != null && cur.incarnationId == incarnationId) {
                decoders.remove(sourceIdentity)
                NativeOpusJni.nativeDestroy(cur.handle)
            }
        }
    }

    override fun evictSourceSeat(sourceIdentity: String) {
        synchronized(lock) {
            val cur = decoders.remove(sourceIdentity) ?: return
            NativeOpusJni.nativeDestroy(cur.handle)
        }
    }

    override fun clearAll() {
        synchronized(lock) {
            val handles = decoders.values.map { it.handle }
            decoders.clear()
            for (handle in handles) {
                NativeOpusJni.nativeDestroy(handle)
            }
        }
    }

    override fun decode(
        sourceIdentity: String,
        incarnationId: Long,
        mediaSlot: Long,
        nowMs: Long,
    ): PcmFrame? {
        val opus =
            payloadStore.take(sourceIdentity, incarnationId, mediaSlot)
                ?: return null
        synchronized(lock) {
            decodeInvocationCount += 1
            val entry = decoders[sourceIdentity] ?: return null
            if (entry.incarnationId != incarnationId) {
                return null
            }
            val pcm = ShortArray(OpusCodecConstants.FRAME_SAMPLES_20MS)
            val startNs = System.nanoTime()
            return try {
                val samplesDecoded =
                    NativeOpusJni.nativeDecode(
                        handle = entry.handle,
                        packet = opus,
                        pcm = pcm,
                        fec = false,
                    )
                lastDecodeDurationUs = (System.nanoTime() - startNs) / 1_000L
                if (samplesDecoded <= 0 || samplesDecoded > pcm.size) {
                    null
                } else {
                    decodeSuccessCount += 1
                    PcmFrame(
                        samples = if (samplesDecoded == pcm.size) pcm else pcm.copyOf(samplesDecoded),
                        usableForMix = true,
                    )
                }
            } catch (_: Exception) {
                lastDecodeDurationUs = (System.nanoTime() - startNs) / 1_000L
                null
            }
        }
    }
}
