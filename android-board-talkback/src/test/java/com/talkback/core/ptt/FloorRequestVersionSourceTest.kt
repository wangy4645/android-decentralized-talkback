package com.talkback.core.ptt

import com.talkback.app.FloorRequestVersionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class FloorRequestVersionSourceTest {
    @Test
    fun v08_processRestart_skipsUnusedReservedVersions() {
        val store = ConcurrentHashMap<String, Long>()
        val first =
            ReservedSegmentFloorRequestVersionSource(
                migrationFloor = 1L,
                reserveChunk = 8L,
                loadReservedMax = { key -> store[key] ?: 0L },
                persistReservedMax = { key, value -> store[key] = value },
            )
        repeat(3) { first.next("CH", "M03") }
        assertEquals(8L, store.values.single())

        val second =
            ReservedSegmentFloorRequestVersionSource(
                migrationFloor = 1L,
                reserveChunk = 8L,
                loadReservedMax = { key -> store[key] ?: 0L },
                persistReservedMax = { key, value -> store[key] = value },
            )
        assertEquals(9L, second.next("CH", "M03"))
        assertEquals(16L, store.values.single())
    }

    @Test
    fun v09_firstPersistedSegment_usesMigrationFloor() {
        val store = ConcurrentHashMap<String, Long>()
        val migration =
            ReservedSegmentFloorRequestVersionSource(
                migrationFloor = ReservedSegmentFloorRequestVersionSource.PRODUCTION_MIGRATION_FLOOR,
                reserveChunk = ReservedSegmentFloorRequestVersionSource.PRODUCTION_RESERVE_CHUNK,
                loadReservedMax = { key -> store[key] ?: 0L },
                persistReservedMax = { key, value -> store[key] = value },
            )
        val first = migration.next("CH", "M03")
        assertEquals(ReservedSegmentFloorRequestVersionSource.PRODUCTION_MIGRATION_FLOOR, first)
        assertEquals(1_001_023L, store.values.single())
    }

    @Test
    fun v10_persistFailureOnLoad_doesNotSilentlyAllocate() {
        val source =
            ReservedSegmentFloorRequestVersionSource(
                migrationFloor = 1L,
                reserveChunk = 4L,
                loadReservedMax = { throw IllegalStateException("read failed") },
                persistReservedMax = { _, _ -> },
            )
        assertThrows(FloorRequestVersionPersistenceException::class.java) {
            source.next("CH", "M03")
        }
    }

    @Test
    fun v10_persistFailureOnWrite_doesNotSilentlyAllocate() {
        val store = ConcurrentHashMap<String, Long>()
        val source =
            ReservedSegmentFloorRequestVersionSource(
                migrationFloor = 1L,
                reserveChunk = 4L,
                loadReservedMax = { key -> store[key] ?: 0L },
                persistReservedMax = { _, _ ->
                    throw FloorRequestVersionPersistenceException("disk unavailable")
                },
            )
        assertThrows(FloorRequestVersionPersistenceException::class.java) {
            source.next("CH", "M03")
        }
        assertTrue(store.isEmpty())
    }

    @Test
    fun productionFactory_firstNextUsesMigrationFloor() {
        val context = RuntimeEnvironment.getApplication()
        val prefsName = "floor_request_version_reserved_test_${System.nanoTime()}"
        val source = FloorRequestVersionSources.createSharedPreferencesSource(context, prefsName)
        val version = source.next("CH-MIG", "M01")
        assertEquals(ReservedSegmentFloorRequestVersionSource.PRODUCTION_MIGRATION_FLOOR, version)
        context.deleteSharedPreferences(prefsName)
    }
}