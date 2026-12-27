package app.archivist

import android.graphics.Color
import android.graphics.Bitmap
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.content.Intent
import android.content.IntentFilter
import android.text.format.Formatter
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

class Skip(message: String) : Exception(message)

/** Finished sections of one video: the files in order, how many there will be, and each one's length. */
class Parts(val files: List<java.io.File>, val total: Int, val lengthMs: Long) {
    val share get() = files.size.toFloat() / total
}

/** Compresses one video in sections, joins them and checks the result. */
object Encoder {
    const val NO_SPACE = "Not enough free space"
    const val TRY_AGAIN = "Something went wrong, it will be tried once more"

    /** Tests shorten this. */
    var sectionUs = 10_000_000L

    /** When the work last got further, by the clock since the phone started. */
    @Volatile var beat = 0L
        private set

    fun moved() {
        beat = SystemClock.elapsedRealtime()
    }

    /** Set while an update is being installed: what is made is saved at once and nothing new is begun. */
    @Volatile var hold = false

    /** True while frames are being made that are not saved yet. */
    @Volatile var busy = false

    /** All the time spent waiting on [hold], which is not working time. */
    private var heldMs = 0L

    private suspend fun waitWhileHeld() {
        val from = SystemClock.elapsedRealtime()
        while (hold) {
            moved()
            delay(250)
        }
        heldMs += SystemClock.elapsedRealtime() - from
    }

    /** True while waiting for the phone to cool. */
    @Volatile var hot = false

    fun outputDir(context: Context) = File(context.filesDir, "compressed").apply { mkdirs() }

    private fun workDir(context: Context, item: Item, spec: Spec) =
        File(outputDir(context), "${item.id}-${spec.encode().replace(';', '_')}-${item.modified}")

    /** Waits while the phone is too hot, judged by Android and by the battery's temperature. */
    suspend fun coolDown(context: Context) {
        val power = context.getSystemService(PowerManager::class.java)
        try {
            while (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE || batteryTemperature(context) >= 420) {
                hot = true
                delay(30_000)
                moved()
            }
        } finally {
            hot = false
        }
    }

    private fun batteryTemperature(context: Context) =
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0

    internal fun hardwareBitrate(spec: Spec, probe: Probe): Int {
        val (w, h) = spec.outputSize(probe.width, probe.height)
        return Rules.scaled(spec.hardwareBitrate, w, h, probe.fps)
    }

    /** True if finished sections from an earlier turn are waiting. */
    fun started(context: Context, item: Item, spec: Spec) = workDir(context, item, spec).exists()

    private fun dirs(context: Context, item: Item) =
        outputDir(context).listFiles { f -> f.isDirectory && f.name.startsWith("${item.id}-") }.orEmpty()

    /** The finished sections of a video that is part way through, or null if none have been started. */
    fun parts(context: Context, item: Item): Parts? {
        val dir = dirs(context, item).maxByOrNull { it.lastModified() } ?: return null
        val length = runCatching { File(dir, "length").readText().toLong() }.getOrNull()?.takeIf { it > 0 } ?: return null
        val total = ((item.durationMs * 1000 + length - 1) / length).toInt().coerceAtLeast(1)
        val files = generateSequence(0) { it + 1 }.map { File(dir, "section-%05d".format(it)) }.takeWhile { it.exists() }.toList()
        return Parts(files, total, length / 1000)
    }

    /** Throws away what was made of a video that is no longer wanted. */
    fun drop(context: Context, item: Item) = dirs(context, item).forEach { it.deleteRecursively() }

    fun checkSpace(context: Context, item: Item) {
        val needed = item.size + 500_000_000
        if (context.filesDir.usableSpace < needed) {
            throw Skip("$NO_SPACE: ${Formatter.formatShortFileSize(context, needed)} needed")
        }
    }

    /**
     * Returns the finished, checked file. Throws [Skip] when the video should be left alone.
     * If cancelled, finished sections stay and the next call carries on from them.
     */
    /** The software encoder's way to ordinary colours is made for HLG only; HDR10 stays HDR there. */
    fun adjusted(wanted: Spec, before: Probe) =
        if ((before.pq || before.hlg && before.eightBit) && wanted.software) wanted.copy(sdr = false) else wanted

