package app.archivist

import android.os.SystemClock
import android.content.Context
import android.graphics.ImageFormat
import android.os.Build
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.container.Mp4LocationData
import androidx.media3.container.Mp4OrientationData
import androidx.media3.container.Mp4TimestampData
import androidx.media3.effect.LanczosResample
import androidx.media3.effect.Presentation
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/*
 * A video is compressed in short sections. Each finished section is a small "packet file" of
 * encoded frames; an interrupted job keeps them and carries on. At the end the sections are
 * joined with the untouched sound into one MP4.
 */

private fun rotationOf(context: Context, uri: Uri): Int {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(context, uri)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    } finally {
        retriever.release()
    }
}

/** Puts pieces of one section together. They were made with the same settings, so they share a header. */
internal fun joinPieces(pieces: List<File>, target: File) = target.outputStream().buffered().use { out ->
    pieces.forEachIndexed { i, piece ->
        DataInputStream(piece.inputStream().buffered()).use { input ->
            val header = ByteArray(input.readInt()).also { input.readFully(it) }
            if (i == 0) DataOutputStream(out).apply { writeInt(header.size); write(header); flush() }
            input.copyTo(out)
        }
    }
}

/** Saved next to the sections, so it is still known after an interruption. */
private fun note(section: File, width: Int, height: Int, rotation: Int) =
    File(section.parentFile, "format").writeText("$width $height $rotation")

private class Packets(file: File, csd: ByteArray) : AutoCloseable {
    private val out = DataOutputStream(file.outputStream().buffered()).apply { writeInt(csd.size); write(csd) }

    fun add(timeUs: Long, key: Boolean, data: ByteArray, length: Int = data.size) {
        out.writeLong(timeUs); out.writeBoolean(key); out.writeInt(length); out.write(data, 0, length)
    }

    override fun close() = out.close()
}

fun MediaExtractor.selectFirst(prefix: String): MediaFormat? {
    for (i in 0 until trackCount) {
        val format = getTrackFormat(i)
        if (format.getString(MediaFormat.KEY_MIME)!!.startsWith(prefix)) {
            selectTrack(i)
            return format
        }
    }
    return null
}

private fun MediaFormat.int(key: String, fallback: Int) = if (containsKey(key)) getInteger(key) else fallback

/** x265 on the processor. Decodes [startUs, endUs) and writes the encoded frames to [target]. */
object SoftwareEncoder {
    private const val SILENCE_MS = 30_000L

