package app.archivist

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** A newer version than this one. */
data class Update(val version: String)

/**
 * Asks GitHub, at most once a day, whether there is a newer release. It sends nothing about the
 * phone or its videos, never downloads or installs anything, and stays silent when it cannot tell.
 */
object Updates {
    private const val LATEST = "https://api.github.com/repos/studio-asymetric/Archivist/releases/latest"
    const val PAGE = "https://github.com/studio-asymetric/Archivist#readme"

    /** Releases are tagged v0.1.N, where N counts up and is the app's version code. */
    fun newer(tag: String, mine: Int): Boolean = (tag.substringAfterLast('.').toIntOrNull() ?: 0) > mine

    /** Blocking: call off the main thread. */
    fun check(context: Context, now: Long = System.currentTimeMillis()): Update? {
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        if (now - prefs.getLong("asked", 0) >= 86_400_000L) runCatching {
            val connection = URL(LATEST).openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("User-Agent", "Archivist")
            try {
                // Any answer counts for the day. Without a network, ask again next time.
                val code = connection.responseCode
                val edit = prefs.edit().putLong("asked", now)
                if (code == 200) {
                    val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    edit.putString("tag", release.getString("tag_name"))
                }
                edit.apply()
            } finally {
                connection.disconnect()
            }
        }
        val tag = prefs.getString("tag", null) ?: return null
        if (!newer(tag, BuildConfig.VERSION_CODE) || tag == prefs.getString("dismissed", null)) return null
        return Update(tag.removePrefix("v"))
    }

    /** "Later" holds until there is a version newer still. */
    fun dismiss(context: Context, update: Update) {
        context.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().putString("dismissed", "v${update.version}").apply()
    }
}
