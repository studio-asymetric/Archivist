package app.archivist

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The video being compressed and how far it is. [from] is where this run picked it up. */
data class Running(val id: Long, val name: String, val done: Float, val since: Long, val from: Float = 0f, val more: Int = 0, val hot: Boolean = false) {
    /** Null until there is enough to judge from. */
    fun secondsLeft(now: Long): Long? =
        if (done - from < 0.03f) null else ((now - since) * (1 - done) / (done - from)).toLong() / 1000

    fun describe(now: Long): String =
        "${(done * 100).toInt()} %" + (secondsLeft(now)?.let { ", about ${duration(it)} left" } ?: "")
}

/**
 * Works through the queue, for the night or for "compress now". Android stops it when the phone
 * is unplugged, picked up, or after its time limit; finished sections are kept for next time.
 */
class NightWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val store = Store.get(context)
        val urgentOnly = inputData.getBoolean(URGENT, false)
        logLastExit(context)
        try {
            while (true) {
                val queue = store.get(Status.ENCODING, Status.PLANNED).filter { !urgentOnly || it.urgent }
                val item = queue.firstOrNull() ?: break
                showProgress(item.name + if (queue.size > 1) " (${queue.size - 1} more)" else "")
                compressOne(context, store, item)
            }
        } finally {
            // "Compress now" reports each video by itself, right away.
            if (!urgentOnly && store.get(Status.REVIEW).isNotEmpty()) Scheduler.morningReview(context)
        }
        return Result.success()
    }

    /** Shows in the log why the app was last closed, for example by Android 17's memory limit. */
    private fun logLastExit(context: Context) {
        context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1)
            .firstOrNull()?.let { Log.i("Archivist", "Last exit: reason ${it.reason}, ${it.description}, ${it.pss} kB") }
    }

    private suspend fun showProgress(text: String) {
        val type = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        // Refused unless battery optimisation is off for us. The work still runs, in shorter turns.
        runCatching {
            setForeground(ForegroundInfo(Notifications.WORKING, Notifications.working(applicationContext, text), type))
        }.onFailure { Log.w("Archivist", "No long-running mode", it) }
    }

    companion object {
        const val URGENT = "urgent"

        private fun format(context: Context, bytes: Long) = android.text.format.Formatter.formatShortFileSize(context, bytes)

        /** Says in the app, and for "compress now" also in a notification, how a video ended. */
        private fun report(context: Context, item: Item, text: String) {
            Settings(context).lastResult = "${item.name}: $text"
            if (item.urgent) Notifications.result(context, item, text)
        }
        val running = MutableStateFlow<Running?>(null)
        private val oneAtATime = Mutex()

        fun specFor(context: Context, item: Item): Spec {
            val settings = Settings(context)
            return item.spec?.let(Spec::decode)
                ?: settings.spec(if (item.urgent) settings.softwareNow else settings.softwareAtNight)
        }

        suspend fun compressOne(context: Context, store: Store, queued: Item) = oneAtATime.withLock {
            val item = store.byId(queued.id)
            if (item == null || (item.status != Status.PLANNED && item.status != Status.ENCODING)) return@withLock
            store.save(item.copy(status = Status.ENCODING))
            val began = System.currentTimeMillis()
            var from = -1f
            running.value = Running(item.id, item.name, 0f, began)
            Notifications.progress(context, running.value!!, item.urgent)
            try {
                coroutineScope {
                    // Pausing or removing the video in the app stops the work on it.
                    val watcher = launch {
                        store.changes.collect {
                            if (store.byId(item.id)?.status != Status.ENCODING) this@coroutineScope.cancel()
                        }
                    }
                    val reporter = launch {
                        while (true) {
                            delay(1000)
                            running.value?.let {
                                val more = store.get(Status.PLANNED).count { other -> other.urgent || !item.urgent }
                                Notifications.progress(context, it.copy(more = more, hot = Encoder.hot), item.urgent)
                            }
                        }
                    }
                    val file = withContext(Dispatchers.Default) {
                        val spec = specFor(context, item)
                        // Hours of night work are not spent on a video that would hardly shrink.
                        if (spec.software && !item.urgent && item.spec == null && item.durationMs > 30_000) {
                            val forecast = Predictor.predict(context, item, spec)
                            if (!Rules.savesEnough(item.size, forecast.range.first)) {
                                throw Skip("Would save only about ${forecast.savedPercent.coerceAtLeast(0)} %")
                            }
                        }
                        Encoder.compress(context, item, spec) {
                            // Finished sections are skipped at once; the estimate counts from there.
                            if (from < 0 || it - from > 0 && running.value?.done == 0f) from = it
                            running.value = Running(item.id, item.name, it, began, from.coerceAtLeast(0f))
                        }
                    }
                    reporter.cancel()
                    watcher.cancel()
                    store.save(item.copy(status = Status.REVIEW, output = file.path, outputSize = file.length(), note = null))
                    report(context, item, "Ready to check: ${format(context, item.size)} became ${format(context, file.length())}")
                }
            } catch (e: CancellationException) {
                // Still marked as encoding means Android stopped us, not the user.
                store.byId(item.id)?.takeIf { it.status == Status.ENCODING }?.let { store.save(it.copy(status = Status.PLANNED)) }
                kotlin.coroutines.coroutineContext.ensureActive()
            } catch (e: Skip) {
                store.save(item.copy(status = Status.SKIPPED, note = e.message))
                report(context, item, "Not compressed. ${e.message}")
            } catch (e: Exception) {
                Log.e("Archivist", "Could not compress ${item.name}", e)
                store.save(item.copy(status = Status.SKIPPED, note = "Could not be compressed on this phone"))
                report(context, item, "Could not be compressed on this phone")
            } finally {
                running.value = null
                Notifications.cancelProgress(context)
            }
        }
    }
}
