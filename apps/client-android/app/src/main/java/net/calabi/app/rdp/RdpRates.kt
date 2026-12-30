package net.calabi.app.rdp

import java.util.Locale
import kotlin.math.roundToLong

internal data class RdpRates(val framesPerSecond: Double, val megabitsPerSecond: Double) {
    companion object {
        fun between(previous: LongArray, current: LongArray): RdpRates? {
            if (previous.size < 10 || current.size < 10) return null
            val elapsedMs = current[7] - previous[7]
            val presentedFrames = current[8] - previous[8]
            val receivedBytes = current[9] - previous[9]
            if (elapsedMs <= 0 || presentedFrames < 0 || receivedBytes < 0) return null
            return RdpRates(presentedFrames * 1000.0 / elapsedMs, receivedBytes * 0.008 / elapsedMs)
        }

        fun formatResolution(width: Long, height: Long): String =
            if (width > 0 && height > 0) "$width × $height" else "—"

        /** [cap] is the session's frame limit, shown after the measured rate. */
        fun formatFps(fps: Double?, cap: Int? = null): String =
            if (fps == null || !fps.isFinite() || fps < 0.0) "—"
            else if (cap != null && cap > 0) String.format(Locale.US, "%.1f@%d fps", fps, cap)
            else String.format(Locale.US, "%.1f fps", fps)

        fun formatBitrate(mbps: Double?): String {
            if (mbps == null || !mbps.isFinite() || mbps < 0.0) return "—"
            return if (mbps < 1.0) "${(mbps * 1000.0).roundToLong()} Kbps"
            else String.format(Locale.US, "%.2f Mbps", mbps)
        }

        fun formatDuration(ms: Long?): String {
            if (ms == null || ms < 0L) return "—"
            val totalSeconds = ms / 1000L
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return if (hours > 0L) String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            else String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
