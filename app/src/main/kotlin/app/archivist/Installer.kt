package app.archivist

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Gets a new version and hands it to Android, when the person asks. Android still asks them before
 * it installs, and it accepts only a file signed with the same key as the app already installed.
 */
object Installer {
    sealed interface State {
        data object Idle : State
        data class Loading(val done: Float) : State
        /** Android needs to be told once that Archivist may install its own updates. */
        data object Allow : State
        /** Letting the video being compressed save where it is first. */
        data object Saving : State
        /** Handed to Android. [ask] is its question to the person, once it has one. */
        data class Handed(val ask: Intent? = null) : State
        /** The question was put away, or Android stopped the install. The download is kept. */
        data class Ready(val why: String? = null) : State
        data class Failed(val why: String) : State
    }

    val state = MutableStateFlow<State>(State.Idle)

    /** The hand-over Android is working on. Answers about older ones say nothing new. */
    @Volatile var session = -1
        private set

    /** Whether Android still has it, so its question can be shown again without starting over. */
    fun waiting(context: Context) = session >= 0 && context.packageManager.packageInstaller.getSessionInfo(session) != null

    private fun folder(context: Context) = File(context.cacheDir, "update")
    private fun file(context: Context, update: Update) = File(folder(context), "archivist-${update.version}.apk")

    /** Downloads, unless that was already done, and installs. */
    fun start(context: Context, update: Update) {
        if (state.value is State.Loading) return
        val app = context.applicationContext
        val target = file(app, update)
        if (target.exists()) return install(app, target)
        state.value = State.Loading(0f)
        thread {
            val error = runCatching { download(Updates.download(update), target) }.exceptionOrNull()
            if (error == null) install(app, target) else {
                Report.error(app, "Could not download the update", error)
                state.value = State.Failed("The download did not finish. Check your connection and try again.")
            }
        }
    }

    private fun download(address: String, target: File) {
        target.parentFile!!.deleteRecursively()
        target.parentFile!!.mkdirs()
        val part = File(target.path + ".part")
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "Archivist")
        try {
            check(connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
            val size = connection.contentLengthLong
            var done = 0L
            var shown = 0
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        val percent = if (size > 0) (done * 100 / size).toInt() else 0
                        if (percent != shown) {
                            shown = percent
                            state.value = State.Loading(percent / 100f)
                        }
                    }
                }
            }
            check(size <= 0 || done == size) { "Cut off" }
            check(part.renameTo(target)) { "Could not save" }
        } finally {
            connection.disconnect()
        }
    }

    private fun install(context: Context, apk: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            state.value = State.Allow
            return
        }
        state.value = State.Saving
        thread {
            // What is compressing carries on from exactly here once the new version runs.
            Encoder.hold = true
            val patient = SystemClock.elapsedRealtime() + SAVE_WAIT_MS
            while (Encoder.busy && state.value == State.Saving && SystemClock.elapsedRealtime() < patient) Thread.sleep(200)
            // Put away in the meantime.
            if (state.value != State.Saving) return@thread
            state.value = State.Handed()
            // Android's question may stay unanswered; the work does not wait for ever.
            val turn = ++holds
            Handler(Looper.getMainLooper()).postDelayed({ if (turn == holds) Encoder.hold = false }, HOLD_MS)
            runCatching {
                val installer = context.packageManager.packageInstaller
                installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(context.packageName)
                val id = installer.createSession(params)
                session = id
                installer.openSession(id).use { session ->
                    session.openWrite("app", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    // Android writes its answer into the intent, so this one has to be changeable.
                    val answer = PendingIntent.getBroadcast(
                        context, id, Intent(context, InstallReceiver::class.java),
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    session.commit(answer.intentSender)
                }
            }.onFailure {
                Report.error(context, "Could not install the update", it)
                letGo()
                state.value = State.Failed("Android could not install it. Try again.")
            }
        }
    }

    private const val SAVE_WAIT_MS = 5 * 60_000L
    private const val HOLD_MS = 5 * 60_000L
    @Volatile private var holds = 0

    /** The install is over or put away: compressing goes on. */
    fun letGo() {
        holds++
        Encoder.hold = false
        if (state.value == State.Saving) state.value = State.Idle
    }

    /** Opens the one Android setting that is needed. From the app's own screen, so Back returns to it. */
    fun allow(activity: Context) = activity.startActivity(
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
    )

    fun clean(context: Context) {
        folder(context).deleteRecursively()
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val about = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (Installer.session >= 0 && about != Installer.session) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) Installer.letGo()
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val ask = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                Installer.state.value = Installer.State.Handed(ask)
            }
            PackageInstaller.STATUS_SUCCESS -> Installer.state.value = Installer.State.Idle
            PackageInstaller.STATUS_FAILURE_ABORTED -> Installer.state.value =
                Installer.State.Ready("It was not installed. Tap Install to try again; nothing is downloaded twice.")
            else -> {
                Report.add(context, "The update was not installed: status $status")
                // Only a damaged file is worth fetching again.
                if (status == PackageInstaller.STATUS_FAILURE_INVALID) Installer.clean(context)
                Installer.state.value = Installer.State.Failed(
                    if (status == PackageInstaller.STATUS_FAILURE_BLOCKED) {
                        "Android blocked the install. Try again, and if it offers to scan the app, tap Scan app, then Install."
                    } else {
                        "Android could not install it. Try again."
                    },
                )
            }
        }
    }
}
