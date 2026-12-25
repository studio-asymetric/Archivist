package app.archivist

import android.content.Context
import android.net.Uri
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap

/**
 * What the coming night should get done. [own] waits in the queue already, [fits] of those should be
 * finished by [until], and [later] are the older videos that fill the rest of the night.
 */
class NightPlan(
    val own: List<Item>, val fits: Int, val later: List<Item>,
    /** Work and room in seconds. [work] is null while this phone's speed is not known. */
    val work: Long?, val room: Long, val until: LocalTime,
    /** Seconds for each waiting video, by id, and for each of [later], as far as known. */
    val times: Map<Long, Long>, val laterTimes: List<Long>,
) {
    val tonight get() = own.take(fits) + later

    companion object {
        /** The phone is left alone a while after plugging in, and may have to cool down in between. */
        private const val USABLE = 0.85

        /** About what the video chip does on a recent phone, in 1080p frames a second, on the careful side. */
        private const val CHIP_SPEED = 60f

        /** Older videos named while nothing is known about speed. */
        private const val FEW = 5

        private val hdr = ConcurrentHashMap<Uri, Boolean>()

        /** Opens video files, so not for the main thread. */
        fun of(context: Context): NightPlan {
            val settings = Settings(context)
            val store = Store.get(context)
            val waiting = store.get(Status.ENCODING, Status.PLANNED)
            // "Compress now" goes first. What of it is left when the night starts takes from the night.
            val times = waiting.mapNotNull { item -> seconds(context, item)?.let { item.id to it } }.toMap()
            val before = waiting.filter { it.urgent }.sumOf { times[it.id] ?: 0 }
            val room = (Rules.nightSeconds(LocalDateTime.now(), settings.plugInTime, settings.wakeTime, before) * USABLE).toLong()
            val own = waiting.filter { !it.urgent }
            val unchecked = store.get(Status.REVIEW)
            val found = Media.upcoming(context, (Media.ENOUGH_WAITING - unchecked.size - own.size).coerceAtLeast(0))
            if (own.any { it.id !in times } || own.isEmpty() && found.firstOrNull()?.let { seconds(context, it) } == null) {
                return NightPlan(own, own.size, found.take(FEW), null, room, settings.wakeTime, times, emptyList())
            }
            val ownTimes = own.map { times.getValue(it.id) }
            val fits = Rules.fitting(ownTimes, room)
            val later = mutableListOf<Item>()
            val laterTimes = mutableListOf<Long>()
            var work = ownTimes.sum()
            // The night stops when the copies nobody has checked take too much room; a copy is about half.
            var bytes = unchecked.sumOf { it.outputSize } + own.sumOf { it.size / 2 }
            for (item in found) {
                val time = seconds(context, item) ?: break
                bytes += item.size / 2
                val first = own.isEmpty() && later.isEmpty()
                if (!first && (work + time > room || bytes > Rules.UNCHECKED_LIMIT)) break
                work += time
                later += item
                laterTimes += time
            }
            return NightPlan(own, fits, later, work, room, settings.wakeTime, times, laterTimes)
        }

        /** Working time for what is left of one video, or null if this phone's speed is not known. */
        private fun seconds(context: Context, item: Item): Long? {
            val spec = NightWorker.specFor(context, item)
            val (w, h) = spec.outputSize(item.width, item.height)
            val left = Encoder.parts(context, item)?.let { 1 - it.files.size.toDouble() / it.total }?.coerceIn(0.0, 1.0) ?: 1.0
            val fps = if (item.fps > 0) item.fps else 30f
            val frames = (item.durationMs / 1000.0 * fps * (w.toDouble() * h / (1920 * 1080)) * left).toLong()
            if (!spec.software) return (frames / CHIP_SPEED).toLong()
            val isHdr = hdr.getOrPut(item.uri) {
                runCatching { Media.probe(context, Media.original(context, item.uri)).tenBit }.getOrDefault(false)
            }
            return Benchmark.seconds(context, spec.effort, frames, isHdr)
        }
    }
}
