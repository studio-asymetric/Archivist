package app.archivist

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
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
    val durationMs: Long = 0,
    /** Minutes without a new frame, once that is long enough to worry about. */
    val still: Int = 0,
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
        Rules.percent(done, durationMs) + (secondsLeft(now)?.let { ", ${duration(it)} left" } ?: "")

    /** The line above the progress bar, here and in the notification. */
    fun headline(hot: Boolean, now: Long): String = when {
        hot -> "Cooling down, ${describe(now)}"
        still > 0 -> "No new frame for $still min, at ${Rules.percent(done, durationMs)}"
        else -> "Compressing: ${describe(now)}"
    }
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
        val cableOnly = inputData.getBoolean(CABLE, false)
        if (cableOnly && !Scheduler.plugged(context)) {
            // The cable is gone: back to waiting for Android to say the phone is charging.
            Scheduler.startNight(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
            return Result.success()
        }
        var unplugged = false
        /** Time spent waiting for "compress now", which is not work on the night's videos. */
        var waitedMs = 0L
        Report.add(context, "Round started (${if (urgentOnly) "compress now" else "night"}), ${store.get(Status.ENCODING, Status.PLANNED).size} waiting")
        Report.phone(context)
        if (!urgentOnly) {
            since = SystemClock.elapsedRealtime()
            working = true
            Scheduler.checkLater(context)
        }
        if (!urgentOnly) {
            NightReady.answered(context)
            Notifications.cancelNight(context)
        }
        Report.round(context, true)
        var pickedUp = false
        var turnOver = false
        val turnBegan = SystemClock.elapsedRealtime()
        try {
            coroutineScope {
                var outOfSpace = false
                var endless = false
                var turnLogged = -1L
                var stop = {}
                val over = { turnOver = true; stop() }
                val work = launch {
                    while (true) {
                        if (Scheduler.paused(context)) break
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
                            waitedMs += 10_000
                            continue
                        }
                        // Copies nobody has looked at must not fill the phone.
                        if (!urgentOnly && store.get(Status.REVIEW).sumOf { it.outputSize } >= Rules.UNCHECKED_LIMIT) {
                            Report.add(context, "Waiting: too many results to be checked")
                            break
                        }
                        val long = showProgress(item.name + if (queue.size > 1) " (${queue.size - 1} more)" else "")
                        // Without long-running mode Android cuts the work off after 10 minutes, and after a
                        // few such cuts it waits longer and longer before the next turn. So stop in time.
                        if (long != endless || turnLogged != item.id) Report.add(context, if (long) "Long mode, kind $longType" else "Short turns, no long mode")
                        turnLogged = item.id
                        endless = long
                        Encoder.turnEnds = if (long) Long.MAX_VALUE else turnBegan + TURN_MS
                        Encoder.turnOver = over
                        compressOne(context, store, item)
                        if (store.byId(item.id)?.note?.startsWith(Encoder.NO_SPACE) == true) outOfSpace = true
                    }
                }
                stop = { work.cancel() }
                val clock = launch {
                    while (true) {
                        delay(5_000)
                        if (!endless && SystemClock.elapsedRealtime() - turnBegan > TURN_MS) over()
                    }
                }
                // In long-running mode Android itself does not stop the work when the phone is picked up.
                val watcher = launch {
                    val power = context.getSystemService(PowerManager::class.java)
                    var on = 0
                    while (!urgentOnly) {
                        delay(5_000)
                        if (cableOnly && !Scheduler.plugged(context)) {
                            unplugged = true
                            work.cancel()
                        }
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
                clock.cancel()
            }
        } finally {
            val why = when {
                pickedUp -> "the phone was picked up"
                unplugged -> "the cable was pulled"
                turnOver -> "a short turn, the next one follows"
                isStopped && Build.VERSION.SDK_INT >= 31 -> "Android stopped it, reason $stopReason"
                isStopped -> "Android stopped it"
                else -> "nothing left"
            }
            Report.add(context, "Round ended: $why")
            Report.phone(context)
            Report.round(context, false)
            if (!urgentOnly) {
                working = false
                Night.worked(context, (SystemClock.elapsedRealtime() - turnBegan - waitedMs).coerceAtLeast(0))
            }
            if (Build.VERSION.SDK_INT >= 35 && isStopped && stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT) {
                val again = System.currentTimeMillis() + 18 * 3_600_000L
                if (longType == ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) Settings(context).longNowAgain = again
                else Settings(context).longModeAgain = again
            }
            // "Compress now" reports each video by itself, right away.
            if (!urgentOnly && store.get(Status.REVIEW).isNotEmpty()) Scheduler.morningReview(context)
            // Android ends the work as "not charging" although the cable is in. Asked again the same
            // way it ends at once, over and over, and the night stands still.
            if (!urgentOnly && isStopped && Build.VERSION.SDK_INT >= 31 && stopReason == WorkInfo.STOP_REASON_CONSTRAINT_CHARGING &&
                Scheduler.plugged(context) && Night.isNow(context) && !Scheduler.paused(context)
            ) Scheduler.startNight(context, ExistingWorkPolicy.REPLACE, cableOnly = true)
        }
        // A new turn, for when the phone is left alone again. "Retry" would wait longer every time, up to hours.
        if (pickedUp && !Scheduler.paused(context) && Night.isNow(context) && store.get(Status.PLANNED).any { !it.urgent }) Notifications.night(context)
        if (unplugged) Scheduler.startNight(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        else if (pickedUp || turnOver && !urgentOnly) Scheduler.startNight(context, ExistingWorkPolicy.APPEND_OR_REPLACE, cableOnly)
        else if (turnOver) Scheduler.startNow(context)
        return Result.success()
    }

    /** The kind of long-running mode this turn is in. */
    private var longType = 0

    /**
     * Long-running mode has no 10-minute turns, but Android allows it for 6 hours a day and only
     * with battery optimisation off. Asking without permission confuses WorkManager: it then no
     * longer stops the work when Android says so. The 6 hours are counted for each kind apart, so
     * the day's "compress now" and the night begin with one each. Returns whether it is on.
     */
    private suspend fun showProgress(text: String): Boolean {
        val exempt = applicationContext.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(applicationContext.packageName)
        val urgent = inputData.getBoolean(URGENT, false)
        if (!urgent && !exempt) return false
        val settings = Settings(applicationContext)
        val type = if (Build.VERSION.SDK_INT >= 35) {
            val now = System.currentTimeMillis()
            val day = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC.takeIf { now >= settings.longNowAgain }
            val night = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING.takeIf { now >= settings.longModeAgain }
            // Kept to one kind while it lasts, or changing would spend both.
            longType.takeIf { it != 0 && (it == day || it == night) } ?: (if (urgent) day ?: night else night ?: day) ?: return false
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        longType = type
        // Refused unless battery optimisation is off for us. The work still runs, in shorter turns.
        return runCatching {
            setForeground(ForegroundInfo(Notifications.WORKING, Notifications.working(applicationContext, text), type))
        }.onFailure { Log.w("Archivist", "No long-running mode", it) }.isSuccess
    }

    companion object {
        const val URGENT = "urgent"
        const val CABLE = "cable"

        /** Android cuts at 10 minutes, and the encoder can take a minute to let go. */
        private const val TURN_MS = 8 * 60_000L + 15_000

        /** True while the night work runs. Falls back to false when Android closes the app. */
        @Volatile var working = false
            private set
        @Volatile private var since = 0L

        /** How long the present turn of the night has been going. */
        fun turnMs() = if (working) SystemClock.elapsedRealtime() - since else 0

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
            running.value = Running(item.id, item.name, 0f, began, durationMs = item.durationMs)
            Encoder.moved()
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
                        val stall = Stall()
                        while (true) {
                            delay(1000)
                            val said = stall.check(SystemClock.elapsedRealtime(), Encoder.beat, Encoder.hot)
                            running.value?.let {
                                if (said != null) {
                                    Report.add(context, "$said, at ${Rules.percent(it.done, item.durationMs)}")
                                    Report.phone(context)
                                }
                                running.value = it.copy(still = stall.minutes)
                            }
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
                            !Encoder.started(context, item, spec) &&
                            // Cut off in the middle of it once: another try might end the same way, turn after turn.
                            Settings(context).forecasting != item.id
                        ) {
                            Encoder.checkSpace(context, item)
                            Settings(context).forecasting = item.id
                            val forecast = Predictor.predict(context, item, spec)
                            Settings(context).forecasting = -1
                            if (!Rules.savesEnough(item.size, forecast.range.first)) {
                                throw Skip("Would save only about ${forecast.savedPercent.coerceAtLeast(0)} %")
                            }
                        }
                        // From here on it keeps the number it is being made with. Its parts are filed under
                        // exactly these settings, so that the next turn finds them.
                        val kept = spec.copy(auto = false)
                        store.byId(item.id)?.takeIf { it.status == Status.ENCODING }
                            ?.let { store.save(it.copy(spec = kept.encode())) }
                        Encoder.compress(context, item, kept) {
                            // Finished sections are skipped at once; the estimate counts from there.
                            // Only in the first moments: moved along for ever, it left nothing to judge the pace by.
                            if (from < 0) {
                                from = it
                                fromAt = System.currentTimeMillis()
                            } else if (it > from && System.currentTimeMillis() - fromAt < 2_000) {
                                from = it
                            }
                            running.value = Running(item.id, item.name, it, began, from.coerceAtLeast(0f), expected = expected, durationMs = item.durationMs,
                                still = running.value?.still ?: 0)
                        }
                    }
                    reporter.cancel()
                    watcher.cancel()
                    store.save(item.copy(status = Status.REVIEW, output = file.path, outputSize = file.length(), note = null, compressedAt = System.currentTimeMillis()))
                    Report.add(context, "Done: ${item.size / 1_000_000} MB became ${file.length() / 1_000_000} MB in ${(System.currentTimeMillis() - began) / 1000} s")
                    finished.value = Finished(item.id, System.currentTimeMillis())
                    // "Compress now" ones finished during the night's hours are part of the night too.
                    if (!item.urgent || Night.isNow(context)) {
                        Settings(context).addNightResult(item.size - file.length())
                        Night.done(context, item.size - file.length())
                    }
                    report(context, item, "Ready to check: ${format(context, item.size)} became ${format(context, file.length())}")
                }
            } catch (e: CancellationException) {
                Report.add(context, "Compression stopped before the end")
                // Still marked as encoding means Android stopped us, not the user.
                store.byId(item.id)?.takeIf { it.status == Status.ENCODING }?.let {
                    // Half done: it goes first when the work carries on.
                    val first = store.get(Status.PLANNED).filter { other -> other.urgent == it.urgent }.minOfOrNull { other -> other.position }
                    store.save(it.copy(status = Status.PLANNED, position = if (first != null && first <= it.position) first - 1 else it.position))
                }
                kotlin.coroutines.coroutineContext.ensureActive()
            } catch (e: Skip) {
                Report.add(context, "Skipped: ${e.message}")
                if (!item.urgent || Night.isNow(context)) Night.skipped(context)
                store.save(item.copy(status = Status.SKIPPED, note = e.message, compressedAt = System.currentTimeMillis()))
                report(context, item, "Not compressed. ${e.message}")
            } catch (e: Exception) {
                Log.e("Archivist", "Could not compress ${item.name}", e)
                Report.error(context, "Could not compress", e)
                // A passing problem should not rule a video out for good.
                val text = if (item.note == Encoder.TRY_AGAIN) "Could not be compressed on this phone" else Encoder.TRY_AGAIN
                store.save(item.copy(status = Status.SKIPPED, note = text, compressedAt = System.currentTimeMillis()))
                report(context, item, text)
            } finally {
                work?.let { spec -> learn(context, item, spec, (running.value?.done ?: 0f) - from.coerceAtLeast(0f), System.currentTimeMillis() - fromAt) }
                running.value = null
                Notifications.cancelProgress(context)
            }
        }
    }
}
