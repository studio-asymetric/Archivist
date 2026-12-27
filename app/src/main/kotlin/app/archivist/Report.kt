package app.archivist

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.media3.transformer.ExportException
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread
import org.json.JSONObject

/** How sending went. */
sealed interface Sent {
    data class Done(val id: String) : Sent
    /** [retry]: worth trying again later. */
    data class Failed(val why: String, val retry: Boolean) : Sent
}

/**
 * A short diary of what the app did, for when something goes wrong. It holds no file names, folders,
 * links or places. It leaves the phone when the person presses Send, and after a crash if they
 * leave that switch on.
 */
object Report {
    private const val SERVER = "https://reports.asymetric.studio/v1/reports"
    private const val LOG = 60_000
    /** What stays on the phone, so a night from days ago can still be sent. */
    private const val KEPT = 400_000
    private const val CRASH = 20_000
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    private fun file(context: Context) = File(context.filesDir, "report.log")
    private fun crashFile(context: Context) = File(context.filesDir, "crash.txt")
    private fun prefs(context: Context) = context.getSharedPreferences("report", Context.MODE_PRIVATE)

    @Synchronized
    fun add(context: Context, line: String) {
        runCatching {
            val log = file(context)
            log.appendText("${time.format(LocalDateTime.now())} $line\n")
            if (log.length() > KEPT) log.writeText(log.readText().takeLast(KEPT / 2).substringAfter('\n'))
        }
    }

    fun read(context: Context): String = runCatching { file(context).readText() }.getOrDefault("").takeLast(LOG)

    /** The diary between two moments, and whether some of its beginning had to be left out. */
    fun read(context: Context, from: LocalDateTime, to: LocalDateTime): Pair<String, Boolean> {
        val all = between(runCatching { file(context).readText() }.getOrDefault(""), from, to)
        return if (all.length <= LOG) all to false else all.takeLast(LOG).substringAfter('\n') to true
    }

    /** Lines without a time, like those of an error, belong to the one before. */
    fun between(log: String, from: LocalDateTime, to: LocalDateTime): String {
        var inside = false
        return log.lineSequence().filter { line ->
            runCatching { LocalDateTime.parse(line.take(19), time) }.getOrNull()?.let { inside = it >= from && it <= to }
            inside && line.isNotBlank()
        }.joinToString("\n")
    }

