package com.talkback.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ChannelTaskPayloadsTest {
    @Test
    fun legacyAckPayloadWithoutAckedBy() {
        val payload = TaskAckPayload.decode("""{"taskId":"abc"}""")
        assertNotNull(payload)
        assertEquals("abc", payload!!.taskId)
        assertNull(payload.ackedBy)
    }

    @Test
    fun legacyClosePayloadWithoutAckedBy() {
        val payload = TaskClosePayload.decode("""{"taskId":"abc","phase":"CLOSED"}""")
        assertNotNull(payload)
        assertEquals("abc", payload!!.taskId)
        assertNull(payload.ackedBy)
    }

    @Test
    fun cumulativeAckRoundTrip() {
        val encoded = TaskAckPayload("t1", ackedBy = listOf("M01", "M03")).encode()
        val decoded = TaskAckPayload.decode(encoded)!!
        assertEquals("t1", decoded.taskId)
        assertEquals(listOf("M01", "M03"), decoded.ackedBy)
    }
}