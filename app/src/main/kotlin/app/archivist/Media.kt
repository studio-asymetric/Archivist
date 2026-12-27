package app.archivist

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore

const val ORIGINALS_FOLDER = "Movies/Archivist Originals/"

/** Where kept originals lie now. */
const val KEPT_FOLDER = "Download/Archivist Originals/"

/** A video as the gallery knows it. */
data class Video(
    val uri: Uri, val name: String, val folder: String, val size: Long, val durationMs: Long,
    val width: Int, val height: Int, val created: Long, val modified: Long, val supported: Boolean, val hdr: Boolean = false,
) {
    val bitrate = Rules.bitrate(size, durationMs)
}

/** What the file itself says, beyond what the gallery knows. */
data class Probe(
    val fps: Float, val audioTracks: Int, val hdr: Boolean, val durationMs: Long, val width: Int, val height: Int, val hlg: Boolean = false, val codec: String = "",
    /** HDR10, and the measurements of the screen it was graded on, when the file says. */
    val pq: Boolean = false, val hdrInfo: ByteArray? = null,
    /** HDR tags on an 8-bit picture, see [Rules.eightBit]. */
    val eightBit: Boolean = false,
) {
    /** HDR that is kept, in 10 bits all the way through. */
    val tenBit get() = (hlg || pq) && !eightBit
}

/** Videos a test run found would hardly shrink. Remembered in the app: their files are not touched. */
object Small {
    private fun prefs(context: Context) = context.getSharedPreferences("small", Context.MODE_PRIVATE)

    /** A video changed since then is another video. */
    fun key(uri: Uri, size: Long, modified: Long) = "$uri|$size|$modified"

    fun all(context: Context): Set<String> = prefs(context).all.keys.toSet()

    fun has(context: Context, key: String) = prefs(context).contains(key)

    fun set(context: Context, key: String, small: Boolean) =
        prefs(context).edit().apply { if (small) putBoolean(key, true) else remove(key) }.apply()

    private fun refused(context: Context) = context.getSharedPreferences("unnoted", Context.MODE_PRIVATE)

    /** A file the note cannot go into safely is not offered again. */
    fun never(context: Context, key: String) = refused(context).edit().putBoolean(key, true).apply()

    fun cannot(context: Context, key: String) = refused(context).contains(key)
}

