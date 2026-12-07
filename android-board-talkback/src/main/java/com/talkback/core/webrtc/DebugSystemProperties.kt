package com.talkback.core.webrtc

/**
 * Cold-start debug flags read once in Application.onCreate.
 * Second argument to [read] is the default when the property is unset on device.
 */
internal object DebugSystemProperties {
    fun flagEnabled(
        key: String,
        defaultWhenUnset: Boolean,
    ): Boolean {
        val raw = read(key, if (defaultWhenUnset) "1" else "0").trim()
        // Empty value means "not set": keep the build default (candidate or daily).
        if (raw.isEmpty()) return defaultWhenUnset
        return raw == "1" || raw.equals("true", ignoreCase = true)
    }

    fun read(
        key: String,
        defaultValue: String,
    ): String =
        try {
            val clazz = Class.forName("android.os.SystemProperties")
            val get =
                clazz.getMethod(
                    "get",
                    String::class.java,
                    String::class.java,
                )
            (get.invoke(null, key, defaultValue) as? String) ?: defaultValue
        } catch (_: Throwable) {
            defaultValue
        }
}