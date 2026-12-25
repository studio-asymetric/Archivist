package app.archivist

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.widget.Toast
import androidx.media3.transformer.ExportException
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPOutputStream
import org.json.JSONObject

/**
 * A short diary of what the app did, for when something goes wrong. It holds no file names, folders,
 * links or places, and leaves the phone only if the person presses Send on the report page.
 */
object Report {
    private const val PAGE = "https://reports.asymetric.studio/#r="
    private const val LIMIT = 20_000
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    private fun file(context: Context) = File(context.filesDir, "report.log")

    @Synchronized
    fun add(context: Context, line: String) {
        runCatching {
            val log = file(context)
            log.appendText("${time.format(LocalDateTime.now())} $line\n")
            if (log.length() > 2 * LIMIT) log.writeText(log.readText().takeLast(LIMIT).substringAfter('\n'))
        }
    }

    /** Where it broke, without the error's own words: those often carry file names and addresses. */
    fun trace(e: Throwable): String = generateSequence(e) { it.cause }.take(4).joinToString("\ncaused by ") { one ->
        val code = if (one is ExportException) " ${one.errorCodeName}" else ""
        one.javaClass.name + code + one.stackTrace.take(12).joinToString("") { "\n  at $it" }
    }

    fun error(context: Context, what: String, e: Throwable) = add(context, "$what: ${trace(e)}")

    fun started(context: Context, item: Item, spec: Spec) {
        val probe = runCatching { Media.probe(context, Media.original(context, item.uri)) }.getOrNull()
        val (w, h) = spec.outputSize(item.width, item.height)
        add(
            context,
            "Compressing ${item.width}x${item.height} to ${w}x$h, ${item.fps.toInt()} fps, ${item.durationMs / 1000} s, " +
                "${probe?.codec ?: "unknown codec"}${if (probe?.hlg == true) ", HDR" else ""}, " +
                if (spec.software) "software ${spec.effort}" else "video chip",
        )
    }

    /** Notes how the app last closed, once. */
    fun lastExit(context: Context) {
        val exit = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() ?: return
        val prefs = context.getSharedPreferences("report", Context.MODE_PRIVATE)
        if (prefs.getLong("exit", 0) == exit.timestamp) return
        prefs.edit().putLong("exit", exit.timestamp).apply()
        add(context, "The app had closed: reason ${exit.reason}, status ${exit.status}, memory ${exit.pss} kB")
    }

    /** The report page's address, with everything in the part browsers never send to a server. */
    fun link(context: Context): Uri {
        val body = JSONObject()
            .put("version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})".take(40))
            .put("android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})".take(40))
            .put("phone", "${Build.MANUFACTURER} ${Build.MODEL}".take(80))
            .put("log", runCatching { file(context).readText() }.getOrDefault("").takeLast(LIMIT))
        val packed = ByteArrayOutputStream().also { bytes -> GZIPOutputStream(bytes).use { it.write(body.toString().toByteArray()) } }
        return Uri.parse(PAGE + Base64.encodeToString(packed.toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
    }

    fun send(context: Context) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, link(context))) }
            .onFailure { Toast.makeText(context, "No browser on this phone", Toast.LENGTH_SHORT).show() }
    }
}

/** Starts the diary before anything else can go wrong. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val usual = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            Report.error(this, "Crash", e)
            usual?.uncaughtException(thread, e)
        }
        Report.lastExit(this)
    }
}
