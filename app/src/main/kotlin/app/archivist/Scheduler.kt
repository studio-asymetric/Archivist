package app.archivist

import android.content.IntentFilter
import java.util.concurrent.TimeUnit
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.concurrent.thread

object Scheduler {
    const val EVENING = "app.archivist.EVENING"
    const val MORNING = "app.archivist.MORNING"
    const val APPROVE = "app.archivist.APPROVE"
    const val PAUSE = "app.archivist.PAUSE"
    const val RESUME = "app.archivist.RESUME"
    const val FINISH = "app.archivist.FINISH"
    const val RESUME_TONIGHT = "app.archivist.RESUME_TONIGHT"
    const val DECLINE = "app.archivist.DECLINE"
    const val CHECK = "app.archivist.CHECK"
    const val NIGHT = "app.archivist.NIGHT"
    private const val NIGHT_WORK = "night"
    private const val NOW_WORK = "now"

    /** Starts immediately, on battery too. */
    fun startNow(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            NOW_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<NightWorker>().setInputData(workDataOf(NightWorker.URGENT to true)).build(),
        )
    }

    /** Starts "compress now" again if videos wait for it and nothing is working on them. Blocking. */
    fun ensureNow(context: Context) {
        val running = WorkManager.getInstance(context).getWorkInfosForUniqueWork(NOW_WORK).get().any { !it.state.isFinished }
        if (!running) startNow(context)
    }

    fun broadcast(context: Context, action: String): PendingIntent = PendingIntent.getBroadcast(
        context, action.hashCode(), Intent(context, AlarmReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun alarm(context: Context, action: String, at: LocalDateTime) {
        context.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            broadcast(context, action),
        )
    }

    /** The one daily alarm, 30 minutes before the usual plug-in time. */
    fun scheduleEvening(context: Context) =
        alarm(context, EVENING, Rules.next(Settings(context).plugInTime.minusMinutes(30), LocalDateTime.now()))

    /** Right away, or at wake-up time if the night is not over. */
    fun morningReview(context: Context) {
        val settings = Settings(context)
        val time = LocalDateTime.now().toLocalTime()
        val night = Rules.minutesUntilNight(time, settings.plugInTime, settings.wakeTime) == 0L
        if (night) alarm(context, MORNING, Rules.next(settings.wakeTime, LocalDateTime.now()))
        else morning(context)
    }

    /** What came of the night, or why nothing did. Finished videos of other days are only a reminder. */
    fun morning(context: Context) {
        val said = Night.close(context)?.let { Night.report(it, Night.size(context)) }
        Notifications.cancelNight(context)
        if (said != null) {
            Report.add(context, "Morning report: ${said.first}")
            Notifications.report(context, said.first, said.second)
        } else Notifications.morning(context)
    }

    /** The night's hours have begun: say what it takes for the work to start. */
    fun night(context: Context) {
        val waiting = Store.get(context).get(Status.PLANNED).any { !it.urgent }
        if (waiting && !paused(context) && !NightWorker.working && Night.isNow(context)) Notifications.night(context)
    }

    /** Android starts the work once the phone is charging and left alone. */
    fun startNight(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP, cableOnly: Boolean = false) {
        NightReady.planned(context)
        Night.wanted(context)
        // [cableOnly]: Android has said "not charging" about a phone on its cable, as it can once the
        // battery is full. The work then watches the cable itself.
        val constraints = Constraints.Builder()
            .setRequiresCharging(!cableOnly)
            .setRequiresDeviceIdle(true)
            .setRequiresStorageNotLow(true)
            .build()
        // "Tonight" means tonight: a phone on a charger in the afternoon does not start it.
        val settings = Settings(context)
        val wait = Rules.minutesUntilNight(java.time.LocalTime.now(), settings.plugInTime, settings.wakeTime)
        WorkManager.getInstance(context).enqueueUniqueWork(
            NIGHT_WORK, policy,
            OneTimeWorkRequestBuilder<NightWorker>().setConstraints(constraints).setInitialDelay(wait, TimeUnit.MINUTES)
                .setInputData(workDataOf(NightWorker.CABLE to cableOnly)).build(),
        )
        // The night always gets an answer in the morning, above all when nothing ran.
        val now = LocalDateTime.now()
        alarm(context, MORNING, Rules.next(settings.wakeTime, if (wait == 0L) now else Rules.next(settings.plugInTime, now)))
    }

    /** On its cable or stand, whether or not the battery is taking anything in. */
    fun plugged(context: Context) = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0).let { it != null && it != 0 }

    /** Looks again in a while whether the night is still moving. */
    fun checkLater(context: Context) = alarm(context, CHECK, LocalDateTime.now().plusMinutes(45))

    /**
     * When Android closes the app in the middle of the night it promises to start the work again,
     * but on a quiet phone that can take until something else happens. Asking anew starts it at once.
     */
    fun check(context: Context) {
        val waiting = WorkManager.getInstance(context).getWorkInfosForUniqueWork(NIGHT_WORK).get().any { !it.state.isFinished }
        // Plugging in again wakes the work by itself.
        if (!waiting || !plugged(context)) return
        if (!NightWorker.working) startNight(context, ExistingWorkPolicy.REPLACE)
        checkLater(context)
    }

    /**
     * Pauses the whole queue: nothing starts until the person says so. The videos stay as they are,
     * waiting, and finished parts are kept. Pausing one video is [pauseOne].
     */
    fun pause(context: Context) {
        val store = Store.get(context)
        Settings(context).queuePaused = true
        store.get(Status.ENCODING).forEach { store.save(it.copy(status = Status.PLANNED)) }
        stopNight(context)
        WorkManager.getInstance(context).cancelUniqueWork(NOW_WORK)
        Notifications.cancelProgress(context)
        val waiting = store.get(Status.PLANNED)
        if (waiting.isNotEmpty()) Notifications.paused(context, waiting.size)
        store.changes.value++
    }

    /** True while the person has the whole queue paused. */
    fun paused(context: Context): Boolean {
        val settings = Settings(context)
        // An earlier version marked every video instead: that was a pause of the queue.
        val old = settings.held
        if (old.isNotEmpty()) {
            val store = Store.get(context)
            val marked = old.mapNotNull { store.byId(it.toLong()) }.filter { it.status == Status.PAUSED }
            settings.held = emptySet()
            if (marked.isNotEmpty()) settings.queuePaused = true
            marked.forEach { store.save(it.copy(status = Status.PLANNED)) }
        }
        return settings.queuePaused
    }

    /** Ends a pause of the whole queue. Videos paused one by one stay paused. */
    fun resume(context: Context) {
        if (!paused(context)) return
        val store = Store.get(context)
        Settings(context).queuePaused = false
        Notifications.cancelPaused(context)
        val waiting = store.get(Status.PLANNED)
        if (waiting.any { it.urgent }) startNow(context)
        if (waiting.any { !it.urgent }) startNight(context)
        store.changes.value++
    }

    /** "Compress now" from a button: asking for it also ends a paused queue. */
    fun compressNow(context: Context) {
        resume(context)
        startNow(context)
    }

    fun pauseOne(context: Context, id: Long) {
        val store = Store.get(context)
        store.byId(id)?.takeIf { it.status == Status.PLANNED || it.status == Status.ENCODING }
            ?.let { store.save(it.copy(status = Status.PAUSED)) }
    }

    fun resumeOne(context: Context, id: Long) {
        val store = Store.get(context)
        val item = store.byId(id)?.takeIf { it.status == Status.PAUSED } ?: return
        store.save(item.copy(status = Status.PLANNED))
        if (item.urgent) startNow(context) else startNight(context)
    }

    /** Moves "compress now" videos into the night, with the same settings, so finished parts count. */
    fun finishTonight(context: Context, only: Long? = null) {
        val store = Store.get(context)
        val moved = store.get(Status.PLANNED, Status.ENCODING, Status.PAUSED).filter { it.urgent && (only == null || it.id == only) }
        WorkManager.getInstance(context).cancelUniqueWork(NOW_WORK)
        moved.forEach {
            // Moving them all leaves the ones paused one by one as they are.
            val status = if (only == null && it.status == Status.PAUSED) Status.PAUSED else Status.PLANNED
            store.save(it.copy(urgent = false, status = status, spec = NightWorker.specFor(context, it).encode()))
        }
        Notifications.cancelProgress(context)
        // The others still wanted now carry on.
        if (store.get(Status.PLANNED, Status.ENCODING).any { it.urgent }) startNow(context)
        if (moved.isNotEmpty()) startNight(context)
    }

    fun stopNight(context: Context) {
        NightReady.answered(context)
        WorkManager.getInstance(context).cancelUniqueWork(NIGHT_WORK)
    }

    /** After the usual hours changed, work already waiting is asked for anew. */
    fun replan(context: Context) {
        val waiting = Store.get(context).get(Status.PLANNED, Status.ENCODING).any { !it.urgent }
        if (waiting && !NightWorker.working) startNight(context, ExistingWorkPolicy.REPLACE)
    }

    fun evening(context: Context) {
        Replacer.purge(context)
        Media.scan(context)
        ChargeWorker.schedule(context)
        val store = Store.get(context)
        // There may be room by now.
        store.get(Status.SKIPPED).filter { it.note == Encoder.TRY_AGAIN || it.note?.startsWith(Encoder.NO_SPACE) == true }
            .forEach { store.save(it.copy(status = Status.PLANNED, note = it.note.takeIf { n -> n == Encoder.TRY_AGAIN }, urgent = false)) }
        var planned = store.get(Status.PLANNED, Status.ENCODING).filter { !it.urgent }
        // Nothing new today: start on the older ones, so there is a night's work to announce.
        if (planned.isEmpty() && Media.older(context)) planned = store.get(Status.PLANNED).filter { !it.urgent }
        // A paused queue plans nothing: the evening only asks whether to resume.
        if (paused(context)) Night.begin(context, planned.size)
        else if (planned.isNotEmpty()) {
            Notifications.evening(context, NightPlan.of(context).tonight.ifEmpty { planned })
            Night.begin(context, planned.size)
            if (Settings(context).compressIfIgnored) startNight(context) else {
                // Without a yes nothing was promised.
                Night.declined(context, true)
                stopNight(context)
            }
            val settings = Settings(context)
            alarm(context, NIGHT, Rules.next(settings.plugInTime, LocalDateTime.now()))
        }
        remind(context)
        // Pause holds until the user says otherwise; the evening is when to ask.
        if (paused(context) && planned.isNotEmpty()) Notifications.resumeTonight(context, planned.size)
        scheduleEvening(context)
    }

    /** Once a week, while smaller copies still wait to be checked. */
    private fun remind(context: Context) {
        val settings = Settings(context)
        if (Store.get(context).get(Status.REVIEW).isEmpty()) return
        if (System.currentTimeMillis() - settings.remindedAt >= 7 * 86_400_000L) Notifications.morning(context)
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        thread {
            try {
                when (intent.action) {
                    Scheduler.EVENING -> Scheduler.evening(app)
                    Scheduler.PAUSE -> Scheduler.pause(app)
                    Scheduler.RESUME -> Scheduler.resume(app)
                    Scheduler.RESUME_TONIGHT -> {
                        Scheduler.finishTonight(app)
                        Scheduler.resume(app)
                    }
                    Scheduler.FINISH -> Scheduler.finishTonight(app)
                    Scheduler.MORNING -> Scheduler.morning(app)
                    Scheduler.NIGHT -> Scheduler.night(app)
                    Scheduler.CHECK -> Scheduler.check(app)
                    Scheduler.APPROVE -> { Scheduler.resume(app); Scheduler.startNight(app); Notifications.cancelEvening(app) }
                    Scheduler.DECLINE -> { Night.declined(app, true); Scheduler.stopNight(app); Notifications.cancelEvening(app) }
                    Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                        // After an update its own announcement has done its job.
                        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                            Notifications.cancelNews(app)
                            Installer.clean(app)
                        }
                        if (Settings(app).setupDone) {
                            Scheduler.paused(app)
                            // What an update or a restart cut off carries on without waiting to be asked.
                            val waiting = Store.get(app).get(Status.PLANNED, Status.ENCODING)
                            if (waiting.any { it.urgent }) Scheduler.ensureNow(app)
                            if (waiting.any { !it.urgent } && Night.isNow(app)) Scheduler.startNight(app)
                            Scheduler.scheduleEvening(app)
                            ChargeWorker.schedule(app)
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
