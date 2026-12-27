package app.archivist

import java.time.LocalDateTime
import java.time.LocalTime

/** The decisions of the app, free of Android code so they can be tested on a computer. */
/** How bright a video can get, and whether that survives compressing. */
enum class Range { ORDINARY, HLG, HDR10, UNKEEPABLE }

object Rules {
    /** Smaller copies waiting to be checked may take this much; then the nights wait. */
    const val UNCHECKED_LIMIT = 10_000_000_000L

    /**
     * Minutes until the night's work may start: none from half an hour before the usual plug-in
     * time until wake-up, and otherwise however long it is until then.
     */
    /**
     * Seconds the coming night, or what is left of the present one, has for its own videos when
     * [before] seconds of other work come first.
     */
    fun nightSeconds(now: LocalDateTime, plugIn: LocalTime, wake: LocalTime, before: Long): Long {
        val inside = minutesUntilNight(now.toLocalTime(), plugIn, wake) == 0L
        val start = if (inside) now else next(plugIn, now)
        val end = next(wake, start)
        val free = now.plusSeconds(before)
        return java.time.Duration.between(if (free > start) free else start, end).seconds.coerceAtLeast(0)
    }

    /** How many of the first jobs are done within [room]. One is always begun, so never none of some. */
    fun fitting(times: List<Long>, room: Long): Int {
        var sum = 0L
        return times.takeWhile { sum += it; sum <= room }.size.coerceAtLeast(minOf(1, times.size))
    }

    fun minutesUntilNight(now: java.time.LocalTime, plugIn: java.time.LocalTime, wake: java.time.LocalTime): Long {
        val from = plugIn.minusMinutes(30)
        val inside = if (from <= wake) now >= from && now < wake else now >= from || now < wake
        if (inside) return 0
        return ((from.toSecondOfDay() - now.toSecondOfDay() + 86_400) % 86_400) / 60L
    }

    /**
     * Whether two small grey pictures of the same moment, [side] by [side], show different things.
     * Compression softens a picture a little everywhere; damage changes it a lot, in all of it or
     * in one part.
     */
    fun looksDifferent(a: IntArray, b: IntArray, side: Int): Boolean {
        val part = side / 4
        val sums = IntArray(16)
        for (i in a.indices) sums[(i / side / part) * 4 + (i % side) / part] += kotlin.math.abs(a[i] - b[i])
        return sums.sum() / a.size > 20 || sums.max() / (part * part) > 55
    }

    private const val DOLBY_PROFILE_8 = 0x100

    /**
     * Dolby Vision profile 8, what phones record, holds an ordinary HLG or HDR10 picture with Dolby's
     * tuning beside it: the picture is kept, the tuning is not. Its other profiles have no such
     * picture and are left alone. The numbers are Android's names for profiles and transfers.
     */
    /**
     * Whether the stored picture has 8 bits, whatever its colour tags say. Some apps write HDR (HLG)
     * tags on ordinary H.264 or H.265, and asking the decoder for 10 bits then gets no frame at all.
     * The numbers are Android's names for the profiles.
     */
    fun eightBit(codec: String, profile: Int) =
        codec == "hevc" && profile == 1 || codec == "avc" && profile in setOf(1, 2, 8, 65536, 524288)

    fun range(dolby: Boolean, profile: Int, transfer: Int): Range {
        val plain = when (transfer) {
            7 -> Range.HLG
            6 -> Range.HDR10
            else -> Range.ORDINARY
        }
        if (!dolby) return plain
        val readable = profile == DOLBY_PROFILE_8 || profile == 0 && plain == Range.HLG
        return if (readable && plain != Range.ORDINARY) plain else Range.UNKEEPABLE
    }

    /**
     * Android's record of an HDR10 screen (CTA-861.3) in the words x265 takes: the mastering display
     * and the brightest light levels. Null when the file does not say.
     */
    fun hdr10(info: ByteArray?): Pair<String, String>? {
        if (info == null || info.size < 25) return null
        val n = IntArray(12) { (info[1 + it * 2].toInt() and 255) or ((info[2 + it * 2].toInt() and 255) shl 8) }
        val (rx, ry, gx, gy, bx) = n
        val (by, wx, wy) = listOf(n[5], n[6], n[7])
        if (n[8] == 0) return null
        return "G($gx,$gy)B($bx,$by)R($rx,$ry)WP($wx,$wy)L(${n[8] * 10_000L},${n[9]})" to "${n[10]},${n[11]}"
    }

