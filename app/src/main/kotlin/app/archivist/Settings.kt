package app.archivist

import android.content.Context
import java.time.LocalTime

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var folders: Set<String>
        get() = prefs.getStringSet("folders", emptySet())!!.toSet()
        set(v) = prefs.edit().putStringSet("folders", v).apply()

    var effort: String
        get() = prefs.getString("effortChoice", null)?.takeIf { it in EFFORTS } ?: RECOMMENDED_EFFORT
        set(v) = prefs.edit().putString("effortChoice", v).apply()

    /** The quality number for videos of this size, as used at "fast". */
    fun quality(size: Size): Int = prefs.getInt("qualityRf_${size.name}", size.usual).coerceIn(QUALITY_RANGE)

    fun setQuality(size: Size, value: Int) = prefs.edit().putInt("qualityRf_${size.name}", value).apply()

    /** The preset in use, or null when the numbers were set one by one. */
    val preset: Preset?
        get() = Preset.entries.firstOrNull { p -> Size.entries.all { quality(it) == it.usual + p.step } }

    /** The number for [effort] at the chosen quality: slower efforts keep their distance. */
    fun crfFor(effort: String, size: Size = Size.FHD) = Tuning.crf(effort) + (quality(size) - RECOMMENDED_QUALITY)

    /** Follows effort and quality. Only tests override it. */
    var crf: Float
        get() = prefs.getFloat("quality", crfFor(effort))
        set(v) = prefs.edit().putFloat("quality", v).apply()

    var historySort: HistorySort
        get() = HistorySort.entries.firstOrNull { it.name == prefs.getString("historySort", null) } ?: HistorySort.NEWEST
        set(v) = prefs.edit().putString("historySort", v.name).apply()

    var shortSide: Int
        get() = prefs.getInt("shortSide", 0)
        set(v) = prefs.edit().putInt("shortSide", v).apply()

    var softwareAtNight: Boolean
        get() = prefs.getBoolean("softwareNight", true)
        set(v) = prefs.edit().putBoolean("softwareNight", v).apply()

    var softwareNow: Boolean
        get() = prefs.getBoolean("softwareNow", false)
        set(v) = prefs.edit().putBoolean("softwareNow", v).apply()

    var learnHours: Boolean
        get() = prefs.getBoolean("learnHours", true)
        set(v) = prefs.edit().putBoolean("learnHours", v).apply()

    /** Recent plug-in times, as seconds of the day. */
    var plugInHistory: List<Int>
        get() = prefs.getString("plugIns", "")!!.split(',').mapNotNull { it.toIntOrNull() }
        set(v) = prefs.edit().putString("plugIns", v.takeLast(14).joinToString(",")).apply()

    /** Measured software speed in 1080p frames per second, by effort. 0 if unknown. */
    fun speed(effort: String): Float = prefs.getFloat("fps_$effort", 0f)

    fun setSpeed(effort: String, fps: Float) = prefs.edit().putFloat("fps_$effort", fps).apply()

    /** What real compressions managed, in the same unit, apart for HDR and ordinary videos. */
    fun realSpeed(effort: String, hdr: Boolean): Float = prefs.getFloat("real_${effort}_$hdr", 0f)

    fun learnSpeed(effort: String, hdr: Boolean, fps: Float) =
        prefs.edit().putFloat("real_${effort}_$hdr", Rules.blend(realSpeed(effort, hdr), fps)).apply()

    /** The best guess for this phone and kind of video. 0 if nothing is known. */
    fun expectedSpeed(effort: String, hdr: Boolean): Float =
        Rules.expectedSpeed(effort, hdr, ::speed) { realSpeed(it, hdr) }

    /** Light, dark or the phone's own choice, as a [android.app.UiModeManager] night mode. */
    var theme: Int
        get() = prefs.getInt("theme", android.app.UiModeManager.MODE_NIGHT_AUTO)
        set(v) = prefs.edit().putInt("theme", v).apply()

    /** When the last night's work finished its latest video. 0 if never. */
    /** When the user was last told that results wait to be checked. */
    var remindedAt: Long
        get() = prefs.getLong("remindedAt", 0)
        set(v) = prefs.edit().putLong("remindedAt", v).apply()

    /** Replaced videos found to be something else when their original was due to go. */
    var changed: Set<String>
        get() = prefs.getStringSet("changed", emptySet())!!.toSet()
        set(v) = prefs.edit().putStringSet("changed", v).apply()

    /** Compressed videos get a note in the file, so they are never compressed twice. */
    var tagCompressed: Boolean
        get() = prefs.getBoolean("tagCompressed", true)
        set(v) {
            // What was replaced while it was off is still to be noted.
            if (v && !tagCompressed) earlierMarked = false
            prefs.edit().putBoolean("tagCompressed", v).apply()
        }

    /** The same for originals left alone because they would hardly shrink. */
    var tagSmall: Boolean
        get() = prefs.getBoolean("tagSmall", true)
        set(v) = prefs.edit().putBoolean("tagSmall", v).apply()

    /** The videos compressed before there were marks have been marked. */
    var earlierMarked: Boolean
        get() = prefs.getBoolean("earlierMarked", false)
        set(v) = prefs.edit().putBoolean("earlierMarked", v).apply()

    val nightAt: Long get() = prefs.getLong("nightAt", 0)

    /** How much smaller that night's videos came out, together. */
    val nightSaved: Long get() = prefs.getLong("nightSaved", 0)

    fun addNightResult(saved: Long, now: Long = System.currentTimeMillis()) {
        // Videos finished within half a day of each other belong to the same night.
        val before = if (now - nightAt < 12 * 3_600_000L) nightSaved else 0
        prefs.edit().putLong("nightAt", now).putLong("nightSaved", before + saved).apply()
    }

    /** Turn HDR videos into ordinary ones. Off, because the extra light is gone for good. */
    var hdrToSdr: Boolean
        get() = prefs.getBoolean("hdrToSdr", false)
        set(v) = prefs.edit().putBoolean("hdrToSdr", v).apply()

    /** The small progress marker Android shows in the status bar while a video is compressed. */
    var statusPill: Boolean
        get() = prefs.getBoolean("statusPill", true)
        set(v) = prefs.edit().putBoolean("statusPill", v).apply()

    fun spec(software: Boolean) =
        Spec(software, effort, crf, Tuning.HARDWARE_BITRATE, shortSide, hdrToSdr, auto = !prefs.contains("quality"))

    /** [spec] with the quality number that goes with a video of this size. */
    fun fit(spec: Spec, width: Int, height: Int): Spec {
        if (!spec.auto) return spec
        val (w, h) = spec.outputSize(width, height)
        return spec.copy(crf = crfFor(spec.effort, Size.of(minOf(w, h))))
    }

    /** What was picked last for "compress now". */
    var nowSpec: Spec
        get() = prefs.getString("nowSpec", null)?.let { runCatching { Spec.decode(it) }.getOrNull() } ?: spec(softwareNow)
        set(v) = prefs.edit().putString("nowSpec", v.encode()).apply()

    /** When Android allows long-running mode again after its daily limit was used up. */
    var longModeAgain: Long
        get() = prefs.getLong("longModeAgain", 0)
        set(v) = prefs.edit().putLong("longModeAgain", v).apply()

    /** Off: the notification that a "compress now" video is ready comes silently. */
    var readySound: Boolean
        get() = prefs.getBoolean("readySound", false)
        set(v) = prefs.edit().putBoolean("readySound", v).apply()

    /** The notification at the start of the night's hours, which says what to do with the phone. */
    var nightReminder: Boolean
        get() = prefs.getBoolean("nightReminder", true)
        set(v) = prefs.edit().putBoolean("nightReminder", v).apply()

    /** The video whose forecast was begun last and not finished. */
    var forecasting: Long
        get() = prefs.getLong("forecasting", -1)
        set(v) = prefs.edit().putLong("forecasting", v).apply()

    /** The same for the kind of long mode "compress now" uses. Android counts the two apart. */
    var longNowAgain: Long
        get() = prefs.getLong("longNowAgain", 0)
        set(v) = prefs.edit().putLong("longNowAgain", v).apply()

    /** How the most recent video ended, shown in the app. */
    var lastResult: String?
        get() = prefs.getString("lastResult", null)
        set(value) = prefs.edit().putString("lastResult", value).apply()

    var threshold: Int
        get() = prefs.getInt("threshold", 16_000_000)
        set(v) = prefs.edit().putInt("threshold", v).apply()

    /**
     * The same kind of limit for looking through Videos by hand. It starts where [threshold] stands
     * the first time it is needed; from then on neither moves the other.
     */
    var browseThreshold: Int
        get() = if (prefs.contains("browseThreshold")) prefs.getInt("browseThreshold", 0) else threshold.also { browseThreshold = it }
        set(v) = prefs.edit().putInt("browseThreshold", v).apply()

    var plugInTime: LocalTime
        get() = LocalTime.ofSecondOfDay(prefs.getInt("plugIn", 0).toLong())
        set(v) = prefs.edit().putInt("plugIn", v.toSecondOfDay()).apply()

    var wakeTime: LocalTime
        get() = LocalTime.ofSecondOfDay(prefs.getInt("wake", 7 * 3600).toLong())
        set(v) = prefs.edit().putInt("wake", v.toSecondOfDay()).apply()

    /** A week to start with. Phones set up before that became the start keep their one day. */
    var keepOriginalDays: Int
        get() = prefs.getInt("keepDays", if (setupDone) 1 else 7)
        set(v) = prefs.edit().putInt("keepDays", v).apply()

    /** Open question 3 in the spec: does ignoring the evening notification mean yes? */
    var compressIfIgnored: Boolean
        get() = prefs.getBoolean("ifIgnored", true)
        set(v) = prefs.edit().putBoolean("ifIgnored", v).apply()

    /** Videos older than this are left alone unless the user asks for them. Seconds. */
    var since: Long
        get() = prefs.getLong("since", 0)
        set(v) = prefs.edit().putLong("since", v).apply()

    /** Automatic compression leaves alone what was there before Archivist. */
    var onlyNew: Boolean
        get() = prefs.getBoolean("onlyNew", true)
        set(v) = prefs.edit().putBoolean("onlyNew", v).apply()

    /** With nothing new to do at night, go back through the older videos, newest first. */
    var olderWhenQuiet: Boolean
        get() = prefs.getBoolean("olderWhenQuiet", true)
        set(v) = prefs.edit().putBoolean("olderWhenQuiet", v).apply()

    /** What the notification's Pause stopped, by id. */
    /** The person paused the whole queue. Only they end it. */
    var queuePaused: Boolean
        get() = prefs.getBoolean("queuePaused", false)
        set(v) = prefs.edit().putBoolean("queuePaused", v).apply()

    /** What an earlier version paused, one video at a time. Read once, then emptied. */
    var held: Set<String>
        get() = prefs.getStringSet("held", emptySet())!!.toSet()
        set(v) = prefs.edit().putStringSet("held", v).apply()

    var sendCrashes: Boolean
        get() = prefs.getBoolean("sendCrashes", true)
        set(v) = prefs.edit().putBoolean("sendCrashes", v).apply()

    var setupDone: Boolean
        get() = prefs.getBoolean("setupDone", false)
        set(v) = prefs.edit().putBoolean("setupDone", v).apply()
}
