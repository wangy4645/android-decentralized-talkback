package com.talkback.core.ptt

import java.util.UUID

@JvmInline
value class FloorAdmissionId(val value: String) {
    init {
        require(value.isNotBlank()) { "FloorAdmissionId must be non-blank" }
    }

    companion object {
        fun generate(): FloorAdmissionId = FloorAdmissionId(UUID.randomUUID().toString())

        fun parse(raw: String?): FloorAdmissionId? =
            raw?.takeIf { it.isNotBlank() }?.let { FloorAdmissionId(it) }
    }
}