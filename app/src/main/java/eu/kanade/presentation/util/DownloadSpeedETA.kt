package eu.kanade.presentation.util

import java.util.Locale

/**
 * Formats download speed + ETA for the active download row.
 * Example output: "1.2 MB/s · 2m 15s left".
 */
object DownloadSpeedETA {

    fun format(bytesPerSecond: Long, etaSeconds: Long): String {
        val parts = mutableListOf<String>()
        if (bytesPerSecond > 0) {
            parts.add(formatSpeed(bytesPerSecond))
        }
        if (etaSeconds >= 0) {
            parts.add("${formatDuration(etaSeconds)} left")
        }
        return parts.joinToString(" · ")
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        if (bytesPerSecond >= 1_048_576) {
            val mb = bytesPerSecond / 1_048_576.0
            return String.format(Locale.US, "%.1f MB/s", mb)
        }
        if (bytesPerSecond >= 1024) {
            val kb = bytesPerSecond / 1024.0
            return String.format(Locale.US, "%.0f KB/s", kb)
        }
        return String.format(Locale.US, "%d B/s", bytesPerSecond)
    }

    private fun formatDuration(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return when {
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> String.format(Locale.US, "%ds", s)
        }
    }
}