    /** How the phone is doing: what decides whether Android lets the work run. */
    fun phone(context: Context) = runCatching {
        val battery = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val power = context.getSystemService(android.os.PowerManager::class.java)
        val usage = context.getSystemService(android.app.usage.UsageStatsManager::class.java)
        val level = battery?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val heat = (battery?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10
        add(
            context,
            "Phone: battery $level %, $heat °C, ${if (context.getSystemService(android.os.BatteryManager::class.java).isCharging) "charging" else "not charging"}${if (Scheduler.plugged(context)) ", on a cable" else ""}, " +
                "screen ${if (power.isInteractive) "on" else "off"}, heat level ${power.currentThermalStatus}, " +
                "battery limits ${if (power.isIgnoringBatteryOptimizations(context.packageName)) "off" else "on"}, " +
                "battery saver ${if (power.isPowerSaveMode) "on" else "off"}, standby group ${usage.appStandbyBucket}, " +
                "free space ${context.filesDir.usableSpace / 1_000_000_000} GB",
        )
    }

    /** Where it broke, without the error's own words: those often carry file names and addresses. */
    fun trace(e: Throwable): String = generateSequence(e) { it.cause }.take(4).joinToString("\ncaused by ") { one ->
        val code = if (one is ExportException) " ${one.errorCodeName}" else ""
        one.javaClass.name + code + one.stackTrace.take(30).joinToString("") { "\n  at $it" }
    }

    fun error(context: Context, what: String, e: Throwable) = add(context, "$what: ${trace(e)}")

    /** Written down now, sent at the next start: a dying app cannot be trusted to send. */
    fun crashed(context: Context, text: String) {
        add(context, "Crash: ${text.lineSequence().first()}")
        runCatching { crashFile(context).writeText(text.take(CRASH)) }
    }

    fun started(context: Context, item: Item, spec: Spec) {
        val probe = runCatching { Media.probe(context, Media.original(context, item.uri)) }.getOrNull()
        val (w, h) = spec.outputSize(item.width, item.height)
        add(
            context,
            "Compressing ${item.width}x${item.height} to ${w}x$h, ${item.fps.toInt()} fps, ${item.durationMs / 1000} s, " +
                "${probe?.codec ?: "unknown codec"}${if (probe?.hlg == true) ", HDR" else if (probe?.pq == true) ", HDR10" else ""}, " +
                if (spec.software) "software ${spec.effort}" else "video chip",
        )
    }

    /** Marks a round of work, so a round that never ended can be told apart. */
    fun round(context: Context, open: Boolean) = prefs(context).edit().putBoolean("round", open).apply()

    /** Notes how the app last closed, once. Android killing it during work, or native code crashing, counts as a crash. */
    fun lastExit(context: Context) {
        val exits = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 10)
        val exit = exits.firstOrNull() ?: return
        val prefs = prefs(context)
        if (prefs.getLong("exit", 0) == exit.timestamp) return
        val working = prefs.getBoolean("round", false)
        val told = prefs.getLong("exit", 0)
        prefs.edit().putLong("exit", exit.timestamp).putBoolean("round", false).apply()
        fun words(e: ApplicationExitInfo) = "reason ${e.reason}, status ${e.status}, memory ${e.pss} kB"
        val line = words(exit)
        // The very first time only the latest: the ones before belong to no diary.
        exits.filter { it.timestamp > told && (told > 0 || it == exit) }.reversed().forEach {
            val at = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it.timestamp), java.time.ZoneId.systemDefault())
            add(context, "The app had closed at ${time.format(at)}: ${words(it)}")
        }
        val native = exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
        val killed = working && exit.reason in listOf(
            ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, ApplicationExitInfo.REASON_ANR,
        )
        if (native || killed) runCatching {
            if (!crashFile(context).exists()) crashFile(context).writeText("${if (native) "NativeCrash" else "KilledWhileWorking"}: $line")
        }
    }

    /** What the server receives. Too long a value would get the whole report refused, so each is cut. */
    fun body(context: Context, note: String = "", log: String = read(context), crash: String = ""): JSONObject = JSONObject()
        .put("version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})".take(40))
        .put("android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})".take(40))
        .put("phone", "${Build.MANUFACTURER} ${Build.MODEL}".take(80))
        .put("note", note.take(2_000))
        .put("log", log.takeLast(LOG))
        .put("crash", crash.take(CRASH))

    /** Blocking: call off the main thread. */
    fun send(body: JSONObject): Sent = try {
        val connection = URL(SERVER).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        connection.setRequestProperty("User-Agent", "Archivist")
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            answer(connection.responseCode) { connection.inputStream.bufferedReader().use { it.readText() } }
        } finally {
            connection.disconnect()
        }
    } catch (e: Exception) {
        Sent.Failed("No connection. Try again later.", retry = true)
    }

    fun answer(code: Int, text: () -> String): Sent = when (code) {
        201 -> Sent.Done(runCatching { JSONObject(text()).getString("id") }.getOrDefault(""))
        400, 413, 415 -> Sent.Failed("The server did not accept the report.", retry = false)
        429 -> Sent.Failed("Too many reports just now. Try again in an hour.", retry = true)
        else -> Sent.Failed("The server is not answering. Try again later.", retry = true)
    }

    /** Sends a crash that is waiting, if the person has seen the switch and left it on. */
    fun sendCrash(context: Context) {
        val settings = Settings(context)
        val file = crashFile(context)
        if (!settings.setupDone || !settings.sendCrashes || !file.exists()) return
        thread {
            val crash = runCatching { file.readText() }.getOrNull() ?: return@thread
            val sent = send(body(context, crash = crash))
            if (sent is Sent.Done || (sent is Sent.Failed && !sent.retry)) file.delete()
        }
    }
}

/** Starts the diary before anything else can go wrong. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val usual = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            Report.crashed(this, Report.trace(e))
            usual?.uncaughtException(thread, e)
        }
        // Nothing is being compressed in an app that has only just opened. After it was closed in the
        // middle of the night, the video would otherwise say "Starting…" until the next night.
        runCatching { Store.get(this).run { get(Status.ENCODING).forEach { save(it.copy(status = Status.PLANNED)) } } }
        Report.lastExit(this)
        Report.sendCrash(this)
        Updates.schedule(this)
    }
}
