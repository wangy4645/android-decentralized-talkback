package com.talkback.core.ptt

enum class FloorCommitDiscardReason {
    NO_TOKEN,
    TOKEN_INVALID,
    VERSION_MISMATCH,
    STALE_GRANT,
    GRANT_CONFLICT,
    ADMISSION_MISMATCH,
}
