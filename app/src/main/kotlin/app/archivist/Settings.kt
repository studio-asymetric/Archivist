package app.archivist

import android.content.Context
import java.time.LocalTime

/** The one simple choice. It sets both the software quality scale and the hardware bitrate. */
enum class Quality(val label: String, val crf: Int, val bitrateAt1080p60: Int) {
    SMALLER("Smaller", 26, 6_000_000),
    BALANCED("Balanced", 22, 10_000_000),
    BEST("Best quality", 20, 16_000_000),
}

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var folders: Set<String>
        get() = prefs.getStringSet("folders", emptySet())!!.toSet()
        set(v) = prefs.edit().putStringSet("folders", v).apply()

    var quality: Quality
        get() = Quality.valueOf(prefs.getString("quality", Quality.BALANCED.name)!!)
        // Picking a simple level replaces a hand-set number.
        set(v) = prefs.edit().putString("quality", v.name).remove("crf").apply()

    var crf: Int
        get() = prefs.getInt("crf", quality.crf)
        set(v) = prefs.edit().putInt("crf", v).apply()

    var effort: String
        get() = prefs.getString("effort", "medium")!!
        set(v) = prefs.edit().putString("effort", v).apply()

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

    fun spec(software: Boolean) = Spec(software, effort, crf, quality.bitrateAt1080p60, shortSide)

    /** How the most recent video ended, shown in the app. */
    var lastResult: String?
        get() = prefs.getString("lastResult", null)
        set(value) = prefs.edit().putString("lastResult", value).apply()

    var threshold: Int
        get() = prefs.getInt("threshold", 16_000_000)
        set(v) = prefs.edit().putInt("threshold", v).apply()

    var plugInTime: LocalTime
        get() = LocalTime.ofSecondOfDay(prefs.getInt("plugIn", 0).toLong())
        set(v) = prefs.edit().putInt("plugIn", v.toSecondOfDay()).apply()

    var wakeTime: LocalTime
        get() = LocalTime.ofSecondOfDay(prefs.getInt("wake", 7 * 3600).toLong())
        set(v) = prefs.edit().putInt("wake", v.toSecondOfDay()).apply()

    /** Dalibor chose one day. */
    var keepOriginalDays: Int
        get() = prefs.getInt("keepDays", 1)
        set(v) = prefs.edit().putInt("keepDays", v).apply()

    /** Open question 3 in the spec: does ignoring the evening notification mean yes? */
    var compressIfIgnored: Boolean
        get() = prefs.getBoolean("ifIgnored", true)
        set(v) = prefs.edit().putBoolean("ifIgnored", v).apply()

    /** Videos older than this are left alone unless the user asks for them. Seconds. */
    var since: Long
        get() = prefs.getLong("since", 0)
        set(v) = prefs.edit().putLong("since", v).apply()

    var setupDone: Boolean
        get() = prefs.getBoolean("setupDone", false)
        set(v) = prefs.edit().putBoolean("setupDone", v).apply()
}
