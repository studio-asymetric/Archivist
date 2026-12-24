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

/** What the file itself says, beyond what the gallery knows. */
data class Probe(val fps: Float, val audioTracks: Int, val hdr: Boolean, val durationMs: Long, val width: Int, val height: Int)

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
        if (canReadLocation(context)) MediaStore.setRequireOriginal(uri) else uri

    fun folders(context: Context): List<String> {
        val found = sortedSetOf<String>()
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null,
        )?.use { c -> while (c.moveToNext()) c.getString(0)?.let(found::add) }
        return found.filter { it != ORIGINALS_FOLDER }
    }

    /** Looks for new videos above the threshold and adds them to the plan. */
    fun scan(context: Context, since: Long = Settings(context).since) {
        val settings = Settings(context)
        val store = Store.get(context)
        if (!canRead(context) || settings.folders.isEmpty()) return

        val columns = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.VOLUME_NAME,
        )
        val marks = settings.folders.joinToString(",") { "?" }
        // MP4 and MOV only: writing an MP4 into an .mkv or .webm name would confuse other apps.
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, columns,
            "${MediaStore.MediaColumns.RELATIVE_PATH} IN ($marks) AND ${MediaStore.MediaColumns.DATE_ADDED} >= ? " +
                "AND ${MediaStore.MediaColumns.MIME_TYPE} IN ('video/mp4','video/quicktime')",
            (settings.folders + since.toString()).toTypedArray(), null,
        )?.use { c ->
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(c.getString(8)), c.getLong(0))
                val size = c.getLong(3)
                val duration = c.getLong(4)
                val width = c.getInt(5)
                val height = c.getInt(6)
                // Cheap check first: below the 30 fps threshold nothing qualifies, so do not open the file.
                if (!Rules.isAboveThreshold(size, duration, width, height, 15f, settings.threshold)) continue
                val fps = runCatching { probe(context, original(context, uri)).fps }.getOrDefault(30f)
                if (!Rules.isAboveThreshold(size, duration, width, height, fps, settings.threshold)) continue
                store.addIfNew(
                    Item(
                        uri = uri, name = c.getString(1), size = size, modified = c.getLong(7),
                        durationMs = duration, width = width, height = height, fps = fps,
                    ),
                )
            }
        }
    }

    fun probe(context: Context, uri: Uri): Probe {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var fps = 0f
            var audio = 0
            var hdr = false
            var duration = 0L
            var width = 0
            var height = 0
            var videoTrack = -1
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) audio++
                if (mime.startsWith("video/") && videoTrack < 0) {
                    videoTrack = i
                    width = f.getInteger(MediaFormat.KEY_WIDTH)
                    height = f.getInteger(MediaFormat.KEY_HEIGHT)
                    if (f.containsKey(MediaFormat.KEY_DURATION)) duration = f.getLong(MediaFormat.KEY_DURATION) / 1000
                    if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                            .getOrElse { f.getFloat(MediaFormat.KEY_FRAME_RATE) }
                    }
                    val transfer = if (f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) f.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
                    hdr = mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION ||
                        transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG
                }
            }
            return Probe(fps, audio, hdr, duration, width, height)
        } finally {
            extractor.release()
        }
    }

    /** Current size and modification time, or null if the video is gone. */
    fun stat(context: Context, uri: Uri): Pair<Long, Long>? = context.contentResolver.query(
        uri, arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED), null, null, null,
    )?.use { if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null }
}
