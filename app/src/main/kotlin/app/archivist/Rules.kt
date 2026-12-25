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

    /** The newest result counts for half, so the guess follows the phone without jumping around. */
    fun blend(old: Float, new: Float) = if (old > 0) (old + new) / 2 else new

    /**
     * Frames per second to expect. A real result for this effort counts most. Otherwise the speed
     * test is corrected by how far off it was at other efforts. The test picture is easy: on a
     * Pixel 9, real HDR video is about 3.7 times slower.
     */
    fun expectedSpeed(effort: String, hdr: Boolean, test: (String) -> Float, real: (String) -> Float): Float {
        if (real(effort) > 0) return real(effort)
        val off = EFFORTS.filter { real(it) > 0 && test(it) > 0 }.map { real(it) / test(it) }
        return test(effort) * if (off.isNotEmpty()) off.average().toFloat() else if (hdr) 0.27f else 1f
    }

    /** What can be done with a video, by where it stands. Every screen that offers it asks here. */
    fun canCompress(status: Status?) = status !in setOf(Status.ENCODING, Status.REVIEW, Status.REPLACING, Status.DONE)

    /** Waiting for its turn, so it can be taken out again. */
    fun canTakeOut(status: Status?) = status == Status.PLANNED || status == Status.PAUSED

    /** A short line about where it stands, or null when it has not been touched. */
    fun standing(status: Status?, urgent: Boolean): String? = when (status) {
        null -> null
        Status.PLANNED -> if (urgent) "Up next" else "In tonight's queue"
        Status.ENCODING -> "Compressing now"
        Status.PAUSED -> "Paused"
        Status.REVIEW -> "Waiting for your check under Review"
        Status.REPLACING -> "Being replaced"
        Status.DONE -> "Already compressed"
        Status.SKIPPED -> "Not compressed"
        Status.REJECTED -> "You kept the original"
        Status.RESTORED -> "Original put back"
    }

    /** A watched folder includes the folders inside it. All paths end with a slash. */
    fun isWatched(folder: String, watched: Set<String>) = watched.any { folder.startsWith(it) }

    /** Adding a folder makes the ones inside it unnecessary. */
    fun addFolder(watched: Set<String>, folder: String) = watched.filterNot { it.startsWith(folder) }.toSet() + folder

    /** The next level below [here], out of all folders with videos. The top is "". */
    fun subfolders(all: List<String>, here: String): List<String> = all
        .filter { it.startsWith(here) && it.length > here.length && it != "/" }
        .map { here + it.removePrefix(here).substringBefore('/') + "/" }
        .distinct().sortedBy { it.lowercase() }

    fun parentFolder(folder: String): String = folder.trimEnd('/').substringBeforeLast('/', "").let { if (it == "") "" else "$it/" }

    /** A result is only offered if it saves at least 20 %. */
    fun savesEnough(original: Long, output: Long) = output > 0 && output <= original * 8 / 10

    /** The middle of the recent plug-in times (seconds of the day), counting past midnight as late evening. */
    fun typicalTime(seconds: List<Int>): Int {
        val shifted = seconds.map { if (it < 12 * 3600) it + 24 * 3600 else it }.sorted()
        return shifted[shifted.size / 2] % (24 * 3600)
    }

    fun next(time: LocalTime, now: LocalDateTime): LocalDateTime {
        val today = now.toLocalDate().atTime(time)
        return if (today.isAfter(now)) today else today.plusDays(1)
    }

    /** How many places of a video are tried for a forecast. */
    fun sampleCount(durationMs: Long) = (durationMs / 20_000).toInt().coerceIn(5, 20)

    /** How far a forecast may be off, as a share: more when the samples differ a lot from each other. */
    fun uncertainty(samples: List<Double>): Double {
        val mean = samples.average()
        if (samples.size < 2 || mean <= 0) return 0.2
        val spread = kotlin.math.sqrt(samples.sumOf { (it - mean) * (it - mean) } / (samples.size - 1))
        return (1.5 * spread / kotlin.math.sqrt(samples.size.toDouble()) / mean).coerceIn(0.1, 0.5)
    }

    /**
     * Shorter sections where encoding is slow, so that each takes about four minutes at most:
     * Android may give only ten minutes at a time, and an unfinished section is lost.
     */
    fun sectionUs(usual: Long, speed: Float, probe: Probe, spec: Spec): Long {
        if (speed <= 0 || probe.fps <= 0) return usual
        val (w, h) = spec.outputSize(probe.width, probe.height)
        val secondsPerSecond = probe.fps * (w * h / (1920f * 1080f)) / speed
        return (240_000_000L / secondsPerSecond).toLong().coerceIn(minOf(2_000_000L, usual), usual)
    }
}
