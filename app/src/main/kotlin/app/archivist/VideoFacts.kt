package app.archivist

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** What a video file says about itself. Anything it does not say is left as it is. */
data class VideoInfo(val width: Int = 0, val height: Int = 0, val fps: Int = 0, val codec: String = "", val hdr: Boolean = false)

fun videoInfo(context: Context, uri: Uri): VideoInfo {
    var found = VideoInfo()
    runCatching {
        MediaMetadataRetriever().use {
            it.setDataSource(context, uri)
            fun read(key: Int) = it.extractMetadata(key)?.toLongOrNull() ?: 0
            val width = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            val height = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            // As it is watched: a phone held upright records lying down and says to turn it.
            val turned = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0L
            val frames = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            val ms = read(MediaMetadataRetriever.METADATA_KEY_DURATION)
            found = found.copy(
                width = if (turned) height else width, height = if (turned) width else height,
                fps = if (ms > 0) (frames * 1000f / ms).roundToInt() else 0,
            )
        }
    }
    runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val video = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                .first { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
            val transfer = if (video.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) video.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
            found = found.copy(
                codec = when (val mime = video.getString(MediaFormat.KEY_MIME)!!) {
                    MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
                    MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
                    MediaFormat.MIMETYPE_VIDEO_AV1 -> "AV1"
                    MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> "Dolby Vision"
                    else -> mime.removePrefix("video/").uppercase()
                },
                hdr = transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084,
            )
        } finally {
            extractor.release()
        }
    }
    return found
}

/** Megabits each second, with a decimal only while it says something. */
fun rate(bytes: Long, ms: Long): String {
    if (bytes <= 0 || ms <= 0) return "–"
    val mbit = bytes * 8.0 / ms / 1000
    return if (mbit >= 10) "${mbit.roundToInt()} Mbit/s" else "%.1f Mbit/s".format(mbit)
}

/**
 * The original and the smaller one side by side in numbers, the one on screen picked out.
 * [compressed] is one file, or the finished parts of one still being made, covering [coveredMs].
 * [compressedSize] is null while it is not finished.
 */
@Composable
fun VideoFacts(
    original: Uri, compressed: List<File>, coveredMs: Long, originalSize: Long, compressedSize: Long?,
    showingOriginal: Boolean, durationMs: Long = coveredMs,
) {
    val context = LocalContext.current.applicationContext
    val first = compressed.firstOrNull()
    val read by produceState<Pair<VideoInfo, VideoInfo>?>(null, original, first) {
        value = withContext(Dispatchers.IO) { videoInfo(context, original) to (first?.let { videoInfo(context, Uri.fromFile(it)) } ?: VideoInfo()) }
    }
    val (a, b) = read ?: (VideoInfo() to VideoInfo())
    fun picture(f: VideoInfo) = if (f.width > 0) "${f.width} × ${f.height}" else "–"
    fun frames(f: VideoInfo) = if (f.fps > 0) "${f.fps} fps" else "–"
    fun format(f: VideoInfo) = if (f.codec.isEmpty()) "–" else f.codec + if (f.hdr) " HDR" else ""
    val made = compressedSize ?: compressed.sumOf { it.length() }
    val rows = listOfNotNull(
        Triple("Resolution", picture(a), picture(b)),
        Triple("Frame rate", frames(a), frames(b)),
        Triple("Data rate", rate(originalSize, durationMs), rate(made, coveredMs)),
        Triple("Format", format(a), format(b)),
        Triple("Size", size(originalSize), compressedSize?.let { size(it) } ?: "Not finished"),
    )
    val on = MaterialTheme.colorScheme.onSurface
    val off = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        @Composable
        fun line(label: String, left: String, right: String, style: androidx.compose.ui.text.TextStyle) {
            Row(Modifier.fillMaxWidth()) {
                Text(label, Modifier.weight(1f), color = off, style = style)
                listOf(left to showingOriginal, right to !showingOriginal).forEach { (value, shown) ->
                    Text(
                        value, Modifier.weight(1f), color = if (shown) on else off, style = style,
                        fontWeight = if (shown) FontWeight.SemiBold else FontWeight.Normal, textAlign = TextAlign.End, maxLines = 1,
                    )
                }
            }
        }
        line("", "Original", "Compressed", MaterialTheme.typography.labelMedium)
        rows.forEach { (label, left, right) -> line(label, left, right, MaterialTheme.typography.bodySmall) }
    }
}
