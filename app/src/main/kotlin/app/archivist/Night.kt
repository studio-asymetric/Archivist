package app.archivist

import android.content.Context
import android.os.BatteryManager
import android.text.format.Formatter

/** What the present or last night was meant to do and what came of it, so the morning can say so. */
object Night {
    private fun prefs(context: Context) = context.getSharedPreferences("nightlog", Context.MODE_PRIVATE)

    /** Everything known about one night. [declined]: the person said "Not tonight". */
    data class Log(
        val planned: Int = 0, val done: Int = 0, val saved: Long = 0, val skipped: Int = 0, val workedMs: Long = 0,
        val charged: Boolean = false, val full: Boolean = false, val paused: Boolean = false, val declined: Boolean = false,
        /** How far the video in progress is. */
        val percent: Int = 0,
    )

    fun begin(context: Context, planned: Int) =
        prefs(context).edit().clear().putInt("planned", planned).putBoolean("open", true).apply()

    /** The night work was asked for, which can also happen without the evening's plan. */
    fun wanted(context: Context) {
        if (!prefs(context).getBoolean("open", false)) begin(context, 1)
        declined(context, false)
    }

    fun charged(context: Context) = prefs(context).edit().putBoolean("charged", true).apply()

    fun declined(context: Context) = prefs(context).getBoolean("declined", false)

    /** [Rules.waitingFor] with what the phone says now. [busy]: another night video is being worked on. */
    fun why(context: Context, urgent: Boolean, busy: Boolean): String = Rules.waitingFor(
        urgent, declined(context),
        Store.get(context).get(Status.REVIEW).sumOf { it.outputSize } >= Rules.UNCHECKED_LIMIT,
        isNow(context), context.getSystemService(BatteryManager::class.java).isCharging, busy,
    )

    fun declined(context: Context, value: Boolean) = prefs(context).edit().putBoolean("declined", value).apply()

    fun worked(context: Context, ms: Long) =
        prefs(context).let { it.edit().putLong("worked", it.getLong("worked", 0) + ms).putBoolean("charged", true).apply() }

    fun done(context: Context, saved: Long) =
        prefs(context).let { it.edit().putInt("done", it.getInt("done", 0) + 1).putLong("saved", it.getLong("saved", 0) + saved).apply() }

    fun skipped(context: Context) = prefs(context).let { it.edit().putInt("skipped", it.getInt("skipped", 0) + 1).apply() }

    /** The night's log, or null if there was none to report or it has been reported. */
    fun close(context: Context): Log? {
        val prefs = prefs(context)
        if (!prefs.getBoolean("open", false)) return null
        prefs.edit().putBoolean("open", false).apply()
        val store = Store.get(context)
        val next = store.get(Status.ENCODING, Status.PLANNED).firstOrNull { !it.urgent }
        val parts = next?.let { Encoder.parts(context, it) }
        return Log(
            planned = prefs.getInt("planned", 0), done = prefs.getInt("done", 0), saved = prefs.getLong("saved", 0),
            skipped = prefs.getInt("skipped", 0), workedMs = prefs.getLong("worked", 0) + NightWorker.turnMs(),
            charged = prefs.getBoolean("charged", false) || context.getSystemService(BatteryManager::class.java).isCharging,
            full = store.get(Status.REVIEW).sumOf { it.outputSize } >= Rules.UNCHECKED_LIMIT,
            paused = Scheduler.paused(context), declined = prefs.getBoolean("declined", false),
            percent = parts?.let { it.files.size * 100 / it.total } ?: 0,
        )
    }

    /** Title and text of the morning report, or null when there is nothing worth saying. */
    fun report(log: Log, size: (Long) -> String): Pair<String, String>? {
        fun videos(n: Int) = if (n == 1) "1 video" else "$n videos"
        val skipped = if (log.skipped > 0) " ${videos(log.skipped)} left as ${if (log.skipped == 1) "it is" else "they are"}." else ""
        return when {
            log.done > 0 -> "Last night: ${videos(log.done)} done" to
                "${size(log.saved)} can be freed once you check ${if (log.done == 1) "it" else "them"}.$skipped"
            log.declined || log.planned == 0 -> null
            log.workedMs >= 60_000 && log.skipped > 0 -> "Last night: nothing got smaller" to "Archivist worked for ${duration(log.workedMs / 1000)}.$skipped"
            log.workedMs >= 60_000 -> "Last night: no video finished yet" to
                "Archivist worked for ${duration(log.workedMs / 1000)} on a long one" +
                (if (log.percent > 0) ". It is ${log.percent} % done" else "") + " and carries on tonight."
            else -> "Last night nothing ran" to when {
                log.paused -> "Compressing is paused. Resume it in the queue."
                log.full -> "Too many finished videos wait to be checked. Check some, and it goes on."
                !log.charged -> "The phone was not charging. Plug it in tonight and leave it alone."
                else -> "The phone was charging, but not left alone for long enough."
            }
        }
    }

    /** What to say while the night's hours run and nothing is being compressed yet. */
    fun waiting(context: Context): String =
        if (context.getSystemService(BatteryManager::class.java).isCharging) "Leave your phone alone now, and compressing starts within the hour."
        else "Plug your phone in and leave it alone, and compressing starts."

    /** True during the night's hours. */
    fun isNow(context: Context): Boolean {
        val settings = Settings(context)
        return Rules.minutesUntilNight(java.time.LocalTime.now(), settings.plugInTime, settings.wakeTime) == 0L
    }

    fun size(context: Context): (Long) -> String = { Formatter.formatShortFileSize(context, it) }
}