object Media {
    fun permissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        add(Manifest.permission.ACCESS_MEDIA_LOCATION)
    }.toTypedArray()

    private fun granted(context: Context, p: String) =
        context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun canRead(context: Context) = granted(
        context,
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE,
    )

    /** Without this Android hides the location from us, and a replacement would erase it. */
    fun canReadLocation(context: Context) = granted(context, Manifest.permission.ACCESS_MEDIA_LOCATION)

    /** The address that returns the untouched file, location included. */
    fun original(context: Context, uri: Uri): Uri =
        // Only videos have their location hidden; a kept original is read as it is.
        if ("video" in uri.pathSegments && canReadLocation(context)) MediaStore.setRequireOriginal(uri) else uri

    /** Older videos stop being added while this many results wait to be checked. */
    const val ENOUGH_WAITING = 20

    /** Looks for new videos above the threshold and adds them to the plan. */
    fun scan(context: Context, since: Long = Settings(context).let { if (it.onlyNew) it.since else 0 }) {
        add(context, since, Long.MAX_VALUE, Int.MAX_VALUE)
    }

    /**
     * Adds the newest not yet seen video from before Archivist was set up, if that is wanted.
     * False when there is nothing to add.
     */
    fun older(context: Context, before: Long = Settings(context).since): Boolean =
        olderWanted(context) && add(context, 0, before, 1) > 0

    /** The videos [older] would take next, newest first, without putting them in the queue. */
    fun upcoming(context: Context, limit: Int, before: Long = Settings(context).since): List<Item> =
        if (!olderWanted(context)) emptyList() else buildList { find(context, 0, before, limit) { add(it) } }

    /** Puts one of the [upcoming] videos in tonight's queue by hand. */
    fun promote(context: Context, item: Item) {
        Store.get(context).addIfNew(item.copy(position = System.currentTimeMillis()))
        Scheduler.startNight(context)
    }

    private fun olderWanted(context: Context): Boolean {
        val settings = Settings(context)
        if (!settings.onlyNew || !settings.olderWhenQuiet) return false
        // Pause means pause: nothing else takes the paused videos' place.
        if (Scheduler.paused(context)) return false
        // Unchecked results take up space, so the pile is not allowed to grow without end.
        return Store.get(context).get(Status.REVIEW).size < ENOUGH_WAITING
    }

    /** Adds up to [limit] videos added to the phone from [since] until [before], newest first. */
    private fun add(context: Context, since: Long, before: Long, limit: Int): Int {
        val store = Store.get(context)
        // What is found by itself goes behind everything the user put in the queue.
        val position = FOUND + System.currentTimeMillis()
        return find(context, since, before, limit) { store.addIfNew(it.copy(position = position)) }
    }

    /** Seconds. Without a recording date, the older of "added" and "changed" is closest to the truth. */
    private fun created(takenMs: Long, added: Long, changed: Long) = if (takenMs > 0) takenMs / 1000 else minOf(added, changed)

    private const val FOUND = 1L shl 50

    /** Hands [take] up to [limit] videos worth compressing that the queue does not know yet. */
    private fun find(context: Context, since: Long, before: Long, limit: Int, take: (Item) -> Unit): Int {
        val settings = Settings(context)
        val store = Store.get(context)
        var added = 0
        if (!canRead(context) || settings.folders.isEmpty()) return added

        val columns = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED,
        )
        val watched = settings.folders
        val candidates = mutableListOf<Pair<Long, Item>>()
        // MP4 and MOV only: writing an MP4 into an .mkv or .webm name would confuse other apps.
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, columns,
            "${MediaStore.MediaColumns.DATE_ADDED} >= ? AND ${MediaStore.MediaColumns.DATE_ADDED} < ? " +
                "AND ${MediaStore.MediaColumns.MIME_TYPE} IN ('video/mp4','video/quicktime')",
            arrayOf(since.toString(), before.toString()), null,
        )?.use { c ->
            while (c.moveToNext()) {
                val folder = c.getString(2).orEmpty()
                if (folder == ORIGINALS_FOLDER || !Rules.isWatched(folder, watched)) continue
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(c.getString(8)), c.getLong(0))
                val size = c.getLong(3)
                val duration = c.getLong(4)
                val width = c.getInt(5)
                val height = c.getInt(6)
                // Cheap check first: below the 30 fps threshold nothing qualifies, so do not open the file.
                if (!Rules.isAboveThreshold(size, duration, width, height, 15f, settings.threshold)) continue
                candidates += created(c.getLong(9), c.getLong(10), c.getLong(7)) to Item(
                    uri = uri, name = c.getString(1), size = size, modified = c.getLong(7),
                    durationMs = duration, width = width, height = height, fps = 0f,
                )
            }
        }
        // By when they were filmed, as under Videos. A new phone "adds" every old video on one day.
        for ((_, item) in candidates.sortedByDescending { it.first }) {
            if (added >= limit) break
            if (store.byUri(item.uri) != null || Small.has(context, Small.key(item.uri, item.size, item.modified))) continue
            // One made by Archivist before a new install is left as it is.
            if (Marker.has(context, original(context, item.uri))) continue
            val fps = runCatching { probe(context, original(context, item.uri)).fps }.getOrDefault(30f)
            if (!Rules.isAboveThreshold(item.size, item.durationMs, item.width, item.height, fps, settings.threshold)) continue
            take(item.copy(fps = fps))
            added++
        }
        return added
    }

    /** The list as last read, so that a page can show it at once while reading it again. */
    @Volatile var last: List<Video>? = null
        private set

    /** Every video on the phone, for the library. */
    fun library(context: Context): List<Video> = read(context).also { last = it }

    private fun read(context: Context): List<Video> {
        if (!canRead(context)) return emptyList()
        val columns = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.Video.VideoColumns.COLOR_TRANSFER,
        )
        return context.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, columns, null, null, null)
            ?.use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val folder = c.getString(2).orEmpty()
                        if (folder == ORIGINALS_FOLDER) continue
                        add(
                            Video(
                                uri = ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(c.getString(9)), c.getLong(0)),
                                name = c.getString(1), folder = folder, size = c.getLong(3), durationMs = c.getLong(4),
                                width = c.getInt(5), height = c.getInt(6),
                                created = created(c.getLong(11), c.getLong(7), c.getLong(8)),
                                modified = c.getLong(8),
                                supported = c.getString(10) == "video/mp4" || c.getString(10) == "video/quicktime",
                                hdr = c.getInt(12) == MediaFormat.COLOR_TRANSFER_HLG || c.getInt(12) == MediaFormat.COLOR_TRANSFER_ST2084,
                            ),
                        )
                    }
                }
            }.orEmpty()
    }

    /** Puts hand-picked videos into the queue, also ones skipped or refused before. */
    fun enqueue(context: Context, videos: List<Video>, urgent: Boolean, spec: Spec? = null) {
        val store = Store.get(context)
        for (video in videos.filter { it.supported }) {
            val old = store.byUri(video.uri)
            // Waiting for review, being replaced or already compressed: leave it.
            if (old != null && old.status in listOf(Status.REVIEW, Status.REPLACING, Status.DONE, Status.ENCODING)) continue
            val fps = runCatching { probe(context, original(context, video.uri)).fps }.getOrDefault(30f)
            val item = Item(
                id = old?.id ?: 0, uri = video.uri, name = video.name, size = video.size, modified = video.modified,
                durationMs = video.durationMs, width = video.width, height = video.height, fps = fps, urgent = urgent,
                position = System.currentTimeMillis(), spec = spec?.encode(),
            )
            if (old == null) store.addIfNew(item) else store.save(item)
        }
        if (urgent) Scheduler.compressNow(context) else Scheduler.startNight(context)
    }

    fun probe(context: Context, uri: Uri): Probe {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var fps = 0f
            var audio = 0
            var hdr = false
            var hlg = false
            var pq = false
            var eightBit = false
            var info: ByteArray? = null
            var duration = 0L
            var width = 0
            var height = 0
            var videoTrack = -1
            var codec = ""
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) audio++
                if (mime.startsWith("video/") && videoTrack < 0) {
                    videoTrack = i
                    codec = mime.removePrefix("video/")
                    width = f.getInteger(MediaFormat.KEY_WIDTH)
                    height = f.getInteger(MediaFormat.KEY_HEIGHT)
                    if (f.containsKey(MediaFormat.KEY_DURATION)) duration = f.getLong(MediaFormat.KEY_DURATION) / 1000
                    if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                            .getOrElse { f.getFloat(MediaFormat.KEY_FRAME_RATE) }
                    }
                    val transfer = if (f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) f.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
                    val profile = if (f.containsKey(MediaFormat.KEY_PROFILE)) f.getInteger(MediaFormat.KEY_PROFILE) else 0
                    val range = Rules.range(mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION, profile, transfer)
                    hdr = range == Range.UNKEEPABLE
                    hlg = range == Range.HLG
                    pq = range == Range.HDR10
                    eightBit = Rules.eightBit(codec, profile)
                    info = f.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
                }
            }
            return Probe(fps, audio, hdr, duration, width, height, hlg, codec, pq, info, eightBit)
        } finally {
            extractor.release()
        }
    }

    /** Current size and modification time, or null if the video is gone. */
    fun stat(context: Context, uri: Uri): Pair<Long, Long>? = context.contentResolver.query(
        uri, arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED), null, null, null,
    )?.use { if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null }
}
