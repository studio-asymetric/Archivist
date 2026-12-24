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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The video being compressed, how far it is, and when it started. */
data class Running(val id: Long, val done: Float, val since: Long)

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
        const val URGENT = "urgent"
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
            running.value = Running(item.id, 0f, began)
            try {
                coroutineScope {
                    // Pausing or removing the video in the app stops the work on it.
                    val watcher = launch {
                        store.changes.collect {
                            if (store.byId(item.id)?.status != Status.ENCODING) this@coroutineScope.cancel()
                        }
                    }
                    val file = withContext(Dispatchers.Default) {
                        Encoder.compress(context, item, specFor(context, item)) { running.value = Running(item.id, it, began) }
                    }
                    watcher.cancel()
                    store.save(item.copy(status = Status.REVIEW, output = file.path, outputSize = file.length(), note = null))
                }
            } catch (e: CancellationException) {
                // Still marked as encoding means Android stopped us, not the user.
                store.byId(item.id)?.takeIf { it.status == Status.ENCODING }?.let { store.save(it.copy(status = Status.PLANNED)) }
                kotlin.coroutines.coroutineContext.ensureActive()
            } catch (e: Skip) {
                store.save(item.copy(status = Status.SKIPPED, note = e.message))
            } catch (e: Exception) {
                Log.e("Archivist", "Could not compress ${item.name}", e)
                store.save(item.copy(status = Status.SKIPPED, note = "Could not be compressed on this phone"))
            } finally {
                running.value = null
            }
        }
    }
}
