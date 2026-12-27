package app.archivist

import android.media.MediaExtractor
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.container.MdtaMetadataEntry
import android.database.Cursor
import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.os.Build
import org.junit.Assume.assumeFalse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.sin
import kotlin.random.Random

private const val FOLDER = "Movies/ArchivistTest/"

/** Runs the whole night on a generated video: find, compress, replace, restore. */
@RunWith(AndroidJUnit4::class)
class PipelineTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(*Media.permissions())

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = Store.get(context)
    private lateinit var video: Uri

    @Before fun setUp() {
        clean()
        HardwareEncoder.videoMime = "video/avc"
        Settings(context).softwareAtNight = false
        Settings(context).folders = setOf(FOLDER)
        Settings(context).keepOriginalDays = 7
        Settings(context).tagCompressed = true
        Settings(context).tagSmall = true
        video = publish(makeVideo(File(context.cacheDir, "sample.mp4")))
    }

    @After fun clean() {
        // Also what a run that was cut off left behind.
        Encoder.outputDir(context).deleteRecursively()
        Settings(context).queuePaused = false
        Settings(context).held = emptySet()
        store.get(*Status.entries.toTypedArray()).forEach { item ->
            item.backup?.let { Replacer.drop(context, it) }
            store.delete(item)
        }
        context.contentResolver.delete(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(FOLDER),
        )
    }

    @Test fun compress_replace_and_restore_keep_everything() = runBlocking {
        Media.scan(context, since = 0)
        val planned = store.get(Status.PLANNED).single()
        val originalHash = Replacer.hash(context, Media.original(context, video))
        val originalLocation = location(video)
        assertNotNull("sample has a location", originalLocation)

        val originalDate = tag(video, MediaMetadataRetriever.METADATA_KEY_DATE)
        Thread.sleep(2000) // so a freshly stamped date could not pass for the old one
        NightWorker.compressOne(context, store, planned)
        val review = store.get(Status.REVIEW).singleOrNull()
        assertNotNull("not offered: ${store.get(Status.SKIPPED).firstOrNull()?.note}", review)
        assertEquals("nothing replaced without a yes", originalHash, Replacer.hash(context, Media.original(context, video)))
        assertTrue(review!!.outputSize < review.size * 8 / 10)

        Replacer.replace(context, review)
        val done = store.get(Status.DONE).single()
        assertEquals(done.outputSize, Media.stat(context, video)!!.first)
        assertEquals("location kept", originalLocation, location(video))
        assertEquals("recording date kept", originalDate, tag(video, MediaMetadataRetriever.METADATA_KEY_DATE))
        assertEquals("kept original is exact", originalHash, Replacer.hash(context, Media.original(context, done.backup!!)))
        assertEquals("same name", "sample.mp4", name(video))
        assertKeptOutOfTheGallery(done.backup!!)

        Replacer.restore(context, done)
        assertEquals(originalHash, Replacer.hash(context, Media.original(context, video)))
    }

    /** What other apps know about a video has to be the same after the swap. */
    @Test fun other_apps_see_the_same_video() = runBlocking {
        context.contentResolver.update(video, ContentValues().apply { put(MediaStore.MediaColumns.IS_FAVORITE, 0) }, null, null)
        Media.scan(context, since = 0)
        NightWorker.compressOne(context, store, store.get(Status.PLANNED).single())
        val before = row(video)
        Replacer.replace(context, store.get(Status.REVIEW).single())
        val after = row(video)
        listOf(
            "_id", "_display_name", "relative_path", "date_added", "date_modified", "datetaken",
            "orientation", "width", "height", "is_favorite", "mime_type", "bucket_display_name",
        ).forEach { assertEquals(it, before[it], after[it]) }
    }

    /** In Download, where it outlives the app, and unknown to galleries as a video. */
    private fun assertKeptOutOfTheGallery(kept: Uri) {
        assertEquals(KEPT_FOLDER, row(kept)["relative_path"])
        assertTrue(row(kept)["_display_name"]!!.endsWith(".original"))
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(KEPT_FOLDER), null,
        )!!.use { assertEquals("not listed among videos", 0, it.count) }
    }

    @Test fun older_videos_come_one_at_a_time_and_only_when_wanted() {
        val later = System.currentTimeMillis() / 1000 + 3600
        store.get(*Status.entries.toTypedArray()).forEach(store::delete)
        Media.scan(context, since = later)
        assertTrue(store.get(Status.PLANNED).isEmpty())
        Settings(context).olderWhenQuiet = false
        assertFalse(Media.older(context, before = later))
        Settings(context).olderWhenQuiet = true
        assertTrue(Media.older(context, before = later))
        assertEquals(1, store.get(Status.PLANNED).size)
    }

    @Test fun a_paused_job_can_be_left_to_the_night() {
        Media.scan(context, since = 0)
        val item = store.get(Status.PLANNED).single()
        store.save(item.copy(urgent = true))
        Scheduler.pause(context)
        // The queue is paused, the video itself is only waiting.
        assertTrue(Scheduler.paused(context))
        assertEquals(Status.PLANNED, store.byId(item.id)!!.status)
        assertFalse(Media.older(context, before = Long.MAX_VALUE))
        Scheduler.finishTonight(context)
        val moved = store.byId(item.id)!!
        assertFalse(moved.urgent)
        assertEquals(Status.PLANNED, moved.status)
        assertTrue(moved.spec != null)
        assertTrue(Scheduler.paused(context))
        Scheduler.resume(context)
        assertFalse(Scheduler.paused(context))
        Scheduler.stopNight(context)
    }

    @Test fun a_video_paused_by_itself_stays_paused_when_the_queue_resumes() {
        Media.scan(context, since = 0)
        val item = store.get(Status.PLANNED).single()
        Scheduler.pauseOne(context, item.id)
        Scheduler.pause(context)
        Scheduler.resume(context)
        assertEquals(Status.PAUSED, store.byId(item.id)!!.status)
        Scheduler.resumeOne(context, item.id)
        assertEquals(Status.PLANNED, store.byId(item.id)!!.status)
        Scheduler.stopNight(context)
    }

    @Test fun a_pause_from_an_earlier_version_becomes_a_paused_queue() {
        Media.scan(context, since = 0)
        val item = store.get(Status.PLANNED).single()
        store.save(item.copy(status = Status.PAUSED))
        Settings(context).held = setOf(item.id.toString())
        assertTrue(Scheduler.paused(context))
        assertEquals(Status.PLANNED, store.byId(item.id)!!.status)
        Scheduler.resume(context)
        Scheduler.stopNight(context)
    }

    /** The report says nothing about which videos there are, and stays within the server's limits. */
    @Test fun the_report_holds_no_names_or_places() {
        Report.error(context, "Could not compress", java.io.FileNotFoundException("/storage/emulated/0/DCIM/holiday.mp4 (denied)"))
        val body = Report.body(context, note = "x".repeat(3_000), crash = "y".repeat(30_000))
        assertTrue(body.getString("log").contains("FileNotFoundException"))
        assertFalse(body.getString("log").contains("holiday"))
        assertEquals(2_000, body.getString("note").length)
        assertEquals(20_000, body.getString("crash").length)
        listOf("version", "android", "phone").forEach { assertTrue(it, body.getString(it).isNotEmpty()) }
        assertEquals(Sent.Done("ABC"), Report.answer(201) { "{\"id\":\"ABC\"}" })
        assertFalse((Report.answer(400) { "" } as Sent.Failed).retry)
        assertTrue((Report.answer(503) { "" } as Sent.Failed).retry)
    }

    private fun row(uri: Uri): Map<String, String?> = context.contentResolver.query(uri, null, null, null, null)!!.use { c ->
        c.moveToFirst()
        c.columnNames.indices.associate { c.getColumnName(it) to if (c.getType(it) == Cursor.FIELD_TYPE_BLOB) null else c.getString(it) }
    }

    /** Version 1 kept originals in the gallery; they move out of sight without losing a byte. */
    @Test fun an_original_kept_in_the_gallery_is_hidden() = runBlocking {
        Media.scan(context, since = 0)
        NightWorker.compressOne(context, store, store.get(Status.PLANNED).single())
        val originalHash = Replacer.hash(context, Media.original(context, video))
        val visible = publish(File(context.cacheDir, "sample.mp4"))
        store.save(store.get(Status.REVIEW).single().let { it.copy(status = Status.DONE, backup = visible, originalHash = Replacer.hash(context, Media.original(context, visible)), replacedAt = System.currentTimeMillis()) })

        Replacer.purge(context)

        val kept = store.get(Status.DONE).single().backup!!
        assertKeptOutOfTheGallery(kept)
        assertNull("the visible copy is gone", Media.stat(context, visible))
        assertEquals(originalHash, Replacer.hash(context, Media.original(context, video)))
    }

    @Test fun deleting_a_video_takes_its_kept_original_along() = runBlocking {
        Media.scan(context, since = 0)
        NightWorker.compressOne(context, store, store.get(Status.PLANNED).single())
        Replacer.replace(context, store.get(Status.REVIEW).single())
        val kept = store.get(Status.DONE).single().backup!!
        assertNotNull(Media.stat(context, kept))

        context.contentResolver.delete(video, null, null)
        Replacer.forget(context, listOf(video))

        assertNull("kept original gone", Media.stat(context, kept))
        assertTrue(store.get(*Status.entries.toTypedArray()).isEmpty())
    }

    @Test fun interrupted_replacement_is_repaired() = runBlocking {
        Media.scan(context, since = 0)
        NightWorker.compressOne(context, store, store.get(Status.PLANNED).single())
        val review = store.get(Status.REVIEW).single()
        val originalHash = Replacer.hash(context, Media.original(context, video))
        Replacer.replace(context, review)
        val done = store.get(Status.DONE).single()
        // Pretend the battery died halfway: a broken file and an unfinished journal entry.
        context.contentResolver.openOutputStream(video, "rwt")!!.use { it.write(ByteArray(100)) }
        store.save(done.copy(status = Status.REPLACING))

        Replacer.recover(context)

        assertEquals(originalHash, Replacer.hash(context, Media.original(context, video)))
        assertEquals(1, store.get(Status.REVIEW).size)
    }

    @Test fun a_restore_that_cannot_finish_never_costs_the_original() = runBlocking {
        val review = compressed(software())
        val video = review.uri
        val originalHash = review.let { Replacer.hash(context, Media.original(context, video)) }
        Replacer.replace(context, review)
        val done = store.get(Status.DONE).single()
        val replacedHash = Replacer.hash(context, Media.original(context, video))

        // No room: said so, and nothing touched.
        val refused = runCatching { Replacer.restore(context, done, room = -1_000_000_000L) }.exceptionOrNull()
        assertTrue(refused?.message.orEmpty().startsWith("Not enough free space"))
        assertEquals(replacedHash, Replacer.hash(context, Media.original(context, video)))
        assertEquals(Status.DONE, store.byId(done.id)!!.status)

        // Cut off halfway through the writing: the video is broken, the kept original stays.
        context.contentResolver.openOutputStream(video, "rwt")!!.use { it.write(ByteArray(1000)) }
        // As the version before this left it: still marked as replaced.
        Replacer.purge(context, Long.MAX_VALUE)
        assertEquals(originalHash, Replacer.hash(context, Media.original(context, done.backup!!)))
        // As it is noted now: the next start finishes the job.
        store.save(done.copy(status = Status.RESTORING))
        Replacer.purge(context, Long.MAX_VALUE)
        Replacer.recover(context)
        assertEquals(originalHash, Replacer.hash(context, Media.original(context, video)))
        assertEquals(Status.RESTORED, store.byId(done.id)!!.status)
    }

    @Test fun a_changed_original_is_never_overwritten() = runBlocking {
        Media.scan(context, since = 0)
        NightWorker.compressOne(context, store, store.get(Status.PLANNED).single())
        val review = store.get(Status.REVIEW).single()
        Replacer.replace(context, review.copy(size = review.size + 1))
        assertEquals(review.size, Media.stat(context, video)!!.first)
        assertEquals(1, store.get(Status.SKIPPED).size)
    }

    /** The real output format, at a size the virtual phone's HEVC encoder can handle. */
    @Test fun hevc_output_is_offered() = runBlocking {
        clean()
        HardwareEncoder.videoMime = "video/hevc"
        video = publish(makeVideo(File(context.cacheDir, "small.mp4"), 512, 288))
        Media.scan(context, since = 0)
        NightWorker.compressOne(context, store, store.get(Status.PLANNED).single())
        assertEquals(store.get(Status.SKIPPED).firstOrNull()?.note, 1, store.get(Status.REVIEW).size)
    }

    private fun software(width: Int = 512, height: Int = 288, shortSide: Int = 0): Item {
        clean()
        Settings(context).softwareAtNight = true
        Settings(context).effort = "fast"
        Settings(context).crf = 30f
        Settings(context).shortSide = shortSide
        video = publish(makeVideo(File(context.cacheDir, "soft.mp4"), width, height))
        Media.scan(context, since = 0)
        return store.get(Status.PLANNED).single()
    }

    private suspend fun compressed(item: Item): Item {
        NightWorker.compressOne(context, store, item)
        val review = store.get(Status.REVIEW).singleOrNull()
        assertNotNull("not offered: ${store.get(Status.SKIPPED).firstOrNull()?.note}", review)
        return review!!
    }

    @Test fun software_encoding_keeps_sound_date_and_place() = runBlocking {
        val item = software()
        val date = tag(video, MediaMetadataRetriever.METADATA_KEY_DATE)
        val place = location(video)
        Thread.sleep(1500)
        val review = compressed(item)
        val output = Uri.fromFile(File(review.output!!))
        val probe = Media.probe(context, output)
        assertEquals(1, probe.audioTracks)
        assertEquals(512, probe.width)
        assertTrue("length ${probe.durationMs}", probe.durationMs in 3700..4300)
        Replacer.replace(context, review)
        assertEquals(place, location(video))
        assertEquals(date, tag(video, MediaMetadataRetriever.METADATA_KEY_DATE))
    }

    /** The camera's maker, model and frame rate survive the compression. */
    @Test fun camera_tags_are_carried_over() = runBlocking {
        software()
        // Join once more, from a source that has tags, using the sections of a finished run.
        val tagged = File(context.cacheDir, "tagged.mp4")
        val entries = listOf(
            MdtaMetadataEntry("com.android.manufacturer", "Maker".toByteArray(), 1),
            MdtaMetadataEntry("com.android.capture.fps", byteArrayOf(0x42, 0x70, 0, 0), 23),
        )
        java.io.FileOutputStream(tagged).use { out ->
            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(out)).build()
            entries.forEach(muxer::addMetadataEntry)
            val extractor = MediaExtractor().apply { setDataSource(context, video, null); selectTrack(0) }
            val track = muxer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(extractor.getTrackFormat(0)))
            val buffer = java.nio.ByteBuffer.allocate(1 shl 20)
            while (true) {
                val n = extractor.readSampleData(buffer, 0)
                if (n < 0) break
                muxer.writeSampleData(track, buffer, BufferInfo(extractor.sampleTime, n, extractor.sampleFlags))
                extractor.advance()
            }
            muxer.close()
            extractor.release()
        }
        assertEquals(entries.map { it.key }.toSet(), Tags.read(context, Uri.fromFile(tagged)).map { it.key }.toSet())

        context.contentResolver.delete(video, null, null)
        store.get(*Status.entries.toTypedArray()).forEach(store::delete)
        video = publish(tagged)
        Media.scan(context, since = 0)
        val output = compressed(store.get(Status.PLANNED).single()).output!!
        val carried = Tags.read(context, Uri.fromFile(File(output))).associate { it.key to it.value.toList() }
        entries.forEach { assertEquals(it.key, it.value.toList(), carried[it.key]) }
    }

    /** HandBrake and iPhone videos converted on a computer keep the place in another box. */
    @Test fun a_place_noted_the_3gpp_way_is_kept() = runBlocking {
        software()
        val file = remux(File(context.cacheDir, "loci.mp4"), "video/", 0)
        addLoci(file, longitude = 17.11f, latitude = 48.15f)
        replaceSample(file)
        assertEquals(null, location(video))
        val output = compressed(store.get(Status.PLANNED).single()).output!!
        val place = checkNotNull(location(Uri.fromFile(File(output)))) { "no location in the result" }
        assertEquals(48.15, place[0], 0.001)
        assertEquals(17.11, place[1], 0.001)
        // And a result without it would not be offered.
        val bare = remux(File(context.cacheDir, "bare.mp4"), "video/", 0)
        assertEquals("location", Joiner.lost(context, Uri.fromFile(file), Uri.fromFile(bare)))
    }

    /** Sound that starts a moment before the picture stays that way, so it does not arrive late. */
    @Test fun sound_keeps_its_time_against_the_picture() = runBlocking {
        software()
        val file = remux(File(context.cacheDir, "lead.mp4"), "", -46_439)
        val before = firstSoundUs(Uri.fromFile(file))
        assertTrue("the sample starts its sound early: $before", before < -20_000)
        replaceSample(file)
        val output = compressed(store.get(Status.PLANNED).single()).output!!
        assertEquals(before.toDouble(), firstSoundUs(Uri.fromFile(File(output))).toDouble(), 2_000.0)
    }

    private fun replaceSample(file: File) {
        context.contentResolver.delete(video, null, null)
        store.get(*Status.entries.toTypedArray()).forEach(store::delete)
        video = publish(file)
        Media.scan(context, since = 0)
    }

    /** The sample's tracks of one [kind] written anew, its sound moved by [soundUs]. */
    private fun remux(target: File, kind: String, soundUs: Long): File {
        java.io.FileOutputStream(target).use { out ->
            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(out)).setAttemptStreamableOutputEnabled(false).build()
            val source = MediaExtractor().apply { setDataSource(context, video, null) }
            val tracks = (0 until source.trackCount).filter { source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(kind) }
            for (index in tracks) {
                val format = source.getTrackFormat(index)
                val sound = format.getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
                val track = muxer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(format))
                source.selectTrack(index)
                source.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val buffer = java.nio.ByteBuffer.allocate(1 shl 20)
                while (true) {
                    val n = source.readSampleData(buffer, 0)
                    if (n < 0) break
                    val time = source.sampleTime + if (sound) soundUs else 0
                    muxer.writeSampleData(track, buffer, BufferInfo(time, n, C.BUFFER_FLAG_KEY_FRAME.takeIf { sound } ?: source.sampleFlags))
                    source.advance()
                }
                source.unselectTrack(index)
            }
            muxer.close()
            source.release()
        }
        return target
    }

    /** Adds the box to the end of "moov", which these files have last, so nothing else moves. */
    private fun addLoci(file: File, longitude: Float, latitude: Float) {
        val data = file.readBytes()
        val all = java.nio.ByteBuffer.wrap(data)
        var moov = 0
        while (String(data, moov + 4, 4) != "moov") {
            val size = all.getInt(moov)
            moov += if (size == 1) all.getLong(moov + 8).toInt() else size
        }
        assertEquals("moov is last", data.size, moov + all.getInt(moov))
        fun box(type: String, body: ByteArray) = java.nio.ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
        val loci = java.nio.ByteBuffer.allocate(4 + 2 + 1 + 1 + 12 + 2)
            .putInt(0).putShort(0x15c7).put(0).put(0)
            .putInt((longitude * 65536).toInt()).putInt((latitude * 65536).toInt()).putInt(0)
            .put("earth".toByteArray(), 0, 0).put(0).put(0).array()
        val udta = box("udta", box("loci", loci))
        all.putInt(moov, all.getInt(moov) + udta.size)
        file.writeBytes(data + udta)
    }

    private fun firstSoundUs(uri: Uri): Long {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            extractor.selectTrack((0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") })
            return extractor.sampleTime
        } finally {
            extractor.release()
        }
    }

    @Test fun a_video_changed_later_keeps_its_original_until_accepted() = runBlocking {
        val review = compressed(software())
        Replacer.replace(context, review)
        // As a repair by something else would: the same video, not the same bytes.
        context.contentResolver.openOutputStream(review.uri, "wa")!!.use { it.write(byteArrayOf(0, 0, 0, 8, 102, 114, 101, 101)) }
        val later = System.currentTimeMillis() + 30L * 86_400_000
        Replacer.purge(context, later)
        assertTrue(store.get(Status.DONE).single().backup != null)
        val changed = Replacer.changed(context)
        assertEquals(1, changed.size)

        Replacer.accept(context, changed)

        assertTrue(Replacer.changed(context).isEmpty())
        Replacer.purge(context, later)
        assertEquals(null, store.get(Status.DONE).single().backup)
    }

    /** What is found by itself never gets ahead of what was put in the queue by hand. */
    @Test fun the_queue_keeps_hand_picked_videos_first() = runBlocking {
        Media.scan(context, since = 0)
        val found = store.get(Status.PLANNED).single()
        val byHand = found.copy(id = 0, uri = Uri.parse("content://media/external/video/media/1"), name = "by hand", position = System.currentTimeMillis() + 60_000)
        store.addIfNew(byHand)
        assertEquals(listOf("by hand", found.name), store.get(Status.PLANNED).map { it.name })
        store.delete(found)

        // Older videos are named ahead of time without joining the queue.
        Settings(context).olderWhenQuiet = true
        val later = Media.upcoming(context, 5, before = System.currentTimeMillis() / 1000 + 60)
        assertEquals(listOf(found.uri), later.map { it.uri })
        assertEquals(listOf("by hand"), store.get(Status.PLANNED).map { it.name })
    }

    @Test fun the_limits_for_automatic_and_by_hand_are_apart() {
        val settings = Settings(context)
        val before = settings.threshold
        context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().remove("browseThreshold").commit()
        try {
            settings.threshold = 6_000_000
            assertEquals(6_000_000, settings.browseThreshold)
            settings.threshold = 20_000_000
            assertEquals(6_000_000, settings.browseThreshold)
            settings.browseThreshold = 9_000_000
            assertEquals(20_000_000, settings.threshold)
        } finally {
            settings.threshold = before
        }
    }

    /** A phone's video can be a sliver longer than its pictures, which once threw away the whole night's work on it. */
    @Test fun a_last_section_with_no_picture_in_it_is_left_out() = runBlocking {
        val item = software()
        val before = Encoder.sectionUs
        try {
            // The last section begins a millisecond before the end, after the last frame.
            Encoder.sectionUs = Media.probe(context, video).durationMs * 1000 - 1000
            compressed(item)
        } finally {
            Encoder.sectionUs = before
        }
        Unit
    }

    /** Android may stop the work every 10 minutes. However slow the phone, what was made must count. */
    @Test fun a_section_is_made_in_pieces_that_survive_a_stop() = runBlocking {
        val probe = Media.probe(context, video)
        val spec = Settings(context).spec(true).copy(effort = "fast")
        val dir = File(context.filesDir, "pieces-test").apply { deleteRecursively(); mkdirs() }
        val end = 2_000_000L
        suspend fun make(section: File) = Encoder.inPieces(section, 0, end) { piece, from, pause ->
            SoftwareEncoder.section(context, video, piece, spec, 30, from, end, probe, pause) {}
        }
        fun times(file: File) = java.io.DataInputStream(file.inputStream().buffered()).use { input ->
            input.skipBytes(input.readInt())
            buildList {
                while (true) {
                    add(try { input.readLong() } catch (_: java.io.EOFException) { break })
                    input.readBoolean()
                    input.skipBytes(input.readInt())
                }
            }.sorted()
        }
        try {
            val whole = File(dir, "section-00000")
            make(whole)
            val expected = times(File(whole.path + ".tmp"))
            Encoder.pieceMs = 0
            val cut = File(dir, "section-00001")
            // Told to stop after the first piece, as when Android's 10 minutes are over.
            Encoder.turnEnds = 0
            val turn = launch(kotlinx.coroutines.Dispatchers.Default) {
                Encoder.turnOver = { coroutineContext[kotlinx.coroutines.Job]!!.cancel() }
                make(cut)
            }
            turn.join()
            assertTrue(turn.isCancelled)
            assertEquals(1, dir.list()!!.count { it.startsWith("piece-section-00001-") })
            Encoder.turnEnds = Long.MAX_VALUE
            Encoder.pieceMs = 200
            // The next turn carries on behind it instead of starting over.
            assertEquals(expected.size - 1, make(cut))
            assertEquals(expected, times(File(cut.path + ".tmp")))

            // Held for an update: what is made is saved at the next frame, and nothing is lost.
            Encoder.pieceMs = 150_000
            Encoder.hold = true
            val saved = File(dir, "section-00002")
            val waiting = launch(kotlinx.coroutines.Dispatchers.Default) {
                Encoder.inPieces(saved, 0, end) { piece, from, pause ->
                    SoftwareEncoder.section(context, video, piece, spec, 30, from, end, probe, pause) {}
                }
            }
            kotlinx.coroutines.delay(500)
            // Held before it began: not a frame made.
            assertTrue(dir.list()!!.none { it.startsWith("piece-section-00002-") })
            Encoder.hold = false
            waiting.join()
            var asked = false
            val again = File(dir, "section-00003")
            val held = launch(kotlinx.coroutines.Dispatchers.Default) {
                Encoder.inPieces(again, 0, end) { piece, from, pause ->
                    SoftwareEncoder.section(context, video, piece, spec, 30, from, end, probe, pause) {
                        // As if Install were tapped a few frames in.
                        if (!asked) { asked = true; Encoder.hold = true }
                    }
                }
            }
            while (!asked || Encoder.busy) kotlinx.coroutines.delay(50)
            assertEquals(1, dir.list()!!.count { it.startsWith("piece-section-00003-") && !it.endsWith(".tmp") })
            Encoder.hold = false
            held.join()
            assertEquals(expected, times(File(again.path + ".tmp")))
        } finally {
            Encoder.hold = false
            Encoder.pieceMs = 150_000
            Encoder.turnEnds = Long.MAX_VALUE
            Encoder.turnOver = {}
            dir.deleteRecursively()
        }
    }

    /** On a new phone every old video was added on the same day, so only the filming date tells. */
    @Test fun older_videos_come_by_when_they_were_filmed() = runBlocking {
        Settings(context).olderWhenQuiet = true
        Thread.sleep(1100)
        val file = makeVideo(File(context.cacheDir, "filmed2020.mp4"))
        val bytes = file.readBytes()
        val at = bytes.indices.first { String(bytes, it, 4, Charsets.ISO_8859_1) == "mvhd" }
        // Seconds since 1904, right after the version.
        java.nio.ByteBuffer.wrap(bytes).putInt(at + 8, (1_590_000_000L + 2_082_844_800L).toInt())
        file.writeBytes(bytes)
        val old = publish(file)
        val order = Media.upcoming(context, 5, before = System.currentTimeMillis() / 1000 + 60).map { it.uri }
        assertEquals(listOf(video, old), order)
        assertEquals(Media.library(context).filter { it.uri in order }.sortedByDescending { it.created }.map { it.uri }, order)
    }

    /** Older videos fill the night as far as this phone's speed allows. */
    @Test fun the_night_is_planned_by_speed() = runBlocking {
        val settings = Settings(context)
        val since = settings.since
        val hours = settings.plugInTime to settings.wakeTime
        try {
            settings.softwareAtNight = true
            settings.olderWhenQuiet = true
            settings.shortSide = 0
            // A night far from now, eight hours long, wherever the clock stands.
            settings.plugInTime = java.time.LocalTime.now().plusHours(6)
            settings.wakeTime = settings.plugInTime.plusHours(8)
            settings.since = System.currentTimeMillis() / 1000 + 60
            repeat(2) { publish(makeVideo(File(context.cacheDir, "more$it.mp4"))) }
            val frames = Media.upcoming(context, 5).first().let { it.durationMs / 1000f * it.fps * (it.width * it.height / (1920f * 1080)) }

            fun atHoursEach(hours: Float): NightPlan {
                context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit()
                    .putFloat("real_${settings.effort}_false", frames / (hours * 3600)).commit()
                return NightPlan.of(context)
            }
            // 85 % of eight hours is 6.8.
            assertEquals(3, atHoursEach(2f).later.size)
            assertEquals(2, atHoursEach(3f).later.size)
            // One is begun even when it takes more than a night.
            assertEquals(1, atHoursEach(20f).later.size)

            Media.scan(context, since = 0)
            val full = atHoursEach(3f)
            assertEquals(listOf(3, 2, 0), listOf(full.own.size, full.fits, full.later.size))
        } finally {
            context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().remove("real_${settings.effort}_false").commit()
            settings.since = since
            settings.plugInTime = hours.first
            settings.wakeTime = hours.second
        }
    }

    @Test fun an_interrupted_video_carries_on_from_finished_sections() = runBlocking {
        val item = software()
        Encoder.sectionUs = 1_000_000
        val spec = NightWorker.specFor(context, item)
        try {
            // Stop after the first sections, as if the phone had been unplugged.
            runCatching { Encoder.compress(context, item, spec) { if (it >= 0.5f) throw IllegalStateException("unplugged") } }
            val kept = Encoder.outputDir(context).walk().filter { it.name.matches(Regex("section-\\d+")) }.toList()
            assertTrue("kept ${kept.size}", kept.size in 2..3)
            val stamps = kept.map { it.lastModified() }
            Thread.sleep(1100)
            var reused = false
            val file = Encoder.compress(context, item, spec) { if (it >= 0.75f) reused = kept.map { f -> f.lastModified() } == stamps }
            assertTrue("finished sections were redone", reused)
            assertTrue(Media.probe(context, Uri.fromFile(file)).durationMs in 3700..4300)
        } finally {
            Encoder.sectionUs = 10_000_000
        }
    }

    @Test fun a_smaller_resolution_is_a_standard_one() = runBlocking {
        val item = software(1280, 960, shortSide = 720)
        val probe = Media.probe(context, Uri.fromFile(File(compressed(item).output!!)))
        assertEquals(960 to 720, probe.width to probe.height)
    }

    /** The video chip's sharper resize, also for a video filmed upright. */
    @Test fun the_video_chip_makes_a_standard_resolution_too() = runBlocking {
        try {
            for (rotation in listOf(0, 90)) {
                software(1280, 960, shortSide = 720)
                Settings(context).softwareAtNight = false
                replaceSample(makeVideo(File(context.cacheDir, "chip$rotation.mp4"), 1280, 960, rotation))
                val probe = Media.probe(context, Uri.fromFile(File(compressed(store.get(Status.PLANNED).single()).output!!)))
                assertEquals("turned $rotation", listOf(720, 960), listOf(probe.width, probe.height).sorted())
            }
        } finally {
            Settings(context).shortSide = 0
        }
    }

    @Test fun size_is_predicted_near_the_real_result() = runBlocking {
        val item = software()
        val range = Predictor.predict(context, item, NightWorker.specFor(context, item)).range
        val real = compressed(item).outputSize
        assertTrue("predicted $range, got $real", real in range.first * 7 / 10..range.last * 13 / 10)
    }

    @Test fun benchmark_measures_every_effort() = runBlocking {
        Benchmark.run(context, secondsPerStep = 2) {}
        assertTrue(Settings(context).speed("fast") > 0)
    }

    @Test fun library_lists_and_queues_by_hand() {
        val found = Media.library(context).single { it.folder == FOLDER }
        assertTrue(found.bitrate > 1_000_000)
        Media.enqueue(context, listOf(found), urgent = false)
        assertEquals(1, store.get(Status.PLANNED).size)
        Scheduler.stopNight(context)
    }

    @Test fun a_portrait_video_stays_the_right_way_up_in_software() = portrait(software = true)

    @Test fun a_portrait_video_stays_the_right_way_up_on_the_video_chip() = portrait(software = false)

    private fun portrait(software: Boolean) = runBlocking {
        clean()
        Settings(context).softwareAtNight = software
        Settings(context).effort = "fast"
        Settings(context).crf = 30f
        HardwareEncoder.videoMime = "video/avc"
        video = publish(makeVideo(File(context.cacheDir, "tall.mp4"), 1280, 720, rotation = 90))
        Media.scan(context, since = 0)
        val review = compressed(store.get(Status.PLANNED).single())
        assertEquals(brightCorner(Media.original(context, video)), brightCorner(Uri.fromFile(File(review.output!!))))
    }

    /** Size as shown on screen, and which corner is bright. */
    private fun brightCorner(uri: Uri): String {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val picture = retriever.getFrameAtTime(1_000_000)!!
            val w = picture.width
            val h = picture.height
            val corners = listOf(w / 10 to h / 10, w * 9 / 10 to h / 10, w / 10 to h * 9 / 10, w * 9 / 10 to h * 9 / 10)
            val bright = corners.map { (x, y) -> android.graphics.Color.green(picture.getPixel(x, y)) > 200 }
            return "${w}x$h $bright"
        } finally {
            retriever.release()
        }
    }

    @Test fun pausing_stops_the_work_and_keeps_the_video_paused() = runBlocking {
        val item = software(1280, 960)
        Settings(context).effort = "slow"
        val work = launch(Dispatchers.Default) { NightWorker.compressOne(context, store, item) }
        while (NightWorker.running.value == null) delay(20)
        delay(500)
        store.save(store.byId(item.id)!!.copy(status = Status.PAUSED))
        work.join()
        assertEquals(Status.PAUSED, store.byId(item.id)!!.status)
    }

    @Test fun hdr_stays_hdr_with_the_software_encoder() = runBlocking {
        // The virtual phone's decoder crashes on 10-bit video; run this one on a real phone.
        assumeFalse(Build.HARDWARE == "ranchu")
        clean()
        Settings(context).softwareAtNight = true
        Settings(context).effort = "fast"
        Settings(context).crf = 30f
        video = publish(makeHdrVideo(File(context.cacheDir, "hdr.mp4")))
        Media.scan(context, since = 0)
        val item = store.get(Status.PLANNED).single()
        assertTrue("sample is not HDR", Media.probe(context, Media.original(context, video)).hlg)
        val review = compressed(item)
        val output = Uri.fromFile(File(review.output!!))
        assertTrue("HDR was lost", Media.probe(context, output).hlg)
        assertEquals("not 10-bit", 2, profileOf(output))
    }

    @Test fun hdr_is_never_quietly_converted_by_the_video_chip() = runBlocking {
        clean()
        Settings(context).softwareAtNight = false
        HardwareEncoder.videoMime = "video/hevc"
        video = publish(makeHdrVideo(File(context.cacheDir, "hdr.mp4")))
        Media.scan(context, since = 0)
        NightWorker.compressOne(context, store, store.get(Status.PLANNED).single())
        // This virtual phone may not manage 10-bit; then the video must be skipped, not converted.
        val review = store.get(Status.REVIEW).singleOrNull()
        if (review != null) assertTrue(Media.probe(context, Uri.fromFile(File(review.output!!))).hlg)
        else assertEquals(1, store.get(Status.SKIPPED).size)
    }

    @Test fun one_second_test_shows_normal_colours_when_hdr_would_go() = runBlocking {
        // The virtual phone's decoder crashes on 10-bit video; run this one on a real phone.
        assumeFalse(Build.HARDWARE == "ranchu")
        clean()
        Settings(context).softwareAtNight = true
        Settings(context).hdrToSdr = true
        video = publish(makeHdrVideo(File(context.cacheDir, "hdr.mp4")))
        Media.scan(context, since = 0)
        val item = store.get(Status.PLANNED).first { it.name.startsWith("hdr") }
        val before = Media.probe(context, Media.original(context, video))
        assertTrue(Encoder.stripsHdr(Settings(context).spec(true), before))
        val shown = Video(video, item.name, FOLDER, item.size, item.durationMs, item.width, item.height, 0, item.modified, supported = true, hdr = true)
        val second = sample(context, shown, 500).first
        val after = Media.probe(context, Uri.fromFile(second))
        Settings(context).hdrToSdr = false
        assertFalse("still HDR", after.hlg)
        assertTrue("not a short stretch: ${after.durationMs}", after.durationMs in 30..400)
    }

    @Test fun a_new_quality_number_reaches_waiting_videos_of_that_size() {
        Media.scan(context, since = 0)
        val settings = Settings(context)
        val item = store.get(Status.PLANNED).first()
        val size = Size.of(minOf(item.width, item.height))
        val before = settings.quality(size)
        settings.setQuality(size, 22)
        store.save(item.copy(spec = settings.spec(true).copy(crf = 24f, auto = false).encode()))
        useQuality(context, 20, size)
        assertEquals(22f, Spec.decode(store.byId(item.id)!!.spec!!).crf)
        // One that only follows the settings reads the new number when its turn comes.
        store.save(item.copy(spec = settings.spec(true).copy(auto = true).encode()))
        assertEquals(settings.crfFor(settings.effort, size), NightWorker.specFor(context, store.byId(item.id)!!).crf)
        settings.setQuality(size, before)
    }

    @Test fun a_quality_test_makes_one_version_for_each_number() = runBlocking {
        val video = Media.library(context).first { it.uri == this@PipelineTest.video }
        val seconds = QualityTests.seconds(context, video.uri)
        assertTrue(seconds.sum() > 0)
        QualityTests.save(context, QualityTest(
            video.uri, video.name, video.size, video.durationMs, video.width, video.height, 0,
            listOf(27, 19), seconds.take(5).sum(),
        ))
        try {
            QualityTests.make(context)
            val test = QualityTests.current.value!!
            assertTrue(test.ready)
            assertTrue("a lower number keeps more", test.made.getValue(19) > test.made.getValue(27))
            assertTrue(QualityTests.file(context, 19).length() > 0 && QualityTests.file(context, 27).length() > 0)
        } finally {
            QualityTests.cancel(context)
        }
    }

    @Test fun a_sound_result_is_not_called_damaged() = runBlocking {
        val review = compressed(software())
        val source = Media.original(context, review.uri)
        val length = Media.probe(context, source).durationMs
        assertTrue(!Encoder.damaged(context, source, File(review.output!!), length))
        assertTrue(!Encoder.suspectMark(File(review.output!!)).exists())
    }

    @Test fun a_finished_file_is_recognised_after_a_new_install() = runBlocking {
        val review = compressed(software())
        assertTrue(!Marker.has(context, review.uri))
        Replacer.replace(context, review)
        assertTrue(Marker.has(context, Media.original(context, review.uri)))
        // As on a new phone: nothing remembered, the same file found again.
        store.delete(store.get(Status.DONE).single())
        Media.scan(context, since = 0)
        assertTrue(store.get(Status.PLANNED).none { it.uri == review.uri })
    }

    @Test fun videos_compressed_earlier_get_marked_once_and_can_still_be_restored() = runBlocking {
        val review = compressed(software())
        Replacer.replace(context, review)
        // As an earlier version left it: replaced, without a mark.
        Marker.remove(context, review.uri)
        val done = store.get(Status.DONE).single()
        store.save(done.copy(newHash = Replacer.hash(context, Media.original(context, review.uri))))
        val settings = Settings(context)
        settings.earlierMarked = false
        assertEquals(1, Replacer.unmarked(context).size)

        Replacer.markEarlier(context)

        assertTrue(settings.earlierMarked)
        assertTrue(Marker.has(context, Media.original(context, review.uri)))
        val marked = store.get(Status.DONE).single()
        assertEquals(marked.newHash, Replacer.hash(context, Media.original(context, review.uri)))
        Replacer.restore(context, marked)
        assertEquals(marked.originalHash, Replacer.hash(context, Media.original(context, review.uri)))
    }

    @Test fun hdr_turns_into_the_right_ordinary_colours() {
        val w = 512
        val h = 288
        // Four grey stripes of HLG: black, middle, ordinary white and the brightest light.
        val stripes = listOf(64, 502, 721, 940)
        val y = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until w * h) y.putShort(i * 2, (stripes[i % w * 4 / w] shl 6).toShort())
        val chroma = ByteBuffer.allocateDirect(w * h).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until w * h / 2) chroma.putShort(i * 2, (512 shl 6).toShort())
        val handle = X265.open(w, h, 30, "ultrafast", 8f, 0, 1, 1, 1, tone = 1)
        val file = File(context.cacheDir, "tone.mp4")
        FileOutputStream(file).use { stream ->
            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(stream)).build()
            val track = muxer.addTrack(
                Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setWidth(w).setHeight(h)
                    .setInitializationData(listOf(X265.headers(handle))).build(),
            )
            fun write(data: ByteArray?) {
                if (data == null) return
                val flags = if (X265.key(handle)) C.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(track, ByteBuffer.wrap(data), BufferInfo(X265.pts(handle), data.size, flags))
            }
            for (i in 0 until 30) write(X265.encode(handle, y, w * 2, 2, chroma, w, 2, chroma, w, 2, 0, 0, w, h, i * 33_333L))
            while (true) write(X265.flush(handle) ?: break)
            X265.close(handle)
            muxer.close()
        }
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(file.path)
        val picture = retriever.getFrameAtTime(0)!!
        retriever.release()
        val seen = (0 until 4).map { android.graphics.Color.green(picture.getPixel(w / 8 + it * w / 4, h / 2)) }
        for ((is_, wanted) in seen zip listOf(0, 136, 231, 255)) assertTrue("$seen", kotlin.math.abs(is_ - wanted) <= 5)
    }

    @Test fun hdr_becomes_ordinary_with_the_software_encoder() = ordinary(software = true)

    @Test fun hdr_becomes_ordinary_on_the_video_chip() = ordinary(software = false)

    private fun ordinary(software: Boolean) = runBlocking {
        assumeFalse(Build.HARDWARE == "ranchu")
        clean()
        val settings = Settings(context)
        settings.softwareAtNight = software
        settings.effort = "fast"
        settings.crf = 30f
        settings.hdrToSdr = true
        HardwareEncoder.videoMime = "video/hevc"
        try {
            video = publish(makeHdrVideo(File(context.cacheDir, "hdr.mp4")))
            Media.scan(context, since = 0)
            val review = compressed(store.get(Status.PLANNED).single())
            val output = Uri.fromFile(File(review.output!!))
            assertFalse(Media.probe(context, output).hlg)
            assertEquals("not 8-bit", 1, profileOf(output))
        } finally {
            settings.hdrToSdr = false
        }
    }

    @Test fun compress_now_uses_what_was_picked() {
        val found = Media.library(context).single { it.folder == FOLDER }
        val spec = Settings(context).spec(true).copy(effort = "slow", crf = 26f, sdr = true)
        assertEquals(spec, Spec.decode(spec.encode()))
        Media.enqueue(context, listOf(found), urgent = false, spec)
        assertEquals(spec, NightWorker.specFor(context, store.get(Status.PLANNED).single()))
        Scheduler.stopNight(context)
    }

    /** The HEVC profile written in the file: 1 is 8-bit, 2 is 10-bit. */
    private fun profileOf(uri: Uri): Int {
        val bytes = File(uri.path!!).readBytes()
        val at = String(bytes, Charsets.ISO_8859_1).indexOf("hvcC")
        return bytes[at + 5].toInt() and 0x1F
    }

    /** A short moving 10-bit HLG picture, made with x265 itself. */
    private fun makeHdrVideo(file: File): File {
        val w = 512
        val h = 288
        val y = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
        val chroma = ByteBuffer.allocateDirect(w * h / 2).order(ByteOrder.LITTLE_ENDIAN)
        // Values sit in the upper 10 bits, as phones deliver them.
        for (i in 0 until w * h / 4) chroma.putShort(i * 2, (512 shl 6).toShort())
        val handle = X265.open(w, h, 30, "ultrafast", 8f, 0, 9, 18, 9, depth = 10)
        assertTrue("no 10-bit encoder", handle != 0L)
        FileOutputStream(file).use { stream ->
            val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(stream)).build()
            val track = muxer.addTrack(
                Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setWidth(w).setHeight(h)
                    .setColorInfo(
                        ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorRange(C.COLOR_RANGE_LIMITED)
                            .setColorTransfer(C.COLOR_TRANSFER_HLG).build(),
                    )
                    .setInitializationData(listOf(X265.headers(handle))).build(),
            )
            fun write(data: ByteArray?) {
                if (data == null) return
                val flags = if (X265.key(handle)) C.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(track, ByteBuffer.wrap(data), BufferInfo(X265.pts(handle), data.size, flags))
            }
            val random = java.util.Random(3)
            val noise = IntArray(4096) { 300 + random.nextInt(300) }
            for (frame in 0 until 90) {
                for (i in 0 until w * h) y.putShort(i * 2, (noise[(i + frame * 13) % noise.size] shl 6).toShort())
                write(X265.encode(handle, y, w * 2, 2, chroma, w * 2, 4, chroma, w * 2, 4, 0, 0, w, h, frame * 33_333L))
            }
            while (true) write(X265.flush(handle) ?: break)
            muxer.close()
        }
        X265.close(handle)
        return file
    }

    @Test fun a_video_not_worth_it_gets_a_note_and_stays_otherwise_the_same() = runBlocking {
        fun bytes() = context.contentResolver.openInputStream(Media.original(context, video))!!.use { it.readBytes() }
        val before = bytes()
        val (size, modified) = Media.stat(context, video)!!
        val place = location(video)
        store.addIfNew(
            Item(uri = video, name = "sample.mp4", size = size, modified = modified, durationMs = 4000, width = 1280, height = 720, fps = 30f),
        )
        store.save(store.byUri(video)!!.copy(status = Status.SKIPPED, note = "Would save only about 8 %"))
        // So that a changed date would show.
        Thread.sleep(2000)

        val waiting = Replacer.untagged(context)
        assertEquals(1, waiting.size)
        Replacer.tag(context, waiting)

        assertEquals(Marker.Kind.SMALL, Marker.kind(context, video))
        val after = bytes()
        assertEquals(before.size + 28, after.size)
        assertTrue(before.contentEquals(after.copyOf(before.size)))
        assertEquals(modified, Media.stat(context, video)!!.second)
        assertEquals(place, location(video))
        assertEquals("4000", tag(video, MediaMetadataRetriever.METADATA_KEY_DURATION)!!.let { (it.toLong() / 1000 * 1000).toString() })
        assertEquals(after.size.toLong(), store.byUri(video)!!.size)
        assertTrue(Replacer.untagged(context).isEmpty())
        // As on a new phone: nothing remembered, the same file found again.
        store.delete(store.byUri(video)!!)
        Media.scan(context, since = 0)
        assertTrue(store.get(Status.PLANNED).none { it.uri == video })
    }

    @Test fun with_the_tags_switched_off_no_file_is_noted() = runBlocking {
        Settings(context).tagCompressed = false
        Settings(context).tagSmall = false
        val (size, modified) = Media.stat(context, video)!!
        val key = Small.key(video, size, modified)
        Small.set(context, key, true)
        try {
            assertTrue(Replacer.untagged(context).isEmpty())
            val review = compressed(software())
            Replacer.replace(context, review)
            assertTrue(!Marker.has(context, Media.original(context, review.uri)))
            assertTrue(Replacer.unmarked(context).isEmpty())
            // Switched on again, what was replaced meanwhile is offered.
            Settings(context).tagCompressed = true
            assertEquals(1, Replacer.unmarked(context).size)
        } finally {
            Small.set(context, key, false)
        }
    }

    @Test fun a_file_with_details_at_its_very_end_is_left_alone() {
        context.contentResolver.openOutputStream(video, "wa")!!.use { it.write(byteArrayOf(0, 0, 0, 12) + "sefdSEFT".toByteArray()) }
        val (size, modified) = Media.stat(context, video)!!
        val key = Small.key(video, size, modified)
        Small.set(context, key, true)
        try {
            assertTrue(!Marker.fits(context, video))
            Replacer.tag(context, Replacer.untagged(context))
            assertTrue(!Marker.has(context, video))
            assertTrue(Replacer.untagged(context).isEmpty())
        } finally {
            Small.set(context, key, false)
        }
    }

    private fun name(uri: Uri) = context.contentResolver.query(
        uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null,
    )!!.use { it.moveToFirst(); it.getString(0) }

    /** Latitude and longitude as numbers: the two files write the same place with different padding. */
    private fun location(uri: Uri): List<Double>? = tag(uri, MediaMetadataRetriever.METADATA_KEY_LOCATION)
        ?.let { text -> Regex("[+-][0-9.]+").findAll(text).map { it.value.toDouble() }.toList() }

    private fun tag(uri: Uri, key: Int): String? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Media.original(context, uri))
            retriever.extractMetadata(key)
        } finally {
            retriever.release()
        }
    }

    private fun publish(file: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
        context.contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
        // Wait until the gallery has read its length and size.
        repeat(50) {
            val ready = context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DURATION), null, null, null)!!
                .use { it.moveToFirst() && it.getLong(0) > 0 }
            if (ready) return uri
            Thread.sleep(200)
        }
        error("gallery did not index the sample")
    }

    /** Four seconds of video with deliberately wasteful bitrate, a tone and a location. */
    private fun makeVideo(file: File, width: Int = 1280, height: Int = 720, rotation: Int = 0): File {
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setLocation(48.15f, 17.11f)
        muxer.setOrientationHint(rotation)

        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 25_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        }
        val random = Random(1)
        val noise = ByteArray(width + 4096) { (random.nextInt(60) + 90).toByte() }

        val video = encode(videoFormat, 120) { codec, index, frame ->
            val image = codec.getInputImage(index)!!
            image.planes.forEachIndexed { p, plane ->
                val w = if (p == 0) width else width / 2
                val h = if (p == 0) height else height / 2
                for (y in 0 until h) for (x in 0 until w) {
                    // Turned samples get a bright corner, to see which way up the result is.
                    val corner = rotation != 0 && x < w / 3 && y < h / 3
                    val value = if (p != 0) 128.toByte() else if (corner) 235.toByte() else noise[(x + y * 7 + frame * 13) % noise.size]
                    plane.buffer.put(y * plane.rowStride + x * plane.pixelStride, value)
                }
            }
            width * height * 3 / 2 to frame * 1_000_000L / 30
        }
        val audio = encode(audioFormat, 172) { codec, index, frame ->
            val buffer = codec.getInputBuffer(index)!!
            repeat(1024) { buffer.putShort((sin((frame * 1024 + it) * 0.0627) * 8000).toInt().toShort()) }
            2048 to frame * 1024 * 1_000_000L / 44100
        }

        val videoTrack = muxer.addTrack(video.first)
        val audioTrack = muxer.addTrack(audio.first)
        muxer.start()
        for ((track, samples) in listOf(videoTrack to video.second, audioTrack to audio.second)) {
            for ((data, info) in samples) muxer.writeSampleData(track, java.nio.ByteBuffer.wrap(data), info)
        }
        muxer.stop()
        muxer.release()
        return file
    }

    private fun encode(
        format: MediaFormat,
        frames: Int,
        fill: (MediaCodec, Int, Int) -> Pair<Int, Long>,
    ): Pair<MediaFormat, List<Pair<ByteArray, MediaCodec.BufferInfo>>> {
        val codec = MediaCodec.createEncoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val samples = mutableListOf<Pair<ByteArray, MediaCodec.BufferInfo>>()
        var outputFormat: MediaFormat? = null
        var next = 0
        val info = MediaCodec.BufferInfo()
        while (true) {
            if (next <= frames) {
                val input = codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    if (next < frames) {
                        val (size, time) = fill(codec, input, next)
                        codec.queueInputBuffer(input, 0, size, time, 0)
                    } else {
                        codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                    next++
                }
            }
            val output = codec.dequeueOutputBuffer(info, 10_000)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) outputFormat = codec.outputFormat
            if (output < 0) continue
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val buffer = codec.getOutputBuffer(output)!!
                val data = ByteArray(info.size)
                buffer.position(info.offset)
                buffer.get(data)
                val copy = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
                samples += data to copy
            }
            codec.releaseOutputBuffer(output, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        codec.stop()
        codec.release()
        return outputFormat!! to samples
    }
}
