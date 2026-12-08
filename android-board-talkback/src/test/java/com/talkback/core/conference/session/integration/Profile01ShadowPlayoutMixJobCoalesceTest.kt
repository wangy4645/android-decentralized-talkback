package com.talkback.core.conference.session.integration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.ArrayBlockingQueue

class Profile01ShadowPlayoutMixJobCoalesceTest {
    @Test
    fun emptyQueue_keepsOfferedTick() {
        val queue = ArrayBlockingQueue<Long>(1)
        Profile01ShadowPlayoutClockSeam.enqueueLatestMixJob(queue, 100L)
        assertEquals(100L, queue.poll())
        assertNull(queue.poll())
    }

    @Test
    fun fullQueue_replacesWithLatestTick() {
        val queue = ArrayBlockingQueue<Long>(1)
        Profile01ShadowPlayoutClockSeam.enqueueLatestMixJob(queue, 100L)
        Profile01ShadowPlayoutClockSeam.enqueueLatestMixJob(queue, 120L)
        Profile01ShadowPlayoutClockSeam.enqueueLatestMixJob(queue, 140L)
        assertEquals(140L, queue.poll())
        assertNull(queue.poll())
    }

    @Test
    fun busyWorkerPattern_latestTickSurvivesForImmediatePickup() {
        // Simulate: worker already took tick 100; deadline thread keeps publishing while busy.
        val queue = ArrayBlockingQueue<Long>(1)
        Profile01ShadowPlayoutClockSeam.enqueueLatestMixJob(queue, 120L)
        Profile01ShadowPlayoutClockSeam.enqueueLatestMixJob(queue, 140L)
        // Worker finishes previous mix and polls immediately — must not idle another 20 ms.
        assertEquals(140L, queue.poll())
    }
}