    private const val FULL_HD = 1920.0 * 1080.0

    /** Scales a bitrate given for 1080p60 to another picture size and frame rate. */
    fun scaled(bitrateAt1080p60: Int, width: Int, height: Int, fps: Float): Int {
        val pixels = width.toDouble() * height / FULL_HD
        val rate = if (fps > 0) fps.coerceIn(15f, 120f) else 30f
        return (bitrateAt1080p60 * pixels * (0.5 + 0.5 * rate / 60.0)).toInt()
    }

    fun bitrate(sizeBytes: Long, durationMs: Long): Long =
        if (durationMs > 0) sizeBytes * 8_000 / durationMs else 0

    const val LIMIT_WHY = "A bigger picture needs more data, so each size gets its own limit."

    /**
     * What a limit, which is given for 1080p at 60 frames per second, comes to at the usual sizes
     * filmed at 30, in the words shown under the slider.
     */
    fun limitInWords(threshold: Int): String {
        fun at(width: Int, height: Int) = String.format(java.util.Locale.US, "%.1f", scaled(threshold, width, height, 30f) / 1_000_000.0).removeSuffix(".0")
        return "4K: ${at(3840, 2160)} · 1080p: ${at(1920, 1080)} · 720p: ${at(1280, 720)} Mbit/s"
    }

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
        // Never tried or tested: judged by one that was, and how much longer efforts usually take.
        if (test(effort) <= 0) {
            val known = EFFORTS.firstOrNull { real(it) > 0 } ?: EFFORTS.firstOrNull { test(it) > 0 } ?: return 0f
            return expectedSpeed(known, hdr, test, real) * Tuning.timeAgainstFast(known) / Tuning.timeAgainstFast(effort)
        }
        val off = EFFORTS.filter { real(it) > 0 && test(it) > 0 }.map { real(it) / test(it) }
        return test(effort) * if (off.isNotEmpty()) off.average().toFloat() else if (hdr) 0.27f else 1f
    }

    /** What can be done with a video, by where it stands. Every screen that offers it asks here. */
    fun canCompress(status: Status?) = status !in setOf(Status.ENCODING, Status.REVIEW, Status.REPLACING, Status.DONE, Status.RESTORING)

    /**
     * Why a queued video that nobody paused is not being worked on. Everything here ends by itself,
     * except [declined] ("Not tonight") and [full], which say what the person can do.
     */
    fun waitingFor(urgent: Boolean, declined: Boolean, full: Boolean, night: Boolean, charging: Boolean, busy: Boolean): String = when {
        urgent -> "Waiting for its turn"
        full -> "Waiting for you to check finished videos"
        declined -> "Not set to run tonight"
        !night -> "Waiting until tonight"
        !charging -> "Waiting for the charger"
        busy -> "Waiting for its turn"
        else -> "Waiting until the phone is left alone"
    }

    /** Waiting for its turn, so it can be taken out again. */
    fun canTakeOut(status: Status?) = status == Status.PLANNED || status == Status.PAUSED

    /** Why a video that has not been tried yet is not recommended, in plain words. Null when it is fine. */
    fun whyNot(supported: Boolean, sizeBytes: Long, durationMs: Long, width: Int, height: Int, threshold: Int, gainsLittle: Boolean = false): String? {
        if (!supported) return "Archivist cannot compress this kind of video file."
        if (gainsLittle) return "A short test run shows it would shrink by less than 20 %, which is not worth the work."
        if (isAboveThreshold(sizeBytes, durationMs, width, height, 30f, threshold)) return null
        fun rate(bits: Long) = String.format(java.util.Locale.US, "%.1f", bits / 1_000_000.0)
        return "It is already lean: ${rate(bitrate(sizeBytes, durationMs))} Mbit/s, and your limit for this size is " +
            "${rate(scaled(threshold, width, height, 30f).toLong())}. There is little to gain."
    }

    /** For a video that was left alone: what the user can do about it, in plain words. */
    fun advice(note: String): String = when {
        note.startsWith("HDR10 or Dolby") -> "Archivist can keep this kind now. Try it again."
        note.startsWith("Slow motion") || note.startsWith("Has several sound") || note.startsWith("Its kind of sound") ||
            note.startsWith("A kind of Dolby") -> "Compressing would lose part of the video, so there is nothing to change here."
        note.startsWith("You removed") -> "Put it back whenever you like."
        note.startsWith("Would") || note.startsWith("Result was not") ->
            "It is already small for what it shows. A slower effort under Compress now may still gain a little."
        note.startsWith("Not enough") || note.startsWith("No space") -> "Free some room on the phone, then try again."
        else -> "You can try again, for this video only, with another choice under Compress now."
    }

    /**
     * What going ahead anyway can cost, for a video that was left alone. Null when it cannot be done:
     * its sound or its kind of HDR would not come through at all.
     */
    fun risk(note: String): String? = when {
        note.startsWith("Slow motion") -> "Slow motion may play at normal speed in some apps, or look less smooth."
        note.startsWith("Has several sound") -> "Only the first sound track is kept. The others are not in the new file."
        note.startsWith("Would") || note.startsWith("Result was not at least") ->
            "The new file may be only a little smaller. If it is not smaller at all, it is thrown away."
        else -> null
    }

    /** A short line about where it stands, or null when it has not been touched. */
    fun standing(status: Status?, urgent: Boolean): String? = when (status) {
        null -> null
        Status.PLANNED -> if (urgent) "Up next" else "In tonight's queue"
        Status.ENCODING -> "Compressing now"
        Status.PAUSED -> "Paused"
        Status.REVIEW -> "Waiting for your check under Review"
        Status.REPLACING -> "Being replaced"
        Status.RESTORING -> "Putting the original back"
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

    /** On a long video one whole percent can take minutes, so it gets a decimal to be seen moving. */
    fun percent(done: Float, durationMs: Long): String =
        if (durationMs < 90_000) "${(done * 100).toInt()} %"
        else String.format(java.util.Locale.US, "%.1f %%", kotlin.math.floor(done * 1000.0 + 0.001) / 10)

    /** Left alone because it would hardly get smaller, not because something went wrong. */
    fun alreadySmall(note: String?) = note != null && (note.startsWith("Would") || note.startsWith("Result was not"))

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
     * How long the encoder will need for the [held] frames it is still looking ahead at. Until
     * enough frames have come out to time them, the average over all frames [fed] stands in: the
     * first one out has all the looking ahead behind it, and taking that for the time of one frame
     * ended every piece after half a second.
     */
    fun flushMs(sinceStart: Long, sinceFirstOut: Long, fed: Int, held: Int): Long {
        val after = fed - held - 1
        return if (after >= 8) sinceFirstOut * held / after else sinceStart * held / fed.coerceAtLeast(1)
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

/** Notices that no new frame is being made, and says so once when it begins and once when it ends. */
class Stall(private val limit: Long = 120_000) {
    /** Zero while things move. */
    var minutes = 0
        private set
    private var stoppedAt = 0L
    private var looked = 0L

    /** [beat] is when something last moved. Waiting for the phone to cool is not being stuck. */
    fun check(now: Long, beat: Long, hot: Boolean): String? {
        // This is looked at every second. A long gap means Android held the whole app still.
        val held = if (looked > 0) now - looked else 0
        looked = now
        if (held >= limit) return "Android held the app still for ${held / 60_000} min"
        if (hot || now - beat < limit) {
            if (minutes == 0) return null
            minutes = 0
            return "Moving again after ${(beat - stoppedAt).coerceAtLeast(0) / 60_000} min"
        }
        val first = minutes == 0
        stoppedAt = beat
        minutes = ((now - beat) / 60_000).toInt().coerceAtLeast(1)
        return if (first) "No new frame for $minutes min, it may be stuck" else null
    }

    companion object {
        const val ADVICE = "It is noted in the log. Pause and resume to try again."
    }
}

enum class HistorySort(val label: String) { NEWEST("Newest"), OLDEST("Oldest"), SAVED("Most saved"), NAME("Name") }

/** What the History list can be ordered by, for one video. [saved] is 0 unless it was replaced. */
data class Past(val id: Long, val at: Long, val saved: Long, val name: String)

/** The order of the History list. Videos with no known date come last, the latest added first. */
fun <T> sortHistory(items: List<T>, by: HistorySort, past: (T) -> Past): List<T> {
    val newest = compareByDescending<T> { past(it).at }.thenByDescending { past(it).id }
    return when (by) {
        HistorySort.NEWEST -> items.sortedWith(newest)
        HistorySort.OLDEST -> items.sortedWith(compareBy<T> { past(it).at == 0L }.thenBy { past(it).at }.thenBy { past(it).id })
        HistorySort.SAVED -> items.sortedWith(compareByDescending<T> { past(it).saved }.then(newest))
        HistorySort.NAME -> items.sortedBy { past(it).name.lowercase() }
    }
}