    /**
     * Returns the number of frames encoded. [frame] is called after each with its time, to show
     * progress and wait out heat. [probe] says when HDR comes in: it is kept in
     * 10 bits all the way through, unless [spec] asks for ordinary colours. [pause] is asked after
     * each frame, with its time and how many frames the encoder still holds back, whether to end
     * here and leave the rest for another call.
     */
    suspend fun section(
        context: Context, source: Uri, target: File, spec: Spec, fps: Int,
        startUs: Long, endUs: Long, probe: Probe? = null, pause: ((Long, Int) -> Boolean)? = null, frame: suspend (Long) -> Unit,
    ): Int {
        val hlg = probe?.hlg == true
        val tenBit = probe?.tenBit == true
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var handle = 0L
        var packets: Packets? = null
        try {
            extractor.setDataSource(context, source, null)
            val input = extractor.selectFirst("video/") ?: throw Skip("No picture in this file")
            if (tenBit && Build.VERSION.SDK_INT < 33) throw Skip("HDR needs Android 13 or newer with the software encoder")
            input.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                if (tenBit) CodecCapabilities.COLOR_FormatYUVP010 else CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            // Dolby Vision's picture is ordinary H.265 underneath, which every decoder for it reads.
            if (input.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION) {
                input.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
                input.removeKey(MediaFormat.KEY_PROFILE)
                input.removeKey(MediaFormat.KEY_LEVEL)
            }
            // The rotation is kept as a note in the file, so the decoder must not turn the picture itself.
            input.setInteger(MediaFormat.KEY_ROTATION, 0)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val codec = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME)!!)
            decoder = codec
            codec.configure(input, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var fed = false
            var frames = 0
            var out = 0
            // A decoder can fall silent without ever saying why. Waiting for it would block the queue.
            var heard = SystemClock.elapsedRealtime()
            fun drain(data: ByteArray?) {
                if (data != null) {
                    packets!!.add(X265.pts(handle), X265.key(handle), data)
                    out++
                }
            }
            while (true) {
                coroutineContext.ensureActive()
                if (!fed) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        // Frames can be stored out of order, so read a little past the end.
                        if (n < 0 || extractor.sampleTime > endUs.coerceAtMost(Long.MAX_VALUE - 2_000_000) + 1_000_000) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            fed = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o < 0) {
                    if (SystemClock.elapsedRealtime() - heard > SILENCE_MS) throw Skip("This phone could not read the picture of this video")
                    continue
                }
                val time = info.presentationTimeUs
                if (info.size > 0 && time >= startUs && time < endUs) {
                    val image = codec.getOutputImage(o) ?: throw Skip("This phone's video decoder cannot be read")
                    if (tenBit && image.format != ImageFormat.YCBCR_P010) throw Skip("This phone's video decoder cannot keep HDR")
                    val crop = image.cropRect
                    if (handle == 0L) {
                        val out = codec.outputFormat
                        val (w, h) = spec.outputSize(crop.width() / 2 * 2, crop.height() / 2 * 2)
                        val full = if (out.int(MediaFormat.KEY_COLOR_RANGE, 2) == MediaFormat.COLOR_RANGE_FULL) 1 else 0
                        // Android's names for colour standards, translated to the numbers inside video files.
                        val (primaries, matrix) = when (out.int(MediaFormat.KEY_COLOR_STANDARD, 1)) {
                            MediaFormat.COLOR_STANDARD_BT601_PAL -> 5 to 5
                            MediaFormat.COLOR_STANDARD_BT601_NTSC -> 6 to 6
                            MediaFormat.COLOR_STANDARD_BT2020 -> 9 to 9
                            else -> 1 to 1
                        }
                        // Transfer 18 is HLG, 16 is HDR10, 1 is ordinary video.
                        handle = if (probe?.pq == true) {
                            val info = out.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)
                                ?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
                            val (display, light) = Rules.hdr10(info ?: probe.hdrInfo) ?: ("" to "")
                            X265.open(w, h, fps, spec.effort, spec.crf, full, 9, 16, 9, depth = 10, display = display, light = light)
                        } else if (hlg) {
                            // HDR tags on an 8-bit picture are kept as they are.
                            if (!tenBit) X265.open(w, h, fps, spec.effort, spec.crf, full, 9, 18, 9)
                            else if (spec.sdr) X265.open(w, h, fps, spec.effort, spec.crf, full, 1, 1, 1, tone = 1)
                            else X265.open(w, h, fps, spec.effort, spec.crf, full, 9, 18, 9, depth = 10)
                        } else {
                            X265.open(w, h, fps, spec.effort, spec.crf, full, primaries, 1, matrix)
                        }
                        if (handle == 0L) throw Skip("The software encoder could not start")
                        packets = Packets(target, X265.headers(handle))
                        note(target, w, h, rotationOf(context, source))
                    }
                    val (y, u, v) = image.planes
                    drain(
                        X265.encode(
                            handle, y.buffer, y.rowStride, y.pixelStride, u.buffer, u.rowStride, u.pixelStride,
                            v.buffer, v.rowStride, v.pixelStride, crop.left, crop.top,
                            crop.width() / 2 * 2, crop.height() / 2 * 2, time,
                        ),
                    )
                    frames++
                    frame(time)
                    if (pause?.invoke(time, frames - out) == true) {
                        codec.releaseOutputBuffer(o, false)
                        break
                    }
                }
                // After [frame], which may have waited for the phone to cool down.
                heard = SystemClock.elapsedRealtime()
                Encoder.moved()
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || time - 500_000 >= endUs) break
            }
            if (handle != 0L) {
                while (true) {
                    // The slow efforts still have minutes of work here.
                    coroutineContext.ensureActive()
                    drain(X265.flush(handle) ?: break)
                    Encoder.moved()
                }
            }
            return frames
        } finally {
            packets?.close()
            if (handle != 0L) X265.close(handle)
            decoder?.release()
            extractor.release()
        }
    }
}

/** The phone's video chip, through Google's Media3. */
object HardwareEncoder {
    /** HEVC. Tests change it because the virtual phone cannot encode HEVC above 512 pixels. */
    var videoMime = MimeTypes.VIDEO_H265

