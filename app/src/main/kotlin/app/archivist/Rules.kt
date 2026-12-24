package app.archivist

import java.time.LocalDateTime
import java.time.LocalTime

/** The decisions of the app, free of Android code so they can be tested on a computer. */
object Rules {
    private const val FULL_HD = 1920.0 * 1080.0

    /** Scales a bitrate given for 1080p60 to another picture size and frame rate. */
    fun scaled(bitrateAt1080p60: Int, width: Int, height: Int, fps: Float): Int {
        val pixels = width.toDouble() * height / FULL_HD
        val rate = if (fps > 0) fps.coerceIn(15f, 120f) else 30f
        return (bitrateAt1080p60 * pixels * (0.5 + 0.5 * rate / 60.0)).toInt()
    }

    fun bitrate(sizeBytes: Long, durationMs: Long): Long =
        if (durationMs > 0) sizeBytes * 8_000 / durationMs else 0

    fun isAboveThreshold(sizeBytes: Long, durationMs: Long, width: Int, height: Int, fps: Float, threshold: Int) =
        width > 0 && height > 0 && bitrate(sizeBytes, durationMs) > scaled(threshold, width, height, fps)

    fun expectedSize(durationMs: Long, videoBitrate: Int): Long = (videoBitrate + 192_000L) * durationMs / 8_000

    /** A result is only offered if it saves at least 20 %. */
    fun savesEnough(original: Long, output: Long) = output > 0 && output <= original * 8 / 10

    /** The middle of the recent plug-in times (seconds of the day), counting past midnight as late evening. */
    fun typicalTime(seconds: List<Int>): Int {
        val shifted = seconds.map { if (it < 12 * 3600) it + 24 * 3600 else it }.sorted()
        return shifted[shifted.size / 2] % (24 * 3600)
    }

    /** The most careful effort that encodes [frames] within [seconds]; "fast" if none does, "medium" if nothing was measured. */
    fun effortFor(speeds: Map<String, Float>, frames: Int, seconds: Long): String =
        speeds.entries.lastOrNull { it.value > 0 && frames / it.value <= seconds }?.key
            ?: if (speeds.values.any { it > 0 }) "fast" else "medium"

    fun next(time: LocalTime, now: LocalDateTime): LocalDateTime {
        val today = now.toLocalDate().atTime(time)
        return if (today.isAfter(now)) today else today.plusDays(1)
    }
}
