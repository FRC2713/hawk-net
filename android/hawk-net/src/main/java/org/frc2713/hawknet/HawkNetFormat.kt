package org.frc2713.hawknet

import java.util.Locale

/** Text formatting shared by every HawkNet app and UI module. */
object HawkNetFormat {
    /** `512 B`, `1.5 KB` or `2.0 MB`. */
    fun bytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }
}
