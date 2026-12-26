package app.archivist

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** A newer version than this one, and what it brings. */
data class Update(val version: String, val news: List<String> = emptyList())

/**
 * Asks GitHub, each time the app is opened and once a day by itself, whether there is a newer release,
 * and says so once per version in a notification. It sends nothing about the
 * phone or its videos, downloads nothing until the person asks ([Installer]), and stays silent when
 * it cannot tell.
 */
object Updates {
    private const val LATEST = "https://api.github.com/repos/studio-asymetric/Archivist/releases/latest"

    /** Releases are tagged v0.1.N, where N counts up and is the app's version code. */
    fun newer(tag: String, mine: Int): Boolean = (tag.substringAfterLast('.').toIntOrNull() ?: 0) > mine

    /** The lines of the release notes that start with "- ". */
    fun news(notes: String): List<String> = notes.lines().map { it.trim() }.filter { it.startsWith("- ") }.map { it.drop(2) }.take(8)

    /** Blocking: call off the main thread. */
    fun check(context: Context, opened: Boolean = false, now: Long = System.currentTimeMillis()): Update? {
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        // A freshly installed version looks right away.
        val fresh = prefs.getInt("askedBy", 0) != BuildConfig.VERSION_CODE
        if (opened || fresh || now - prefs.getLong("asked", 0) >= 3_600_000L) runCatching {
            val connection = URL(LATEST).openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("User-Agent", "Archivist")
            try {
                // Any answer counts for the day. Without a network, ask again next time.
                val code = connection.responseCode
                val edit = prefs.edit().putLong("asked", now).putInt("askedBy", BuildConfig.VERSION_CODE)
                if (code == 200) {
                    val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    edit.putString("tag", release.getString("tag_name")).putString("notes", release.optString("body"))
                }
                edit.apply()
            } finally {
                connection.disconnect()
            }
        }
        val tag = prefs.getString("tag", null) ?: return null
        if (!newer(tag, BuildConfig.VERSION_CODE)) return null
        val update = Update(tag.removePrefix("v"), news(prefs.getString("notes", "")!!))
        if (tag != prefs.getString("notified", null) && Notifications.newVersion(context, update)) {
            prefs.edit().putString("notified", tag).apply()
        }
        return update.takeUnless { tag == prefs.getString("dismissed", null) }
    }

    /** The new app file itself. */
    fun download(update: Update) = "https://github.com/studio-asymetric/Archivist/releases/download/v${update.version}/archivist.apk"

    /** The page of that release, with the file to install. */
    fun release(update: Update) = "https://github.com/studio-asymetric/Archivist/releases/tag/v${update.version}"

    /** Looks once a day also when the app is not opened. */
    fun schedule(context: Context) {
        val daily = PeriodicWorkRequestBuilder<UpdateWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("updates", ExistingPeriodicWorkPolicy.KEEP, daily)
    }

    /** A newer version that was put away, so that there is still a way to it. */
    fun putAway(context: Context): Update? {
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        val tag = prefs.getString("tag", null) ?: return null
        if (!newer(tag, BuildConfig.VERSION_CODE) || tag != prefs.getString("dismissed", null)) return null
        return Update(tag.removePrefix("v"), news(prefs.getString("notes", "")!!))
    }

    /** Bumped when the card is closed or called back, so that pages offering it look again. */
    var turns by mutableIntStateOf(0)
        private set

    fun bringBack(context: Context) {
        turns++
        context.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().remove("dismissed").apply()
    }

    /** "Later" holds until there is a version newer still. */
    fun dismiss(context: Context, update: Update) {
        context.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().putString("dismissed", "v${update.version}").apply()
        turns++
    }
}

class UpdateWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        Updates.check(applicationContext)
        return Result.success()
    }
}