    /** Whether compressing with [wanted] would turn this video's HDR into ordinary colours. */
    fun stripsHdr(wanted: Spec, before: Probe) = !before.hdr && (before.hlg || before.pq) && adjusted(wanted, before).sdr

    suspend fun compress(context: Context, item: Item, wanted: Spec, progress: (Float) -> Unit = {}): File {
        val source = Media.original(context, item.uri)
        val before = Media.probe(context, source)
        if (before.hdr) throw Skip("A kind of Dolby Vision that cannot be kept, so it is left as it is")
        val spec = adjusted(wanted, before)
        if (before.fps > 100 && !spec.anyway) throw Skip("Slow motion, left as it is")
        if (before.audioTracks > 1 && !spec.anyway) throw Skip("Has several sound tracks, which would be lost")
        Joiner.unsupportedSound(context, source)?.let { throw Skip("Its kind of sound ($it) cannot be kept") }
        if (!spec.software && !spec.anyway &&
            !Rules.savesEnough(item.size, Rules.expectedSize(item.durationMs, hardwareBitrate(spec, before)))
        ) {
            throw Skip("Would not get meaningfully smaller")
        }
        checkSpace(context, item)

        val dir = workDir(context, item, spec)
        // Sections made with other settings, or from an older version of the file, are useless.
        outputDir(context).listFiles { f -> f.isDirectory && f.name.startsWith("${item.id}-") && f != dir }
            ?.forEach { it.deleteRecursively() }
        dir.mkdirs()

        val done = File(outputDir(context), "${item.id}.mp4")
        val partial = File(dir, "joined.mp4")
        val wholeUs = before.durationMs * 1000
        val length = File(dir, "length").let { file ->
            // Kept for as long as the video takes, so finished sections still fit after an interruption.
            file.takeIf { it.exists() }?.readText()?.toLongOrNull()
                ?: sectionUs.takeIf { dir.list().orEmpty().any { name -> name.startsWith("section-") } }
                ?: Rules.sectionUs(sectionUs, if (spec.software) Settings(context).speed(spec.effort) else 0f, before, spec)
                    .also { file.writeText("$it") }
        }
        val count = ((wholeUs + length - 1) / length).toInt().coerceAtLeast(1)
        val (width, height) = spec.outputSize(before.width, before.height)

        val sections = (0 until count).map { File(dir, "section-%05d".format(it)) }
        for ((i, section) in sections.withIndex()) {
            progress(i.toFloat() / count)
            if (section.exists()) continue
            waitWhileHeld()
            coolDown(context)
            val start = i * length
            val end = if (i == count - 1) Long.MAX_VALUE else start + length
            val temporary = File(dir, section.name + ".tmp")
            if (spec.software) {
                val began = SystemClock.elapsedRealtime()
                val heldBefore = heldMs
                val fps = before.fps.roundToInt().coerceIn(1, 120).takeIf { before.fps > 0 } ?: 30
                val frames = inPieces(section, start, end) { piece, from, pause ->
                    if (from > start) Report.add(context, "Part ${i + 1} of $count carries on at ${from / 1000} ms")
                    progress((from.toFloat() / wholeUs).coerceIn(0f, 1f))
                    SoftwareEncoder.section(context, source, piece, spec, fps, from, end, before, pause) {
                        progress((it.toFloat() / wholeUs).coerceIn(0f, 1f))
                        coolDown(context)
                    }
                }
                if (frames == 0 && !temporary.exists()) {
                    // The length can reach a sliver past the last picture, which leaves the last
                    // section with nothing in it. The finished video's length is still checked.
                    if (i > 0 && i == count - 1 && wholeUs - start < 1_000_000) continue
                    throw Skip("Part of the video could not be read")
                }
                if (frames > 0) measured(context, spec, width, height, frames, SystemClock.elapsedRealtime() - began - (heldMs - heldBefore))
            } else {
                val until = minOf(end, wholeUs)
                busy = true
                try {
                    HardwareEncoder.section(context, source, temporary, spec, hardwareBitrate(spec, before), start, until, wholeUs) {
                        progress(((start + it * (until - start)) / wholeUs).coerceIn(0f, 1f))
                    }
                } finally {
                    busy = false
                }
            }
            moved()
            if (!temporary.renameTo(section)) throw Skip("Could not save the result")
            // Only now: until the section stands, they are all there is.
            pieces(section).forEach { it.delete() }
            Report.add(context, "Part ${i + 1} of $count done")
        }
        progress(1f)
        try {
            Joiner.join(context, source, sections.filter { it.exists() }, partial, ordinary = before.tenBit && spec.sdr)
            moved()
            check(context, partial, before, spec, item)
            moved()
            Joiner.lost(context, source, Uri.fromFile(partial))?.let { throw Skip("Its $it could not be kept, so it is left as it is") }
            // Ordinary colours made from HDR look different by design, so there is nothing to compare.
            suspectMark(partial).delete()
            if (!spec.sdr && runCatching { damaged(context, source, partial, before.durationMs) }.getOrDefault(false)) suspectMark(partial).createNewFile()
            if (Settings(context).tagCompressed) Marker.add(partial)
            if (!partial.renameTo(done)) throw Skip("Could not save the result")
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
        dir.deleteRecursively()
        return done
    }

    /** Android may stop the work every 10 minutes, on its slowest cores. What was made by then has to count. */
    var pieceMs = 150_000L

    /** When this turn has to be over, by the clock since the phone started, and what ends it. */
    @Volatile var turnEnds = Long.MAX_VALUE
    @Volatile var turnOver: () -> Unit = {}

    private fun pieces(section: File) = section.parentFile!!.listFiles { f -> f.name.startsWith("piece-${section.name}-") && !f.name.endsWith(".tmp") }
        .orEmpty().sortedBy { it.name.substringAfterLast('-').toLong() }

    /**
     * Makes one section in pieces of a few minutes' work, each kept as soon as it is done, and puts
     * them together under the section's temporary name. A piece's name says where the next one starts.
     * Returns the frames made in this call.
     */
    internal suspend fun inPieces(section: File, start: Long, end: Long, make: suspend (File, Long, (Long, Int) -> Boolean) -> Int): Int {
        val dir = section.parentFile!!
        val prefix = "piece-${section.name}-"
        val whole = File(dir, section.name + ".tmp")
        // Left behind half written, it must not pass for a finished one.
        whole.delete()
        var from = pieces(section).lastOrNull()?.name?.removePrefix(prefix)?.toLong() ?: start
        var frames = 0
        // The most frames in one piece, once a turn was too short for more.
        val limit = File(dir, "piece-limit")
        val most = runCatching { limit.readText().toInt() }.getOrDefault(Int.MAX_VALUE)
        while (from < end) {
            waitWhileHeld()
            val piece = File(dir, "$prefix$from.tmp")
            val began = SystemClock.elapsedRealtime()
            var stopped = -1L
            var fed = 0
            var firstOut = 0L
            val short = turnEnds != Long.MAX_VALUE
            var saving = false
            busy = true
            val made = try { make(piece, from) { time, held ->
                fed++
                val now = SystemClock.elapsedRealtime()
                // The encoder looks dozens of frames ahead. With a slow effort those alone take minutes.
                if (fed > held && firstOut == 0L) firstOut = now
                val left = Rules.flushMs(now - began, if (firstOut == 0L) 0 else now - firstOut, fed, held)
                saving = hold
                val stop = saving || now - began + left >= pieceMs || now + left >= turnEnds - 60_000 || short && fed >= most
                if (stop) stopped = time
                // Should Android end the turn before this piece is done, the next one tries half of it.
                // Written down now, because an app that Android freezes gets no chance to later.
                // A stop to save says nothing about how long a turn can be.
                if (short && !saving && (stop || now - began >= pieceMs)) limit.writeText("${(fed / 2).coerceAtLeast(5)}")
                stop
            } } catch (e: Throwable) {
                busy = false
                throw e
            }
            if (short) if (most == Int.MAX_VALUE) limit.delete() else limit.writeText("$most")
            frames += made
            // Nothing after the last frame of the piece before.
            if (made == 0) {
                busy = false
                piece.delete()
                break
            }
            from = if (stopped < 0) end else stopped + 1
            val kept = piece.renameTo(File(dir, "$prefix$from"))
            busy = false
            if (!kept) throw Skip("Could not save the result")
            // Another one like it would not be done in time.
            val now = SystemClock.elapsedRealtime()
            if (from < end && now + (now - began) >= turnEnds) {
                turnOver()
                currentCoroutineContext().ensureActive()
            }
        }
        val pieces = pieces(section)
        if (pieces.isEmpty()) return 0
        if (pieces.size == 1) pieces.single().renameTo(whole) else joinPieces(pieces, whole)
        return frames
    }

    /** Real work corrects the benchmark's guess, including how the phone slows when hot. */
    private fun measured(context: Context, spec: Spec, width: Int, height: Int, frames: Int, millis: Long) {
        if (millis < 1000) return
        val fps = (frames * 1000f / millis) * (width * height / (1920f * 1080f))
        val settings = Settings(context)
        val old = settings.speed(spec.effort)
        settings.setSpeed(spec.effort, if (old == 0f) fps else old * 0.8f + fps * 0.2f)
    }

    /** Never offer a file that is damaged, shorter, silent, resized or not clearly smaller. */
    private fun check(context: Context, file: File, before: Probe, spec: Spec, item: Item) {
        val after = Media.probe(context, Uri.fromFile(file))
        if (abs(after.durationMs - before.durationMs) > 1000) {
            Log.w("Archivist", "Length ${before.durationMs} became ${after.durationMs}: $after")
            throw Skip("The result had a different length")
        }
        if (before.audioTracks > 0 && after.audioTracks == 0) throw Skip("The result lost its sound")
        if (!spec.sdr && (before.hlg && !after.hlg || before.pq && !after.pq)) throw Skip("The result would have lost HDR")
        val (w, h) = spec.outputSize(before.width, before.height)
        if (abs(minOf(after.width, after.height) - minOf(w, h)) > 2 || abs(maxOf(after.width, after.height) - maxOf(w, h)) > 2) {
            throw Skip("This phone cannot compress this picture size")
        }
        // Gone ahead with knowingly: any gain will do, but never a larger file.
        if (if (spec.anyway) file.length() >= item.size else !Rules.savesEnough(item.size, file.length())) {
            val size = { bytes: Long -> Formatter.formatShortFileSize(context, bytes) }
            throw Skip(
                (if (spec.anyway) "Result was not smaller" else "Result was not at least 20 % smaller") +
                    ": ${size(item.size)} would only become ${size(file.length())}",
            )
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            val nearEnd = (after.durationMs - 500).coerceAtLeast(0) * 1000
            if (retriever.getFrameAtTime(nearEnd) == null) throw Skip("The result does not play to the end")
        } finally {
            retriever.release()
        }
    }

    /** Set beside a result in which some moment does not look like the original. */
    fun suspectMark(output: File) = File(output.path + ".suspect")

    /**
     * Looks at moments all through both videos, about one in five seconds and at most 24, and says
     * whether any of them shows something else. A moment the phone cannot read on either side says
     * nothing.
     */
    fun damaged(context: Context, source: Uri, result: File, durationMs: Long): Boolean {
        fun open(set: (MediaMetadataRetriever) -> Unit) = MediaMetadataRetriever().also(set)
        val original = open { it.setDataSource(context, source) }
        val compressed = open { it.setDataSource(result.path) }
        fun grey(from: MediaMetadataRetriever, us: Long): IntArray? {
            val frame = from.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, SIDE, SIDE) ?: return null
            val small = Bitmap.createScaledBitmap(frame, SIDE, SIDE, true)
            val pixels = IntArray(SIDE * SIDE)
            small.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
            return IntArray(pixels.size) { i -> pixels[i].let { (Color.red(it) * 3 + Color.green(it) * 6 + Color.blue(it)) / 10 } }
        }
        try {
            val count = (durationMs / 5000).toInt().coerceIn(3, 24)
            return (0 until count).any { i ->
                moved()
                val us = durationMs * 1000 * (2 * i + 1) / (2 * count)
                val a = grey(original, us) ?: return@any false
                val b = grey(compressed, us) ?: return@any false
                Rules.looksDifferent(a, b, SIDE)
            }
        } finally {
            original.release()
            compressed.release()
        }
    }

    private const val SIDE = 32
}
