package app.archivist

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Works through the plan. Android stops it when the phone is unplugged, picked up,
 * or after its time limit, and starts it again later; finished videos are kept and the
 * interrupted one starts over.
 */
class NightWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val store = Store.get(context)
        val queue = store.get(Status.ENCODING, Status.PLANNED)
        logLastExit(context)
        try {
            queue.forEachIndexed { index, item ->
                showProgress("${index + 1} of ${queue.size}: ${item.name}")
                while (context.getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                    delay(60_000)
                }
                compressOne(context, store, item)
            }
        } finally {
            if (store.get(Status.REVIEW).isNotEmpty()) Scheduler.morningReview(context)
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
        suspend fun compressOne(context: Context, store: Store, item: Item) {
            store.save(item.copy(status = Status.ENCODING))
            try {
                val file = Encoder.compress(context, item, Settings(context).quality)
                store.save(item.copy(status = Status.REVIEW, output = file.path, outputSize = file.length(), note = null))
            } catch (e: CancellationException) {
                store.save(item.copy(status = Status.PLANNED))
                throw e
            } catch (e: Skip) {
                store.save(item.copy(status = Status.SKIPPED, note = e.message))
            } catch (e: Exception) {
                Log.e("Archivist", "Could not compress ${item.name}", e)
                store.save(item.copy(status = Status.SKIPPED, note = "Could not be compressed on this phone"))
            }
        }
    }
}
