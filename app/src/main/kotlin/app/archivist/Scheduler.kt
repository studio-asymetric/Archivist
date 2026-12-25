package app.archivist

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
    const val STOP = "app.archivist.STOP"
    const val DECLINE = "app.archivist.DECLINE"
    const val CHECK = "app.archivist.CHECK"
    private const val NIGHT_WORK = "night"
    private const val NOW_WORK = "now"

    /** Starts immediately, on battery too. */
    fun startNow(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            NOW_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<NightWorker>().setInputData(workDataOf(NightWorker.URGENT to true)).build(),
        )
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
        val night = if (settings.plugInTime < settings.wakeTime) {
            time >= settings.plugInTime.minusMinutes(30) && time < settings.wakeTime
        } else {
            time >= settings.plugInTime.minusMinutes(30) || time < settings.wakeTime
        }
        if (night) alarm(context, MORNING, Rules.next(settings.wakeTime, LocalDateTime.now()))
        else Notifications.morning(context)
    }

    /** Android starts the work once the phone is charging and left alone. */
    fun startNight(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        NightReady.planned(context)
        val constraints = Constraints.Builder()
            .setRequiresCharging(true)
            .setRequiresDeviceIdle(true)
            .setRequiresStorageNotLow(true)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            NIGHT_WORK, policy,
            OneTimeWorkRequestBuilder<NightWorker>().setConstraints(constraints).build(),
        )
    }

    /** Looks again in a while whether the night is still moving. */
    fun checkLater(context: Context) = alarm(context, CHECK, LocalDateTime.now().plusMinutes(45))

    /**
     * When Android closes the app in the middle of the night it promises to start the work again,
     * but on a quiet phone that can take until something else happens. Asking anew starts it at once.
     */
    fun check(context: Context) {
        val waiting = WorkManager.getInstance(context).getWorkInfosForUniqueWork(NIGHT_WORK).get().any { !it.state.isFinished }
        // Plugging in again wakes the work by itself.
        if (!waiting || !context.getSystemService(BatteryManager::class.java).isCharging) return
        if (!NightWorker.working) startNight(context, ExistingWorkPolicy.REPLACE)
        checkLater(context)
    }

    /** Pauses the video being compressed; the others carry on. */
    fun pause(context: Context) {
        val store = Store.get(context)
        store.get(Status.ENCODING).forEach { store.save(it.copy(status = Status.PAUSED)) }
    }

    /** Stops everything for now. "Compress now" videos wait in the queue until resumed. */
    fun stop(context: Context) {
        val store = Store.get(context)
        store.get(Status.PLANNED, Status.ENCODING).filter { it.urgent }.forEach { store.save(it.copy(status = Status.PAUSED)) }
        stopNight(context)
        WorkManager.getInstance(context).cancelUniqueWork(NOW_WORK)
        Notifications.cancelProgress(context)
    }

    fun stopNight(context: Context) {
        NightReady.answered(context)
        WorkManager.getInstance(context).cancelUniqueWork(NIGHT_WORK)
    }

    fun evening(context: Context) {
        Replacer.purge(context)
        Media.scan(context)
        ChargeWorker.schedule(context)
        val store = Store.get(context)
        // There may be room by now.
        store.get(Status.SKIPPED).filter { it.note == Encoder.TRY_AGAIN || it.note?.startsWith(Encoder.NO_SPACE) == true }
            .forEach { store.save(it.copy(status = Status.PLANNED, note = it.note.takeIf { n -> n == Encoder.TRY_AGAIN }, urgent = false)) }
        val planned = store.get(Status.PLANNED, Status.ENCODING).filter { !it.urgent }
        if (planned.isNotEmpty()) {
            Notifications.evening(context, planned)
            if (Settings(context).compressIfIgnored) startNight(context) else stopNight(context)
        }
        scheduleEvening(context)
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
                    Scheduler.STOP -> Scheduler.stop(app)
                    Scheduler.MORNING -> Notifications.morning(app)
                    Scheduler.CHECK -> Scheduler.check(app)
                    Scheduler.APPROVE -> { Scheduler.startNight(app); Notifications.cancelEvening(app) }
                    Scheduler.DECLINE -> { Scheduler.stopNight(app); Notifications.cancelEvening(app) }
                    Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                        if (Settings(app).setupDone) {
                            Scheduler.scheduleEvening(app)
                            ChargeWorker.schedule(app)
                        }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
