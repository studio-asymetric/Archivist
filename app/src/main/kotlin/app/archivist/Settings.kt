package app.archivist

import android.content.Context
import java.time.LocalTime

enum class Quality(val label: String, val bitrateAt1080p60: Int) {
    SMALLER("Smaller", 6_000_000),
    BALANCED("Balanced", 10_000_000),
    BEST("Best quality", 16_000_000),
}

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var folders: Set<String>
        get() = prefs.getStringSet("folders", emptySet())!!.toSet()
        set(v) = prefs.edit().putStringSet("folders", v).apply()

    var quality: Quality
        get() = Quality.valueOf(prefs.getString("quality", Quality.BALANCED.name)!!)
        set(v) = prefs.edit().putString("quality", v.name).apply()

    var threshold: Int
        get() = prefs.getInt("threshold", 16_000_000)
        set(v) = prefs.edit().putInt("threshold", v).apply()

    var plugInTime: LocalTime
        get() = LocalTime.ofSecondOfDay(prefs.getInt("plugIn", 0).toLong())
        set(v) = prefs.edit().putInt("plugIn", v.toSecondOfDay()).apply()

    var wakeTime: LocalTime
        get() = LocalTime.ofSecondOfDay(prefs.getInt("wake", 7 * 3600).toLong())
        set(v) = prefs.edit().putInt("wake", v.toSecondOfDay()).apply()

    /** Open question 2 in the spec. */
    var keepOriginalDays: Int
        get() = prefs.getInt("keepDays", 7)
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
