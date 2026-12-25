package app.archivist

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.time.Duration
import java.time.LocalTime
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** What compressing a video would bring, before doing it. */
data class Forecast(
    val range: LongRange,
    /** Rough working time, null if unknown. */
    val seconds: Long?,
    /** Bits needed per pixel. Noise, water, leaves and shaking need many; a still scene needs few. */
    val bitsPerPixel: Double?,
    val original: Long,
) {
    val savedPercent = (100 - (range.first + range.last) / 2 * 100 / original.coerceAtLeast(1)).toInt()
    val worthIt = Rules.savesEnough(original, (range.first + range.last) / 2)

    fun describe(size: (Long) -> String): String {
        if (!worthIt) return "not worth it, would save " + if (savedPercent > 0) "only about $savedPercent %" else "nothing"
        val difficulty = when {
            bitsPerPixel == null -> null
            bitsPerPixel < 0.03 -> "easy to compress"
            bitsPerPixel > 0.08 -> "hard to compress"
            else -> null
        }
        return listOfNotNull(
            "saves about $savedPercent % (${size(range.first)} to ${size(range.last)} left)",
            seconds?.let { if (it < 60) "takes under a minute" else "takes about ${duration(it)}" },
            difficulty,
        ).joinToString(" · ")
    }
}

/**
 * Forecasts by really compressing short samples at the fastest effort. What the other
 * efforts would do follows from how they compare with it, see [Tuning].
 */
object Predictor {
    suspend fun predict(context: Context, item: Item, spec: Spec, sampleUs: Long = 1_000_000): Forecast = withContext(Dispatchers.Default) {
        val source = Media.original(context, item.uri)
        val probe = Media.probe(context, source)
        val wholeUs = probe.durationMs * 1000
        val fps = probe.fps.takeIf { it > 0 } ?: 30f
        val (w, h) = spec.outputSize(probe.width, probe.height)
        val sound = soundBytes(context, source, probe)
        val frames = (fps * probe.durationMs / 1000).toLong()
        if (!spec.software) {
            // The video chip is told exactly how much data to use.
            val size = Rules.expectedSize(probe.durationMs, Rules.scaled(spec.hardwareBitrate, w, h, fps)) + sound
            return@withContext Forecast(size * 95 / 100..size * 105 / 100, null, null, item.size)
        }
        val length = minOf(sampleUs, wholeUs)
        // Long videos change more along the way. With 3 samples a 12-minute film was 56 % off.
        val samples = Rules.sampleCount(probe.durationMs)
        val starts = (0 until samples).map { ((wholeUs - length) * (it + 0.5) / samples).toLong().coerceAtLeast(0) }.distinct()
        // Not in the cache folder: Android empties that when space runs low, also in the middle of work.
        val sample = File(Encoder.outputDir(context), "sample-${item.id}-${System.nanoTime()}")
        // Left behind if Android closed the app during an earlier forecast.
        sample.parentFile?.listFiles { f -> f.name.startsWith("sample-") && f.lastModified() < System.currentTimeMillis() - 3_600_000 }
            ?.forEach { it.delete() }
        val quick = spec.copy(effort = "fast", crf = Tuning.crf("fast") + spec.crf - Tuning.crf(spec.effort))
        val total = Sizes()
        val each = mutableListOf<Double>()
        var sampled = 0L
        val began = SystemClock.elapsedRealtime()
        try {
            for (start in starts) {
                val frames = SoftwareEncoder.section(
                    context, source, sample, quick, fps.roundToInt().coerceIn(1, 120), start, start + length, probe.hlg,
                ) {}
                if (frames == 0) continue
                val (bytes, count) = total.others to total.keys
                sampled += frames
                total.add(sample)
                each += (total.others - bytes).toDouble() / (frames - (total.keys - count)).coerceAtLeast(1)
            }
        } finally {
            sample.delete()
        }
        if (sampled == 0L) throw Skip("Part of the video could not be read")
        val millis = SystemClock.elapsedRealtime() - began
        // A short sample starts with a complete picture, which is large. A whole video has one only
        // now and then, so the two kinds are counted apart.
        val sections = (wholeUs / Encoder.sectionUs + 1).coerceAtLeast(frames / 250)
        val average = total.others / (sampled - total.keys).coerceAtLeast(1)
        val picture = total.keyBytes / total.keys.coerceAtLeast(1) * sections + average * (frames - sections).coerceAtLeast(0)
        val middle = (picture * Tuning.sizeAgainstFast(spec.effort)).toLong() + sound
        Forecast(
            range = Rules.uncertainty(each).let { (middle * (1 - it)).toLong()..(middle * (1 + it)).toLong() },
            seconds = (millis / 1000f * frames / sampled.coerceAtLeast(1) * Tuning.timeAgainstFast(spec.effort)).toLong(),
            bitsPerPixel = picture * 8.0 / (w.toDouble() * h * frames.coerceAtLeast(1)),
            original = item.size,
        )
    }

