package com.talkback.core.ptt

import java.util.concurrent.ConcurrentHashMap

/**
 * Reserves fixed-size version segments: persist the segment upper bound, then allocate from RAM.
 * After process restart, any unused versions in the last persisted segment are skipped.
 */
class ReservedSegmentFloorRequestVersionSource(
    private val migrationFloor: Long,
    private val reserveChunk: Long,
    private val loadReservedMax: (storageKey: String) -> Long,
    private val persistReservedMax: (storageKey: String, reservedMax: Long) -> Unit,
) : FloorRequestVersionSource {

    private data class ActiveSegment(
        var reservedMax: Long,
        var nextToIssue: Long,
    )

    private val active = ConcurrentHashMap<String, ActiveSegment>()
    private val locks = ConcurrentHashMap<String, Any>()

    override fun next(channelId: String, moduleId: String): Long {
        val key = storageKey(channelId, moduleId)
        val lock = locks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            var segment = active[key]
            if (segment == null || segment.nextToIssue > segment.reservedMax) {
                segment = openNextSegment(key)
                active[key] = segment
            }
            val issued = segment.nextToIssue
            segment.nextToIssue = issued + 1L
            return issued
        }
    }

    private fun openNextSegment(key: String): ActiveSegment {
        val persisted =
            try {
                loadReservedMax(key)
            } catch (e: Exception) {
                throw FloorRequestVersionPersistenceException(
                    "Failed to load floor request version reservedMax key=$key",
                    e,
                )
            }
        val segmentStart =
            if (persisted == 0L) {
                migrationFloor
            } else {
                persisted + 1L
            }
        val newReservedMax =
            if (persisted == 0L) {
                migrationFloor + reserveChunk - 1L
            } else {
                persisted + reserveChunk
            }
        try {
            persistReservedMax(key, newReservedMax)
        } catch (e: Exception) {
            throw FloorRequestVersionPersistenceException(
                "Failed to persist floor request version reservedMax=$newReservedMax key=$key",
                e,
            )
        }
        return ActiveSegment(reservedMax = newReservedMax, nextToIssue = segmentStart)
    }

    companion object {
        const val PRODUCTION_RESERVE_CHUNK = 1024L
        const val PRODUCTION_MIGRATION_FLOOR = 1_000_000L
        const val TEST_RESERVE_CHUNK = 1024L
        const val TEST_MIGRATION_FLOOR = 1L

        fun storageKey(channelId: String, moduleId: String): String = "$channelId|$moduleId"
    }
}