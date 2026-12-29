package com.talkback.core.channeltask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelTaskFanoutLimiterTest {
    @Test
    fun terminalRetryStopsAfterBudget() {
        val limiter = ChannelTaskFanoutLimiter()
        limiter.scheduleTerminalRetries("t1", bursts = 2)
        assertTrue(limiter.tryConsumeTerminalRetry("t1"))
        assertTrue(limiter.tryConsumeTerminalRetry("t1"))
        assertFalse(limiter.tryConsumeTerminalRetry("t1"))
        repeat(60) {
            assertFalse(limiter.tryConsumeTerminalRetry("t1"))
        }
    }

    @Test
    fun progressRetryDoesNotFallThroughToUnlimited() {
        val limiter = ChannelTaskFanoutLimiter()
        limiter.scheduleProgressRetries("t1", bursts = 2)
        var sent = 0
        repeat(60) { tick ->
            if (limiter.tryConsumeProgressRetry("t1", tick * 1_000L)) sent++
        }
        assertEquals(2, sent)
    }
}