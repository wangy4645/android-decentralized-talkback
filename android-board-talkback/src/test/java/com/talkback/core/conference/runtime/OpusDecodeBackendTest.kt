package com.talkback.core.conference.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpusDecodeBackendTest {
    @Test
    fun unsetRequest_staysConcentus() {
        assertEquals(
            OpusDecodeBackend.BACKEND_CONCENTUS,
            OpusDecodeBackend.actualBackend(requestedNative = false, nativeLoaded = true),
        )
    }

    @Test
    fun nativeRequestWithoutLibrary_staysConcentus() {
        assertEquals(
            OpusDecodeBackend.BACKEND_CONCENTUS,
            OpusDecodeBackend.actualBackend(requestedNative = true, nativeLoaded = false),
        )
    }

    @Test
    fun nativeRequestWithLibrary_selectsNative() {
        assertEquals(
            OpusDecodeBackend.BACKEND_NATIVE,
            OpusDecodeBackend.actualBackend(requestedNative = true, nativeLoaded = true),
        )
    }

    @Test
    fun jvmCreate_doesNotLoadNative() {
        val assembly = OpusDecodeBackend.create(OpusPayloadStore())
        assertEquals(OpusDecodeBackend.BACKEND_CONCENTUS, assembly.actual)
        assertTrue(assembly.seam is ConcentusOpusDecoderSeam)
    }
}
