package app.archivist

import android.content.Context
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

class Skip(message: String) : Exception(message)

/** Compresses one video with the phone's hardware encoder, through Google's Media3. */
object Encoder {
    /** HEVC. Tests change it because the virtual phone cannot encode HEVC above 512 pixels. */
    var videoMime = MimeTypes.VIDEO_H265

    fun outputDir(context: Context) = File(context.filesDir, "compressed").apply { mkdirs() }

    /** Returns the finished, checked file. Throws [Skip] when the video should be left alone. */
    suspend fun compress(context: Context, item: Item, quality: Quality): File {
        val source = Media.original(context, item.uri)
        val before = Media.probe(context, source)
        if (before.hdr) throw Skip("HDR video, left as it is so the colours are not damaged")
        if (before.fps > 100) throw Skip("Slow motion, left as it is")
        if (before.audioTracks > 1) throw Skip("Has several sound tracks, which would be lost")

        val bitrate = Rules.scaled(quality.bitrateAt1080p60, before.width, before.height, before.fps)
        if (!Rules.savesEnough(item.size, Rules.expectedSize(item.durationMs, bitrate))) {
            throw Skip("Would not get meaningfully smaller")
        }
        if (context.filesDir.usableSpace < item.size + 500_000_000) {
            throw Skip("Not enough free space")
        }

        val partial = File(outputDir(context), "${item.id}.partial.mp4")
        val done = File(outputDir(context), "${item.id}.mp4")
        partial.delete()
        try {
            transcode(context, source, partial, bitrate)
            check(context, partial, before, item)
            if (!partial.renameTo(done)) throw Skip("Could not save the result")
            return done
        } finally {
            partial.delete()
        }
    }

    private suspend fun transcode(context: Context, source: Uri, target: File, bitrate: Int) =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val encoders = DefaultEncoderFactory.Builder(context)
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder()
                            .setBitrate(bitrate)
                            .setBitrateMode(EncoderCapabilities.BITRATE_MODE_VBR)
                            .build(),
                    )
                    .setEnableFallback(true)
                    .build()
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(videoMime)
                    .setEncoderFactory(encoders)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            continuation.resume(Unit)
                        }

                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            continuation.resumeWithException(exportException)
                        }
                    })
                    .build()
                transformer.start(MediaItem.fromUri(source), target.path)
                continuation.invokeOnCancellation { Handler(Looper.getMainLooper()).post { transformer.cancel() } }
            }
        }

    /** Never offer a file that is damaged, shorter, silent, resized or not clearly smaller. */
    private fun check(context: Context, file: File, before: Probe, item: Item) {
        val after = Media.probe(context, Uri.fromFile(file))
        if (abs(after.durationMs - before.durationMs) > 1000) throw Skip("The result had a different length")
        if (before.audioTracks > 0 && after.audioTracks == 0) throw Skip("The result lost its sound")
        if (minOf(after.width, after.height) != minOf(before.width, before.height) ||
            maxOf(after.width, after.height) != maxOf(before.width, before.height)
        ) {
            throw Skip("This phone cannot compress this picture size")
        }
        if (!Rules.savesEnough(item.size, file.length())) throw Skip("Result was not at least 20 % smaller")
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            val nearEnd = (after.durationMs - 500).coerceAtLeast(0) * 1000
            if (retriever.getFrameAtTime(nearEnd) == null) throw Skip("The result does not play to the end")
        } finally {
            retriever.release()
        }
    }
}