    private fun soundBytes(context: Context, source: Uri, probe: Probe): Long {
        if (probe.audioTracks == 0) return 0
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, source, null)
            val format = extractor.selectFirst("audio/")
            val rate = format?.takeIf { it.containsKey(MediaFormat.KEY_BIT_RATE) }?.getInteger(MediaFormat.KEY_BIT_RATE) ?: 192_000
            rate / 8L * probe.durationMs / 1000
        } finally {
            extractor.release()
        }
    }

    /** Adds up the frames in packet files: complete pictures ("key") and the rest. */
    private class Sizes {
        var keyBytes = 0L
        var keys = 0L
        var others = 0L

        fun add(file: File) = RandomAccessFile(file, "r").use { input ->
            val header = input.readInt()
            input.seek(4L + header)
            while (input.filePointer < input.length()) {
                input.readLong()
                val key = input.readBoolean()
                val n = input.readInt()
                input.seek(input.filePointer + n)
                if (key) { keyBytes += n; keys++ } else others += n
            }
        }
    }
}

/** Measures how fast this phone runs x265, with a built-in moving test picture. */
object Benchmark {
    /** [step] receives the name of the step being measured. */
    suspend fun run(context: Context, secondsPerStep: Int = 25, step: (String) -> Unit) = withContext(Dispatchers.Default) {
        val settings = Settings(context)
        val width = 1920
        val height = 1080
        val y = ByteBuffer.allocateDirect(width * height)
        val u = ByteBuffer.allocateDirect(width * height / 4)
        val v = ByteBuffer.allocateDirect(width * height / 4)
        for (i in 0 until u.capacity()) {
            u.put(i, 128.toByte())
            v.put(i, 128.toByte())
        }
        val random = java.util.Random(1)
        // Camera pictures are detail that moves plus noise that is new in every frame. A picture
        // that only slides sideways is far too easy and made phones look three times faster.
        val detail = IntArray(width * 2) { 90 + random.nextInt(50) + (it / 40 % 2) * 30 }
        val grain = IntArray(1 shl 16) { (random.nextGaussian() * 4).toInt() }
        val line = ByteArray(width)
        for (effort in EFFORTS) {
            step(effort)
            val handle = X265.open(width, height, 30, effort, settings.crf, 0, 1, 1, 1)
            if (handle == 0L) continue
            try {
                val began = SystemClock.elapsedRealtime()
                var frames = 0
                while (frames < 120 && SystemClock.elapsedRealtime() - began < secondsPerStep * 1000L) {
                    coroutineContext.ensureActive()
                    for (row in 0 until height) {
                        val from = (row / 8 * 24 + frames * 7) % width
                        val at = random.nextInt(grain.size - width)
                        for (x in 0 until width) line[x] = (detail[from + x] + grain[at + x]).toByte()
                        y.position(row * width)
                        y.put(line)
                    }
                    X265.encode(handle, y, width, 1, u, width / 2, 1, v, width / 2, 1, 0, 0, width, height, frames.toLong())
                    frames++
                }
                while (X265.flush(handle) != null) Unit
                val seconds = (SystemClock.elapsedRealtime() - began) / 1000f
                if (seconds > 0) settings.setSpeed(effort, frames / seconds)
            } finally {
                X265.close(handle)
            }
        }
    }

    /** Seconds needed for [frames] 1080p frames, or null if this effort was never measured. */
    fun seconds(context: Context, effort: String, frames: Long): Long? =
        Settings(context).speed(effort).takeIf { it > 0 }?.let { (frames / it).toLong() }
}

/**
 * Learns the usual plug-in time without watching all day: Android wakes this once, at the first
 * time the phone is charging after 19:00, and it goes back to sleep until the next evening.
 */
class ChargeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val settings = Settings(applicationContext)
        val now = LocalTime.now()
        if (now.hour >= 19 || now.hour < 5) {
            settings.plugInHistory += now.toSecondOfDay()
            val history = settings.plugInHistory
            if (settings.learnHours && history.size >= 5) {
                settings.plugInTime = LocalTime.ofSecondOfDay(Rules.typicalTime(history).toLong())
                Scheduler.scheduleEvening(applicationContext)
            }
        }
        schedule(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    companion object {
        fun schedule(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
            val now = LocalDateTime.now()
            val delay = Duration.between(now, Rules.next(LocalTime.of(19, 0), now)).toMillis()
            // Already evening and nothing recorded yet today: look right away.
            val wait = if (policy == ExistingWorkPolicy.KEEP && (now.hour >= 19 || now.hour < 5)) 0 else delay
            WorkManager.getInstance(context).enqueueUniqueWork(
                "charging", policy,
                OneTimeWorkRequestBuilder<ChargeWorker>()
                    .setInitialDelay(wait, TimeUnit.MILLISECONDS)
                    .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
                    .build(),
            )
        }
    }
}
