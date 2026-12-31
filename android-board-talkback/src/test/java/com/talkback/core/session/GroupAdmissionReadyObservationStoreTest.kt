package com.talkback.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupAdmissionReadyObservationStoreTest {
    private val store = GroupAdmissionReadyObservationStore(retentionMs = 60_000L, successionFreshnessMs = 6_000L)
    private val sid = "grp:CH-01"
    private val scopeA = 1L
    private val scopeB = 2L
    private val m = "M02"
    private val id = java.util.UUID.randomUUID().toString()

    @Test fun b1_05_capablePeerOmissionRevokesAfterActive() {
        store.applyFromHello(sid, scopeA, m, true, id, 10L, 100L, 10L, 10L)
        assertTrue(store.isReady(sid, scopeA, m, 10L))
        store.applyFromHello(sid, scopeA, m, false, null, 20L, 100L, 20L, 20L)
        assertFalse(store.isSuccessionEligible(sid, scopeA, m, 20L, 20L))
        assertEquals(GroupAdmissionReadyObservationStatus.REVOKED, store.observation(sid, scopeA, m, 20L)!!.status)
    }

    @Test fun probe_delayedAfterRevoke_staysRevoked() {
        store.applyFromHello(sid, scopeA, m, true, id, 100L, 10L, 1L, 1L)
        store.applyFromHello(sid, scopeA, m, false, null, 110L, 10L, 2L, 2L)
        store.applyFromHello(sid, scopeA, m, true, id, 105L, 10L, 3L, 3L)
        assertEquals(GroupAdmissionReadyObservationStatus.REVOKED, store.observation(sid, scopeA, m, 4L)!!.status)
    }

    @Test fun probe_sameTimestampAfterRevoke_staysRevoked() {
        store.applyFromHello(sid, scopeA, m, true, id, 100L, 10L, 1L, 1L)
        store.applyFromHello(sid, scopeA, m, false, null, 110L, 10L, 2L, 2L)
        store.applyFromHello(sid, scopeA, m, true, id, 110L, 10L, 3L, 3L)
        assertEquals(GroupAdmissionReadyObservationStatus.REVOKED, store.observation(sid, scopeA, m, 4L)!!.status)
    }

    @Test fun probe_delayedAfterRevokeMember_staysRevoked() {
        store.applyFromHello(sid, scopeA, m, true, id, 100L, 10L, 1L, 1L)
        store.applyFromHello(sid, scopeA, m, false, null, 110L, 10L, 2L, 2L)
        store.revokeMember(sid, scopeA, m, 2L, 2L)
        store.applyFromHello(sid, scopeA, m, true, id, 105L, 10L, 3L, 3L)
        assertEquals(GroupAdmissionReadyObservationStatus.REVOKED, store.observation(sid, scopeA, m, 4L)!!.status)
    }

    @Test fun b1_1_sessionRebuild_newScopeStartsUnknown() {
        store.applyFromHello(sid, scopeA, m, true, id, 1L, 1L, 1L, 1L)
        store.clearSession(sid)
        assertEquals(null, store.observation(sid, scopeB, m, 2L))
        store.applyFromHello(sid, scopeB, m, true, id, 105L, 10L, 3L, 3L)
        assertTrue(store.isSuccessionEligible(sid, scopeB, m, 3L, 3L))
    }

    @Test fun b1_1_oldScopeLateHelloDoesNotAffectNewScope() {
        store.applyFromHello(sid, scopeA, m, true, id, 100L, 10L, 1L, 1L)
        store.clearSession(sid)
        store.applyFromHello(sid, scopeB, m, false, null, 50L, 10L, 2L, 2L)
        assertFalse(store.isSuccessionEligible(sid, scopeB, m, 2L, 2L))
        store.applyFromHello(sid, scopeA, m, true, id, 95L, 10L, 3L, 3L)
        assertFalse(store.isSuccessionEligible(sid, scopeB, m, 3L, 3L))
    }

    @Test fun b1_1_duplicateReadySameTimestampDoesNotExtendFreshness() {
        store.applyFromHello(sid, scopeA, m, true, id, 10L, 1L, 10L, 1_000L)
        store.applyFromHello(sid, scopeA, m, true, id, 10L, 1L, 10L, 8_000L)
        assertFalse(store.isSuccessionEligible(sid, scopeA, m, 10L, 8_000L))
        assertTrue(store.isReady(sid, scopeA, m, 10L))
    }

    @Test fun b1_1_staleSuccessionFreshnessNotEligible() {
        store.applyFromHello(sid, scopeA, m, true, id, 1L, 1L, 1L, 1_000L)
        assertTrue(store.isSuccessionEligible(sid, scopeA, m, 1L, 1_000L))
        assertFalse(store.isSuccessionEligible(sid, scopeA, m, 1L, 8_000L))
    }

    @Test fun b1_03_legacyAbsentStaysUnknown() {
        store.applyFromHello(sid, scopeA, m, false, null, 5L, 100L, 5L, 5L)
        assertEquals(GroupAdmissionReadyObservationStatus.UNKNOWN, store.observation(sid, scopeA, m, 5L)!!.status)
    }

    @Test fun b112_01_peerAheadAfterEvict_lateReadyRejected() {
        store.applyFromHello(sid, scopeA, m, true, id, 100L, 10L, 1L, 1L)
        store.revokeMember(sid, scopeA, m, 1L, 1L)
        store.applyFromHello(sid, scopeA, m, true, id, 105L, 10L, 2L, 2L)
        assertFalse(store.isSuccessionEligible(sid, scopeA, m, 2L, 2L))
        assertEquals(GroupAdmissionReadyObservationStatus.REVOKED, store.observation(sid, scopeA, m, 2L)!!.status)
    }

    @Test fun b112_02_lateOldHelloAfterRosterRelease_staysIneligible() {
        store.applyFromHello(sid, scopeA, m, true, id, 100L, 10L, 1L, 1L)
        store.revokeMember(sid, scopeA, m, 1L, 1L)
        store.releaseRosterEvictionTombstone(sid, scopeA, m)
        store.applyFromHello(sid, scopeA, m, true, id, 95L, 10L, 2L, 2L)
        assertFalse(store.isSuccessionEligible(sid, scopeA, m, 2L, 2L))
    }

    @Test fun b112_05_newAdmissionCycleRestoresAfterRosterRelease() {
        val id2 = java.util.UUID.randomUUID().toString()
        store.applyFromHello(sid, scopeA, m, true, id, 100L, 10L, 1L, 1L)
        store.revokeMember(sid, scopeA, m, 1L, 1L)
        store.releaseRosterEvictionTombstone(sid, scopeA, m)
        store.applyFromHello(sid, scopeA, m, true, id2, 110L, 10L, 2L, 2L)
        assertTrue(store.isSuccessionEligible(sid, scopeA, m, 2L, 2L))
    }

    @Test fun b112_07_releaseTombstone_keepsHealthyReady() {
        store.applyFromHello(sid, scopeA, m, true, id, 50L, 10L, 1L, 1L)
        assertTrue(store.isSuccessionEligible(sid, scopeA, m, 1L, 1L))
        store.releaseRosterEvictionTombstone(sid, scopeA, m)
        assertTrue(store.isSuccessionEligible(sid, scopeA, m, 1L, 1L))
    }

    @Test fun b112_03_equalTimestampExplicitNullRevokesReady() {
        store.applyFromHello(sid, scopeA, m, true, id, 50L, 10L, 1L, 1L)
        store.applyFromHello(sid, scopeA, m, true, null, 50L, 10L, 1L, 1L)
        assertEquals(GroupAdmissionReadyObservationStatus.REVOKED, store.observation(sid, scopeA, m, 1L)!!.status)
    }

    @Test fun b112_01_preEvictionSenderTimestamp_rejectedAfterEvict() {
        store.applyFromHello(sid, scopeA, m, true, id, 100L, 10L, 1L, 1L)
        store.revokeMember(sid, scopeA, m, 1L, 1L)
        store.applyFromHello(sid, scopeA, m, true, id, 98L, 10L, 2L, 2L)
        assertFalse(store.isSuccessionEligible(sid, scopeA, m, 2L, 2L))
    }

    @Test fun declarationExpiresAfterRetention() {
        store.applyFromHello(sid, scopeA, m, true, id, 1L, 1L, 1L, 1L)
        assertTrue(store.isReady(sid, scopeA, m, 1L))
        assertEquals(
            GroupAdmissionReadyObservationStatus.EXPIRED,
            store.observation(sid, scopeA, m, 1L + 61_000L)!!.status,
        )
    }
}