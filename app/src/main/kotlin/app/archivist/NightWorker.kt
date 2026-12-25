package app.archivist

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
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
data class Running(val id: Long, val name: String, val done: Float, val since: Long, val from: Float = 0f, val more: Int = 0, val hot: Boolean = false,
    /** Seconds the whole video should take, from what this phone managed before. */
    val expected: Long? = null,
) {
    /** From this run's own pace, or from earlier ones while there is too little to judge it. */
    fun secondsLeft(now: Long): Long? =
        if (done - from < 0.03f) expected?.let { (it * (1 - done)).toLong() } else ((now - since) * (1 - done) / (done - from)).toLong() / 1000

    /** How long one second of video takes at the current pace, once that can be told. */
    fun pace(now: Long, durationMs: Long): String? {
        if (done - from < 0.03f || durationMs <= 0) return null
        val seconds = (now - since) / ((done - from) * durationMs)
        return if (seconds < 10) "%.1f seconds".format(seconds) else "${seconds.toInt()} seconds"
    }

    fun describe(now: Long): String =
        "${(done * 100).toInt()} %" + (secondsLeft(now)?.let { ", ${duration(it)} left" } ?: "")
}

data class Finished(val id: Long, val at: Long) {
    /** Long enough to be read. */
    fun fresh(now: Long) = now - at < 5_000
}

/**
 * Works through the queue, for the night or for "compress now". Android stops it when the phone
 * is unplugged, picked up, or after its time limit; finished sections are kept for next time.
 */
class NightWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    /** Android may start the next turn while the last one is still putting its things away. */
    override suspend fun doWork(): Result =
        if (inputData.getBoolean(URGENT, false)) work() else turns.withLock { work() }

    private suspend fun work(): Result {
        val context = applicationContext
        val store = Store.get(context)
        val urgentOnly = inputData.getBoolean(URGENT, false)
        Report.add(context, "Round started (${if (urgentOnly) "compress now" else "night"}), ${store.get(Status.ENCODING, Status.PLANNED).size} waiting")
        if (!urgentOnly) {
            working = true
            Scheduler.checkLater(context)
        }
        if (!urgentOnly) NightReady.answered(context)
        Report.round(context, true)
        var pickedUp = false
        try {
            coroutineScope {
                var outOfSpace = false
                val work = launch {
                    while (true) {
                        val queue = store.get(Status.ENCODING, Status.PLANNED).filter { !urgentOnly || it.urgent }
                        val item = queue.firstOrNull()
                        if (item == null) {
                            if (!urgentOnly && !outOfSpace) {
                                // Videos taken since the night began belong to it too.
                                Media.scan(context)
                                if (store.get(Status.ENCODING, Status.PLANNED).isNotEmpty()) continue
                                // A quiet night: time for one from before, if wanted.
                                if (Media.older(context)) continue
                            }
                            break
                        }
                        // "Compress now" videos finish first, under their own work, which picking
                        // the phone up does not stop. The night queue starts after them.
                        if (!urgentOnly && queue.any { it.urgent }) {
                            Scheduler.ensureNow(context)
                            delay(10_000)
                            continue
                        }
                        // Copies nobody has looked at must not fill the phone.
                        if (!urgentOnly && store.get(Status.REVIEW).sumOf { it.outputSize } >= Rules.UNCHECKED_LIMIT) {
                            Report.add(context, "Waiting: too many results to be checked")
                            break
                        }
                        showProgress(item.name + if (queue.size > 1) " (${queue.size - 1} more)" else "")
                        compressOne(context, store, item)
                        if (store.byId(item.id)?.note?.startsWith(Encoder.NO_SPACE) == true) outOfSpace = true
                    }
                }
                // In long-running mode Android itself does not stop the work when the phone is picked up.
                val watcher = launch {
                    val power = context.getSystemService(PowerManager::class.java)
                    var on = 0
                    while (!urgentOnly) {
                        delay(5_000)
                        // A notification lights the screen for a moment, which does not count.
                        on = if (power.isInteractive) on + 1 else 0
                        if (on >= 4) {
                            pickedUp = true
                            work.cancel()
                        }
                    }
                }
                work.join()
                watcher.cancel()
            }
        } finally {
            val why = when {
                pickedUp -> "the phone was picked up"
                isStopped && Build.VERSION.SDK_INT >= 31 -> "Android stopped it, reason $stopReason"
                isStopped -> "Android stopped it"
                else -> "nothing left"
            }
            Report.add(context, "Round ended: $why")
            Report.round(context, false)
            if (!urgentOnly) working = false
            if (Build.VERSION.SDK_INT >= 35 && isStopped && stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT) {
                Settings(context).longModeAgain = System.currentTimeMillis() + 18 * 3_600_000L
            }
            // "Compress now" reports each video by itself, right away.
            if (!urgentOnly && store.get(Status.REVIEW).isNotEmpty()) Scheduler.morningReview(context)
        }
        // A new turn, for when the phone is left alone again. "Retry" would wait longer every time, up to hours.
        if (pickedUp) Scheduler.startNight(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    /**
     * Long-running mode has no 10-minute turns, but Android allows it for 6 hours a day and only
     * with battery optimisation off. Asking without permission confuses WorkManager: it then no
     * longer stops the work when Android says so.
     */
    private suspend fun showProgress(text: String) {
        val exempt = applicationContext.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(applicationContext.packageName)
        val urgent = inputData.getBoolean(URGENT, false)
        if (!urgent && (!exempt || System.currentTimeMillis() < Settings(applicationContext).longModeAgain)) return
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

        /** True while the night work runs. Falls back to false when Android closes the app. */
        @Volatile var working = false
            private set

        private fun format(context: Context, bytes: Long) = android.text.format.Formatter.formatShortFileSize(context, bytes)

        /** Says in the app, and for "compress now" also in a notification, how a video ended. */
        private fun report(context: Context, item: Item, text: String) {
            Settings(context).lastResult = "${item.name}: $text"
            if (item.urgent) Notifications.result(context, item, text)
        }
        val running = MutableStateFlow<Running?>(null)
        /** The video that was finished last, so screens can show it for a moment before it moves on. */
        val finished = MutableStateFlow<Finished?>(null)
        private val oneAtATime = Mutex()
        private val turns = Mutex()

        fun specFor(context: Context, item: Item): Spec {
            val settings = Settings(context)
            val wanted = item.spec?.let(Spec::decode)
                ?: if (item.urgent) settings.nowSpec else settings.spec(settings.softwareAtNight)
            return settings.fit(wanted, item.width, item.height)
        }

        /** Remembers how fast this went, also when stopped halfway, to estimate the next one better. */
        private fun learn(context: Context, item: Item, spec: Spec, covered: Float, millis: Long) {
            // Too little work says nothing about speed.
            if (!spec.software || covered < 0.05f || millis < 30_000) return
            val (w, h) = spec.outputSize(item.width, item.height)
            val frames = covered * item.durationMs / 1000f * item.fps * (w.toFloat() * h / (1920 * 1080))
            val hdr = runCatching { Media.probe(context, Media.original(context, item.uri)).tenBit }.getOrNull() ?: return
            Settings(context).learnSpeed(spec.effort, hdr, frames / (millis / 1000f))
        }

        suspend fun compressOne(context: Context, store: Store, queued: Item) = oneAtATime.withLock {
            val item = store.byId(queued.id)
            if (item == null || (item.status != Status.PLANNED && item.status != Status.ENCODING)) return@withLock
            store.save(item.copy(status = Status.ENCODING))
            val began = System.currentTimeMillis()
            var from = -1f
            var fromAt = 0L
            var work: Spec? = null
            var expected: Long? = null
            running.value = Running(item.id, item.name, 0f, began)
            Notifications.progress(context, running.value!!, item.urgent, item.uri)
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
                                Notifications.progress(context, it.copy(more = more, hot = Encoder.hot), item.urgent, item.uri)
                            }
                        }
                    }
                    val file = withContext(Dispatchers.Default) {
                        val spec = specFor(context, item)
                        work = spec
                        Report.started(context, item, spec)
                        if (spec.software) {
                            val (w, h) = spec.outputSize(item.width, item.height)
                            val frames = item.durationMs / 1000f * item.fps.takeIf { it > 0 }.let { it ?: 30f } * (w.toFloat() * h / (1920 * 1080))
                            val hdr = runCatching { Media.probe(context, Media.original(context, item.uri)).tenBit }.getOrDefault(false)
                            expected = Benchmark.seconds(context, spec.effort, frames.toLong(), hdr)
                            running.value = running.value?.copy(expected = expected)
                        }
                        // Hours of night work are not spent on a video that would hardly shrink.
                        if (spec.software && !item.urgent && item.spec == null && item.durationMs > 30_000 &&
                            !Encoder.started(context, item, spec)
                        ) {
                            Encoder.checkSpace(context, item)
                            val forecast = Predictor.predict(context, item, spec)
                            if (!Rules.savesEnough(item.size, forecast.range.first)) {
                                throw Skip("Would save only about ${forecast.savedPercent.coerceAtLeast(0)} %")
                            }
                        }
                        // From here on it keeps the number it is being made with.
                        store.byId(item.id)?.takeIf { it.status == Status.ENCODING }
                            ?.let { store.save(it.copy(spec = spec.copy(auto = false).encode())) }
                        Encoder.compress(context, item, spec) {
                            // Finished sections are skipped at once; the estimate counts from there.
                            // Only in the first moments: moved along for ever, it left nothing to judge the pace by.
                            if (from < 0) {
                                from = it
                                fromAt = System.currentTimeMillis()
                            } else if (it > from && System.currentTimeMillis() - fromAt < 2_000) {
                                from = it
                            }
                            running.value = Running(item.id, item.name, it, began, from.coerceAtLeast(0f), expected = expected)
                        }
                    }
                    reporter.cancel()
                    watcher.cancel()
                    store.save(item.copy(status = Status.REVIEW, output = file.path, outputSize = file.length(), note = null))
                    Report.add(context, "Done: ${item.size / 1_000_000} MB became ${file.length() / 1_000_000} MB in ${(System.currentTimeMillis() - began) / 1000} s")
                    finished.value = Finished(item.id, System.currentTimeMillis())
                    if (!item.urgent) Settings(context).addNightResult(item.size - file.length())
                    report(context, item, "Ready to check: ${format(context, item.size)} became ${format(context, file.length())}")
                }
            } catch (e: CancellationException) {
                Report.add(context, "Compression stopped before the end")
                // Still marked as encoding means Android stopped us, not the user.
                store.byId(item.id)?.takeIf { it.status == Status.ENCODING }?.let { store.save(it.copy(status = Status.PLANNED)) }
                kotlin.coroutines.coroutineContext.ensureActive()
            } catch (e: Skip) {
                Report.add(context, "Skipped: ${e.message}")
                store.save(item.copy(status = Status.SKIPPED, note = e.message))
                report(context, item, "Not compressed. ${e.message}")
            } catch (e: Exception) {
                Log.e("Archivist", "Could not compress ${item.name}", e)
                Report.error(context, "Could not compress", e)
                // A passing problem should not rule a video out for good.
                val text = if (item.note == Encoder.TRY_AGAIN) "Could not be compressed on this phone" else Encoder.TRY_AGAIN
                store.save(item.copy(status = Status.SKIPPED, note = text))
                report(context, item, text)
            } finally {
                work?.let { spec -> learn(context, item, spec, (running.value?.done ?: 0f) - from.coerceAtLeast(0f), System.currentTimeMillis() - fromAt) }
                running.value = null
                Notifications.cancelProgress(context)
            }
        }
    }
}
