package com.talkback.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupAdmissionReadyObservationStoreTest {
    private val store = GroupAdmissionReadyObservationStore(ttlMs = 60_000L)
    private val sid = "grp:CH-01"

    @Test fun b1_05_capablePeerOmissionRevokesAfterActive() {
        store.applyFromHello(sid, "M02", declarationFieldPresent = true, declaredAdmissionId = "A", signalTimestampMs = 10L, senderOnlineSinceMs = 100L, nowMs = 10L)
        assertTrue(store.isReady(sid, "M02", 10L))
        store.applyFromHello(sid, "M02", declarationFieldPresent = false, declaredAdmissionId = null, signalTimestampMs = 20L, senderOnlineSinceMs = 100L, nowMs = 20L)
        assertFalse(store.isReady(sid, "M02", 20L))
        assertEquals(GroupAdmissionReadyObservationStatus.REVOKED, store.observation(sid, "M02", 20L)!!.status)
    }

    @Test fun b1_06_lateOlderSignalDoesNotRestoreReady() {
        store.applyFromHello(sid, "M02", true, "A", 50L, 100L, 50L)
        store.applyFromHello(sid, "M02", false, null, 80L, 100L, 80L)
        store.applyFromHello(sid, "M02", true, "A", 40L, 100L, 90L)
        assertFalse(store.isReady(sid, "M02", 90L))
    }

    @Test fun b1_03_legacyAbsentStaysUnknown() {
        store.applyFromHello(sid, "M02", false, null, 5L, 100L, 5L)
        assertEquals(GroupAdmissionReadyObservationStatus.UNKNOWN, store.observation(sid, "M02", 5L)!!.status)
        assertFalse(store.isReady(sid, "M02", 5L))
    }

    @Test fun b1_07_onlineSinceChangeRevokesUntilFreshActive() {
        store.applyFromHello(sid, "M02", true, "A", 10L, 100L, 10L)
        store.applyFromHello(sid, "M02", false, null, 20L, 200L, 20L)
        assertFalse(store.isReady(sid, "M02", 20L))
        store.applyFromHello(sid, "M02", true, "B", 30L, 200L, 30L)
        assertTrue(store.isReady(sid, "M02", 30L))
    }

    @Test fun b1_08_evictionAndSessionClear() {
        store.applyFromHello(sid, "M02", true, "A", 1L, 1L, 1L)
        store.clearMember(sid, "M02")
        assertEquals(null, store.observation(sid, "M02", 1L))
        store.applyFromHello(sid, "M03", true, "X", 2L, 2L, 2L)
        store.clearSession(sid)
        assertEquals(null, store.observation(sid, "M03", 2L))
    }

    @Test fun declarationExpiresAfterTtl() {
        store.applyFromHello(sid, "M02", true, "A", 1L, 1L, 1L)
        assertTrue(store.isReady(sid, "M02", 1L))
        assertFalse(store.isReady(sid, "M02", 1L + 61_000L))
        assertEquals(GroupAdmissionReadyObservationStatus.EXPIRED, store.observation(sid, "M02", 1L + 61_000L)!!.status)
    }
}