    suspend fun section(
        context: Context, source: Uri, target: File, spec: Spec, bitrate: Int, startUs: Long, endUs: Long, wholeUs: Long,
        progress: (Float) -> Unit = {},
    ) {
        val temporary = File(target.path + ".mp4")
        try {
            transcode(context, source, temporary, spec, bitrate, startUs, if (endUs >= wholeUs) null else endUs, progress)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(temporary.path)
                val format = extractor.selectFirst("video/") ?: throw Skip("The phone's encoder produced nothing")
                val csd = mutableListOf<Byte>()
                for (key in listOf("csd-0", "csd-1")) {
                    format.getByteBuffer(key)?.let { b -> while (b.hasRemaining()) csd.add(b.get()) }
                }
                // Media3 may store a portrait video lying down with a different turn than the original's.
                note(target, format.int(MediaFormat.KEY_WIDTH, 0), format.int(MediaFormat.KEY_HEIGHT, 0), rotationOf(context, Uri.fromFile(temporary)))
                val buffer = ByteBuffer.allocateDirect(format.int(MediaFormat.KEY_MAX_INPUT_SIZE, 8 shl 20))
                var bytes = ByteArray(1 shl 20)
                Packets(target, csd.toByteArray()).use { packets ->
                    while (true) {
                        val n = extractor.readSampleData(buffer, 0)
                        if (n < 0) break
                        if (bytes.size < n) bytes = ByteArray(n)
                        buffer.position(0)
                        buffer.get(bytes, 0, n)
                        buffer.clear()
                        val key = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        packets.add(startUs + extractor.sampleTime, key, bytes, n)
                        extractor.advance()
                    }
                }
            } finally {
                extractor.release()
            }
        } finally {
            temporary.delete()
        }
    }

    private suspend fun transcode(
        context: Context, source: Uri, target: File, spec: Spec, bitrate: Int, startUs: Long, endUs: Long?,
        progress: (Float) -> Unit,
    ) = withContext(Dispatchers.Main) {
        // Crisper than the plain resize, which then has nothing left to do. HDR stays with the plain
        // one until this has been seen working with HDR on a real phone.
        val sharper = withContext(Dispatchers.IO) {
            val probe = Media.probe(context, source)
            val (w, h) = spec.outputSize(probe.width, probe.height)
            if (w == probe.width && h == probe.height || probe.tenBit || probe.hlg || probe.pq || probe.hdr) null
            else LanczosResample.scaleToFitWithFlexibleOrientation(maxOf(w, h), minOf(w, h))
        }
        var running: Transformer? = null
        val poll = launch {
            val holder = ProgressHolder()
            var last = -1
            while (true) {
                delay(500)
                if (running?.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    if (holder.progress != last) Encoder.moved()
                    last = holder.progress
                    progress(holder.progress / 100f)
                }
            }
        }
        try {
        suspendCancellableCoroutine { continuation ->
            val encoders = DefaultEncoderFactory.Builder(context)
                // Constant bitrate: in the usual variable mode Android raises low targets to its own quality
                // floor (on the Pixel 9 about 15 Mbit/s for 1080p, whatever was asked for).
                .setRequestedVideoEncoderSettings(
                    VideoEncoderSettings.Builder()
                        .setBitrate(bitrate)
                        .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                        .build(),
                )
                .setEnableFallback(true)
                .build()
            val clipping = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startUs / 1000)
            if (endUs != null) clipping.setEndPositionMs(endUs / 1000)
            val item = MediaItem.Builder().setUri(source).setClippingConfiguration(clipping.build()).build()
            val effects = if (spec.shortSide > 0) {
                Effects(emptyList(), listOfNotNull(sharper, Presentation.createForShortSide(spec.shortSide)))
            } else {
                Effects.EMPTY
            }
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
            running = transformer
            val edited = EditedMediaItem.Builder(item).setRemoveAudio(true).setEffects(effects).build()
            val composition = Composition.Builder(EditedMediaItemSequence.Builder(edited).build())
            if (spec.sdr) composition.setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            transformer.start(composition.build(), target.path)
            continuation.invokeOnCancellation { Handler(Looper.getMainLooper()).post { transformer.cancel() } }
        }
        } finally {
            poll.cancel()
        }
    }
}

