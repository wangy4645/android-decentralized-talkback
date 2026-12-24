package com.talkback.app

import android.content.Context
import com.talkback.core.ptt.FloorRequestVersionPersistenceException
import com.talkback.core.ptt.FloorRequestVersionSource
import com.talkback.core.ptt.ReservedSegmentFloorRequestVersionSource
import java.util.concurrent.ConcurrentHashMap

object FloorRequestVersionSources {
    private const val PREFS_NAME = "floor_request_version_reserved"

    @Volatile
    private var production: FloorRequestVersionSource? = null

    fun production(applicationContext: Context): FloorRequestVersionSource =
        production
            ?: synchronized(this) {
                production
                    ?: createSharedPreferencesSource(applicationContext.applicationContext).also {
                        production = it
                    }
            }

    fun createInMemoryForTests(): ReservedSegmentFloorRequestVersionSource {
        val store = ConcurrentHashMap<String, Long>()
        return ReservedSegmentFloorRequestVersionSource(
            migrationFloor = ReservedSegmentFloorRequestVersionSource.TEST_MIGRATION_FLOOR,
            reserveChunk = ReservedSegmentFloorRequestVersionSource.TEST_RESERVE_CHUNK,
            loadReservedMax = { key -> store[key] ?: 0L },
            persistReservedMax = { key, value -> store[key] = value },
        )
    }

    fun createSharedPreferencesSource(
        applicationContext: Context,
        prefsName: String = PREFS_NAME,
    ): FloorRequestVersionSource {
        val prefs =
            applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        return ReservedSegmentFloorRequestVersionSource(
            migrationFloor = ReservedSegmentFloorRequestVersionSource.PRODUCTION_MIGRATION_FLOOR,
            reserveChunk = ReservedSegmentFloorRequestVersionSource.PRODUCTION_RESERVE_CHUNK,
            loadReservedMax = { key ->
                try {
                    prefs.getLong(key, 0L)
                } catch (e: Exception) {
                    throw FloorRequestVersionPersistenceException(
                        "read failed for floor request version key=$key",
                        e,
                    )
                }
            },
            persistReservedMax = { key, value ->
                if (!prefs.edit().putLong(key, value).commit()) {
                    throw FloorRequestVersionPersistenceException(
                        "commit failed for floor request version key=$key reservedMax=$value",
                    )
                }
            },
        )
    }

    fun resetProductionForTest() {
        production = null
    }
}