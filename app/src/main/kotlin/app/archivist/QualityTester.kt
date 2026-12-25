package app.archivist

import android.content.Context
import android.content.pm.ServiceInfo
import android.media.MediaExtractor
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/** How long a stretch of video the quality test compares. */
const val TEST_MS = 5_000L

/** The quality numbers a test can try, from the smallest file to the best picture. */
val TEST_STEPS = listOf(27, 25, 24, 22, 21, 19, 18, 16)

/**
 * One quality test: a few seconds of one video, compressed once for every number asked for, to be
 * looked at side by side. There is only ever one; a new one takes its place.
 */
data class QualityTest(
    val uri: Uri, val name: String, val size: Long, val durationMs: Long, val width: Int, val height: Int,
    val startMs: Long,
    /** Numbers asked for, the smallest file first. */
    val steps: List<Int>,
    /** What the video's own picture takes up in those seconds. */
    val originalBytes: Long,
    /** What each finished number made of the same seconds. */
    val made: Map<Int, Long> = emptyMap(),
    val failed: Boolean = false,
    /** The result has been opened, so it no longer asks for attention in the queue. */
    val seen: Boolean = false,
) {
    val ready get() = !failed && steps.all { it in made }
    val sizeClass get() = Size.of(minOf(width, height))

    /** What the whole video would come to at [step], judged by these seconds. */
    fun whole(step: Int): Long =
        if (originalBytes <= 0) 0 else (size * (made.getValue(step).toDouble() / originalBytes)).toLong().coerceAtMost(size)
}

/** Where the test is noted down and its files are kept, and the work that makes them. */
object QualityTests {
    val current = MutableStateFlow<QualityTest?>(null)
    private const val WORK = "qualitytest"
    private var loaded = false

    private fun prefs(context: Context) = context.getSharedPreferences("qualitytest", Context.MODE_PRIVATE)
    private fun folder(context: Context) = File(context.filesDir, "qualitytest")
    fun file(context: Context, step: Int) = File(folder(context), "rf$step.mp4")

    @Synchronized
    fun load(context: Context): QualityTest? {
        if (!loaded) {
            loaded = true
            current.value = prefs(context).getString("test", null)?.let { runCatching { decode(it) }.getOrNull() }
        }
        return current.value
    }

    @Synchronized
    fun save(context: Context, test: QualityTest?) {
        loaded = true
        current.value = test
        prefs(context).edit().putString("test", test?.let(::encode)).apply()
    }

    private fun encode(t: QualityTest) = JSONObject()
        .put("uri", t.uri.toString()).put("name", t.name).put("size", t.size).put("duration", t.durationMs)
        .put("width", t.width).put("height", t.height).put("start", t.startMs).put("original", t.originalBytes)
        .put("steps", JSONArray(t.steps))
        .put("made", JSONObject().also { made -> t.made.forEach { made.put(it.key.toString(), it.value) } })
        .put("failed", t.failed).put("seen", t.seen).toString()

    private fun decode(text: String): QualityTest {
        val j = JSONObject(text)
        val steps = j.getJSONArray("steps")
        val made = j.getJSONObject("made")
        return QualityTest(
            Uri.parse(j.getString("uri")), j.getString("name"), j.getLong("size"), j.getLong("duration"),
            j.getInt("width"), j.getInt("height"), j.getLong("start"), List(steps.length()) { steps.getInt(it) },
            j.getLong("original"), made.keys().asSequence().associate { it.toInt() to made.getLong(it) },
            j.getBoolean("failed"), j.getBoolean("seen"),
        )
    }

    /**
     * The liveliest stretch: where the video spends the most data, which is where there is the most
     * movement and detail, and where compression shows first. Returns where each second starts and
     * how many bytes of picture it has.
     */
    fun seconds(context: Context, video: Uri): LongArray {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, Media.original(context, video), null)
            extractor.selectFirst("video/") ?: return LongArray(0)
            val bytes = ArrayList<Long>()
            while (extractor.sampleTime >= 0) {
                val second = (extractor.sampleTime / 1_000_000).toInt()
                while (bytes.size <= second) bytes.add(0)
                bytes[second] = bytes[second] + extractor.sampleSize.coerceAtLeast(0)
                if (!extractor.advance()) break
            }
            bytes.toLongArray()
        } finally {
            extractor.release()
        }
    }

    /** The first second of the busiest [TEST_MS]. */
    fun busiest(seconds: LongArray): Long {
        val length = (TEST_MS / 1000).toInt()
        if (seconds.size <= length) return 0
        return (0..seconds.size - length).maxBy { from -> (from until from + length).sumOf { seconds[it] } } * 1000L
    }

    fun start(context: Context, video: Video, fromMs: Long, steps: List<Int>, seconds: LongArray) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
        folder(context).deleteRecursively()
        val from = (fromMs / 1000).toInt()
        val bytes = (from until from + (TEST_MS / 1000).toInt()).sumOf { seconds.getOrElse(it) { 0L } }
        save(context, QualityTest(
            video.uri, video.name, video.size, video.durationMs, video.width, video.height, fromMs,
            steps.sortedDescending(), bytes,
        ))
        run(context)
    }

    fun run(context: Context) = WorkManager.getInstance(context)
        .enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<QualityWorker>().build())

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
        folder(context).deleteRecursively()
        save(context, null)
    }

    /** Makes every number still missing, one after another. */
    suspend fun make(context: Context) {
        var test = load(context) ?: return
        val settings = Settings(context)
        val source = Media.original(context, test.uri)
        val probe = Media.probe(context, source)
        val wanted = Encoder.adjusted(settings.spec(true), probe)
        val fps = probe.fps.roundToInt().coerceIn(1, 120).takeIf { probe.fps > 0 } ?: 30
        val dir = folder(context).apply { mkdirs() }
        val startUs = keyFrameMs(context, source, test.startMs) * 1000
        val endUs = minOf(startUs + TEST_MS * 1000, probe.durationMs * 1000)
        for (step in test.steps.filter { it !in test.made }) {
            // The same number the whole video would get at this step of the slider.
            val spec = wanted.copy(software = true, crf = Tuning.crf(wanted.effort) + (step - RECOMMENDED_QUALITY))
            val section = File(dir, "section-00000").apply { delete() }
            SoftwareEncoder.section(context, source, section, spec, fps, startUs, endUs, probe) {}
            Joiner.playable(context, test.uri, section, file(context, step), spec.sdr)
            // Another test may have taken this one's place in the meantime.
            test = current.value?.takeIf { it.uri == test.uri && it.startMs == test.startMs }
                ?.let { it.copy(made = it.made + (step to section.length())) } ?: return
            section.delete()
            save(context, test)
        }
    }
}

/** Runs a quality test while the app is closed or elsewhere. */
class QualityWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        val context = applicationContext
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        // Refused when the app may not start such work from where it is; it then runs in shorter turns.
        runCatching { setForeground(ForegroundInfo(Notifications.TESTING, Notifications.testing(context), type)) }
        try {
            QualityTests.make(context)
            QualityTests.current.value?.takeIf { it.ready }?.let { Notifications.testReady(context, it.name) }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Archivist", "Could not make the quality test", e)
            Report.error(context, "Could not make the quality test", e)
            QualityTests.current.value?.let { QualityTests.save(context, it.copy(failed = true)) }
            Result.success()
        }
    }
}