/** Joins the sections with the original sound, date, location and rotation. */
object Joiner {
    /** Asked before the work starts: hours are not spent on a video whose sound cannot be copied. */
    fun unsupportedSound(context: Context, source: Uri): String? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, source, null)
            extractor.selectFirst("audio/")?.getString(MediaFormat.KEY_MIME)
                ?.takeIf { it !in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES }
                ?.let { if (it == MediaFormat.MIMETYPE_AUDIO_MPEG) "MP3" else it.removePrefix("audio/") }
        } finally {
            extractor.release()
        }
    }

    /** Latitude and longitude, however the file notes them. */
    private fun place(context: Context, video: Uri): Pair<Float, Float>? {
        val text = runCatching {
            MediaMetadataRetriever().use {
                it.setDataSource(context, video)
                it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)
            }
        }.getOrNull()
        val numbers = text?.let { Regex("[+-][0-9.]+").findAll(it).map { n -> n.value.toFloat() }.toList() }
        // Android does not read the place when it is noted the 3GPP way.
        return if (numbers != null && numbers.size >= 2) numbers[0] to numbers[1] else Tags.place(context, video)
    }

    /** What the original says that [result] no longer does, or null. */
    fun lost(context: Context, source: Uri, result: Uri): String? {
        if (place(context, source) != null && place(context, result) == null) return "location"
        val kept = Tags.read(context, result).map { it.key }.toSet()
        if (Tags.read(context, source).any { it.key !in kept }) return "camera details"
        val before = soundStartUs(context, source) ?: return null
        val after = soundStartUs(context, result) ?: return "sound"
        return "sound timing".takeIf { kotlin.math.abs(after - before) > 10_000 }
    }

    private fun soundStartUs(context: Context, video: Uri): Long? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, video, null)
            extractor.selectFirst("audio/")?.let { extractor.sampleTime }
        } finally {
            extractor.release()
        }
    }

    fun join(context: Context, source: Uri, sections: List<File>, target: File, ordinary: Boolean = false) {
        val retriever = MediaMetadataRetriever()
        val extractor = MediaExtractor()
        val output = FileOutputStream(target)
        try {
            retriever.setDataSource(context, source)
            extractor.setDataSource(context, source, null)
            // Without this the writer leaves about 400 KB of empty room at the start of every file.
            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(output)).setAttemptStreamableOutputEnabled(false).build()
            fun tag(key: Int) = retriever.extractMetadata(key)

            val (width, height, rotation) = File(sections.first().parentFile, "format").readText().split(' ').map { it.toInt() }
            muxer.addMetadataEntry(Mp4OrientationData(rotation))
            place(context, source)?.let { muxer.addMetadataEntry(Mp4LocationData(it.first, it.second)) }
            tag(MediaMetadataRetriever.METADATA_KEY_DATE)?.let { text ->
                val parser = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                runCatching { parser.parse(text) }.getOrNull()?.let {
                    val since1904 = it.time / 1000 + 2_082_844_800L
                    muxer.addMetadataEntry(Mp4TimestampData(since1904, since1904))
                }
            }

            // The camera's own tags: maker, model, capture frame rate.
            Tags.read(context, Media.original(context, source)).forEach(muxer::addMetadataEntry)

            var videoTrack = -1
            val colour = if (ordinary) SDR else colourOf(extractor)
            for (section in sections) videoTrack = append(muxer, section, videoTrack, width, height, colour)

            val audio = extractor.selectFirst("audio/")
            if (audio != null) {
                val track = muxer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(audio))
                val buffer = ByteBuffer.allocateDirect(audio.int(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 20))
                while (true) {
                    buffer.clear()
                    val n = extractor.readSampleData(buffer, 0)
                    if (n < 0) break
                    buffer.position(0)
                    buffer.limit(n)
                    muxer.writeSampleData(track, buffer, BufferInfo(extractor.sampleTime, n, C.BUFFER_FLAG_KEY_FRAME))
                    Encoder.moved()
                    extractor.advance()
                }
            }
            muxer.close()
        } finally {
            output.close()
            extractor.release()
            retriever.release()
        }
    }

    /**
     * One finished section as a file a player can open: picture only, starting at zero. The
     * sections themselves are bare frames. Copying them takes no time worth mentioning.
     */
    fun playable(context: Context, source: Uri, section: File, target: File, ordinary: Boolean) {
        val extractor = MediaExtractor()
        val partial = File(target.path + ".tmp")
        try {
            extractor.setDataSource(context, source, null)
            val (width, height, rotation) = File(section.parentFile, "format").readText().split(' ').map { it.toInt() }
            FileOutputStream(partial).use { output ->
                val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(output)).setAttemptStreamableOutputEnabled(false).build()
                muxer.addMetadataEntry(Mp4OrientationData(rotation))
                append(muxer, section, -1, width, height, if (ordinary) SDR else colourOf(extractor), fromZero = true)
                muxer.close()
            }
            partial.renameTo(target)
        } finally {
            extractor.release()
        }
    }

    private val SDR get() = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT709).setColorRange(C.COLOR_RANGE_LIMITED)
        .setColorTransfer(C.COLOR_TRANSFER_SDR).build()

    /** Writes the frames of [section], adding the track first if [track] is -1, and returns it. */
    private fun append(
        muxer: Mp4Muxer, section: File, track: Int, width: Int, height: Int, colour: ColorInfo, fromZero: Boolean = false,
    ): Int = DataInputStream(section.inputStream().buffered()).use { input ->
        val csd = ByteArray(input.readInt()).also(input::readFully)
        val videoTrack = if (track >= 0) track else muxer.addTrack(
            Format.Builder()
                .setSampleMimeType(if (isHevc(csd)) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
                .setWidth(width).setHeight(height)
                .setColorInfo(colour)
                .setInitializationData(if (isHevc(csd)) listOf(csd) else splitH264(csd))
                .build(),
        )
        var base = -1L
        while (true) {
            val time = try { input.readLong() } catch (_: java.io.EOFException) { break }
            val key = input.readBoolean()
            val data = ByteArray(input.readInt()).also(input::readFully)
            if (base < 0) base = if (fromZero) time else 0
            Encoder.moved()
            muxer.writeSampleData(videoTrack, ByteBuffer.wrap(data), BufferInfo((time - base).coerceAtLeast(0), data.size, if (key) C.BUFFER_FLAG_KEY_FRAME else 0))
        }
        videoTrack
    }

    private fun colourOf(source: MediaExtractor): ColorInfo {
        var standard = MediaFormat.COLOR_STANDARD_BT709
        var range = MediaFormat.COLOR_RANGE_LIMITED
        var transfer = 0
        var info: ByteArray? = null
        for (i in 0 until source.trackCount) {
            val f = source.getTrackFormat(i)
            if (!f.getString(MediaFormat.KEY_MIME)!!.startsWith("video/")) continue
            standard = f.int(MediaFormat.KEY_COLOR_STANDARD, standard)
            range = f.int(MediaFormat.KEY_COLOR_RANGE, range)
            transfer = f.int(MediaFormat.KEY_COLOR_TRANSFER, transfer)
            f.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.let { b -> info = ByteArray(b.remaining()).also { b.duplicate().get(it) } }
        }
        val space = when (standard) {
            MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> C.COLOR_SPACE_BT601
            MediaFormat.COLOR_STANDARD_BT2020 -> C.COLOR_SPACE_BT2020
            else -> C.COLOR_SPACE_BT709
        }
        return ColorInfo.Builder().setColorSpace(space)
            .setColorRange(if (range == MediaFormat.COLOR_RANGE_FULL) C.COLOR_RANGE_FULL else C.COLOR_RANGE_LIMITED)
            .setColorTransfer(
                when (transfer) {
                    MediaFormat.COLOR_TRANSFER_HLG -> C.COLOR_TRANSFER_HLG
                    MediaFormat.COLOR_TRANSFER_ST2084 -> C.COLOR_TRANSFER_ST2084
                    else -> C.COLOR_TRANSFER_SDR
                },
            )
            .setHdrStaticInfo(info)
            .build()
    }

    /** The writer wants H.264's two parameter sets apart: cut before the second start code. */
    private fun splitH264(csd: ByteArray): List<ByteArray> {
        val second = (3 until csd.size - 3).firstOrNull {
            csd[it] == 0.toByte() && csd[it + 1] == 0.toByte() && csd[it + 2] == 0.toByte() && csd[it + 3] == 1.toByte()
        } ?: return listOf(csd)
        return listOf(csd.copyOfRange(0, second), csd.copyOfRange(second, csd.size))
    }

    /** HEVC parameter sets start with NAL type 32; H.264 ones with type 7. */
    private fun isHevc(csd: ByteArray): Boolean {
        val start = csd.indexOfFirst { it == 1.toByte() } + 1
        return start in 1 until csd.size && (csd[start].toInt() shr 1 and 0x3F) == 32
    }
}
