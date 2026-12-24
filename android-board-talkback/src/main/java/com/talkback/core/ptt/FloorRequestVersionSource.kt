package com.talkback.core.ptt

/**
 * Monotonic local floor REQUEST version allocation, outliving a single [TalkbackCoordinator]
 * instance (F1.3.3).
 */
fun interface FloorRequestVersionSource {
    fun next(channelId: String, moduleId: String): Long
}

class FloorRequestVersionPersistenceException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)