package app.archivist

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.text.format.Formatter
import android.os.StatFs
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Swaps a video's content for the compressed version, keeping the same gallery entry
 * (name, folder, position). Order: copy the original, prove the copy, note it down,
 * overwrite, prove the result. At every moment one complete copy exists.
 *
 * Kept originals lie in Download/Archivist Originals under a name ending in ".original": galleries
 * do not take them for videos, and they stay on the phone even if Archivist is uninstalled.
 *
 * The caller must already hold Android's write permission for the video.
 */
object Replacer {
    /** Room left over after putting an original back. */
    private const val SPARE = 50_000_000L

    fun replace(context: Context, item: Item) {
        val store = Store.get(context)
        val output = item.output?.let(::File)
        if (output == null || !output.exists()) return skip(context, item, "The compressed copy is gone")
        if (!Media.canReadLocation(context)) {
            store.save(item.copy(note = "Allow access to video locations first, or the location would be lost"))
            return
        }
        if (Media.stat(context, item.uri) != (item.size to item.modified)) {
            return skip(context, item, "The original was changed or removed, so nothing was replaced")
        }

        // A copy made by an earlier version has no mark yet.
        if (!Marker.has(context, Uri.fromFile(output))) Marker.add(output)

        val originalHash = hash(context, Media.original(context, item.uri))
        val backup = keep(context, item, Media.original(context, item.uri), originalHash)
        val journal = item.copy(
            status = Status.REPLACING, backup = backup, originalHash = originalHash,
            newHash = output.inputStream().use { hash(it) }, note = null,
        )
        store.save(journal)

        try {
            write(context, journal.uri, FileInputStream(output))
            check(hash(context, Media.original(context, journal.uri)) == journal.newHash) { "copy does not match" }
        } catch (e: Exception) {
            putBack(context, journal, "Replacing failed, the original was put back")
            return
        }
        finish(context, journal)
    }

    /** Videos replaced by an earlier version, which carry no mark yet. */
    fun unmarked(context: Context): List<Item> =
        if (Settings(context).earlierMarked) emptyList()
        else Store.get(context).get(Status.DONE).filter {
            it.newHash != null && Media.stat(context, it.uri) != null && !Marker.has(context, Media.original(context, it.uri))
        }

    /**
     * Marks the videos compressed before there were marks, once. Without Android's permission to
     * write to them they stay as they are, to be tried again when the user allows it.
     */
    @Synchronized
    fun markEarlier(context: Context) {
        val settings = Settings(context)
        if (settings.earlierMarked || !Media.canReadLocation(context)) return
        var all = true
        for (item in Store.get(context).get(Status.DONE)) {
            runCatching { mark(context, item) }.onFailure { all = false }
        }
        if (all) settings.earlierMarked = true
    }

    private fun mark(context: Context, item: Item) {
        val expected = item.newHash ?: return
        if (Media.stat(context, item.uri) == null) return
        val video = Media.original(context, item.uri)
        val now = hash(context, video)
        if (Marker.has(context, video)) {
            // Cut off between marking and noting it down: note it now.
            if (now != expected && hashUnmarked(context, video) == expected) {
                Store.get(context).save(item.copy(newHash = now))
            }
            return
        }
        // Edited since by something else: not ours to write to.
        if (now != expected) return
        Marker.add(context, item.uri)
        if (hashUnmarked(context, video) != expected) {
            Marker.remove(context, item.uri)
            error("marking did not go as expected")
        }
        // Kept originals are only let go while the video is what was noted down.
        Store.get(context).save(item.copy(newHash = hash(context, video)))
        touch(context, item)
    }

    /**
     * Off until Dalibor has weighed it against a backup app uploading a noted original a second
     * time. Until then such videos are remembered in the app only. Tests turn it on.
     */
    var noteOriginals = false

    /**
     * Videos left alone because they would hardly shrink, whose files say nothing of it yet: from
     * the history, and from the checks made under Videos.
     */
    fun untagged(context: Context): List<Item> {
        if (!noteOriginals || !Media.canReadLocation(context)) return emptyList()
        val store = Store.get(context)
        val history = store.get(Status.SKIPPED).filter { Rules.alreadySmall(it.note) }
        val checked = Small.all(context).mapNotNull { key ->
            val (uri, size, modified) = key.split('|').takeIf { it.size == 3 } ?: return@mapNotNull null
            val video = Uri.parse(uri)
            if (store.byUri(video) != null) null
            else Item(uri = video, name = "", size = size.toLong(), modified = modified.toLong(), durationMs = 0, width = 0, height = 0, fps = 0f)
        }
        return (history + checked).filter {
            // Still the file that was judged.
            Media.stat(context, it.uri) == (it.size to it.modified) &&
                !Small.cannot(context, Small.key(it.uri, it.size, it.modified)) && !Marker.has(context, it.uri)
        }
    }

    /**
     * Writes the note into originals that are kept as they are. Everything before it is proven to be
     * what it was, or the note is taken off again, and the file keeps its date.
     */
    @Synchronized
    fun tag(context: Context, items: List<Item>) {
        val allowed = untagged(context).associateBy { it.uri }
        for (item in items.mapNotNull { allowed[it.uri] }) {
            val key = Small.key(item.uri, item.size, item.modified)
            if (!Marker.fits(context, item.uri)) {
                Small.never(context, key)
                continue
            }
            runCatching {
                val video = Media.original(context, item.uri)
                val before = hash(context, video)
                val path = path(context, item.uri)
                val dated = path?.let { File(it).lastModified() } ?: 0
                Marker.add(context, item.uri, Marker.Kind.SMALL)
                if (hashUnmarked(context, video) != before) {
                    Marker.remove(context, item.uri)
                    Small.never(context, key)
                    check(hash(context, video) == before) { "a note could not be taken off again" }
                    error("adding the note did not go as expected")
                }
                if (path != null && dated > 0) look(context, path, dated)
                // What is remembered about it has to fit the file as it now is.
                val (size, modified) = Media.stat(context, item.uri) ?: return@runCatching
                if (item.id != 0L) Store.get(context).save(item.copy(size = size, modified = modified))
                if (Small.has(context, key)) {
                    Small.set(context, key, false)
                    Small.set(context, Small.key(item.uri, size, modified), true)
                }
            }.onFailure { Report.error(context, "Could not add a note", it) }
        }
    }

    /** The hash of a marked video without its mark. */
    private fun hashUnmarked(context: Context, video: Uri): String {
        val size = context.contentResolver.openFileDescriptor(video, "r")!!.use { it.statSize }
        return context.contentResolver.openInputStream(video)!!.use { hash(it, size - Marker.length) }
    }

    /** After a crash or empty battery in the middle of [replace] or [restore]. */
    fun recover(context: Context) {
        val store = Store.get(context)
        for (item in store.get(Status.REPLACING)) {
            try {
                when (hash(context, Media.original(context, item.uri))) {
                    item.newHash -> finish(context, item)
                    item.originalHash -> {
                        drop(context, item.backup!!)
                        store.save(item.copy(status = Status.REVIEW, backup = null))
                    }
                    else -> putBack(context, item, "Replacing was interrupted, the original was put back")
                }
            } catch (e: Exception) {
                store.save(item.copy(note = "Interrupted. Tap Repair to put the original back."))
            }
        }
        for (item in store.get(Status.RESTORING)) {
            try {
                putOriginalBack(context, item)
            } catch (e: Exception) {
                store.save(item.copy(note = "Restore did not finish. The original is safe. Tap Try again."))
            }
        }
    }

    /**
     * Puts a kept original back. Needs write permission, like [replace]. Writing over a video
     * empties it first, so nothing is touched until the kept original is proven whole and there is
     * room for it. From then until the video is proven whole the item stays [Status.RESTORING],
     * and the kept original is not let go.
     */
    fun restore(context: Context, item: Item, room: Long = freeRoom()) {
        val backup = item.backup ?: return
        check(hash(context, Media.original(context, backup)) == item.originalHash) { "The kept original is damaged, so nothing was changed" }
        val now = checkNotNull(Media.stat(context, item.uri)) { "The video is no longer on the phone" }.first
        // The video's own room comes back when it is emptied.
        val short = item.size + SPARE - room - now
        check(short <= 0) { "Not enough free space. Free ${Formatter.formatShortFileSize(context, short)} and try again" }
        val journal = item.copy(status = Status.RESTORING, note = null)
        Store.get(context).save(journal)
        putOriginalBack(context, journal)
    }

    private fun putOriginalBack(context: Context, item: Item) {
        val backup = item.backup!!
        if (hash(context, Media.original(context, item.uri)) != item.originalHash) {
            write(context, item.uri, context.contentResolver.openInputStream(Media.original(context, backup))!!)
            check(hash(context, Media.original(context, item.uri)) == item.originalHash) { "restore does not match" }
        }
        touch(context, item)
        // Noted down first: a crash here leaves a spare file, never a record of one that is gone.
        Store.get(context).save(item.copy(status = Status.RESTORED, backup = null, note = null))
        drop(context, backup)
    }

    private fun freeRoom() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    /** Whether the kept original can go: the video is whole, or was deleted by its owner. */
    private fun safeToLetGo(context: Context, item: Item): Boolean {
        if (Media.stat(context, item.uri) == null) return true
        val expected = item.newHash ?: return true
        return runCatching { hash(context, Media.original(context, item.uri)) == expected }.getOrDefault(false)
    }

    /** Removes originals whose safety period is over. This is when space is really freed. */
    @Synchronized
    fun purge(context: Context, now: Long = System.currentTimeMillis()) {
        hideKept(context)
        val store = Store.get(context)
        val keep = Settings(context).keepOriginalDays * 86_400_000L
        for (item in store.get(Status.DONE)) {
            val backup = item.backup ?: continue
            if (now - item.replacedAt < keep) continue
            // A video that is not what was put there keeps its original, however old, until the
            // user has seen it and says otherwise.
            val settings = Settings(context)
            if (!safeToLetGo(context, item)) {
                settings.changed += "${item.id}"
                continue
            }
            settings.changed -= "${item.id}"
            runCatching { drop(context, backup) }
                .onSuccess { store.save(item.copy(backup = null)) }
        }
    }

    /** Videos changed since they were replaced, which still play for as long as before. */
    fun changed(context: Context): List<Item> {
        val ids = Settings(context).changed
        if (ids.isEmpty()) return emptyList()
        return Store.get(context).get(Status.DONE).filter {
            "${it.id}" in ids && it.backup != null && Media.stat(context, it.uri) != null &&
                runCatching { kotlin.math.abs(Media.probe(context, Media.original(context, it.uri)).durationMs - it.durationMs) < 500 }.getOrDefault(false)
        }
    }

    /** The user says these are right as they are now; their originals go on schedule again. */
    @Synchronized
    fun accept(context: Context, items: List<Item>) {
        val store = Store.get(context)
        val settings = Settings(context)
        for (item in items) {
            runCatching { store.save(item.copy(newHash = hash(context, Media.original(context, item.uri)))) }
                .onSuccess { settings.changed -= "${item.id}" }
        }
        // They can be marked now.
        settings.earlierMarked = false
        markEarlier(context)
        purge(context)
    }

    /** Puts the kept copy back after a failed or interrupted swap, and lets it go once that is proven. */
    private fun putBack(context: Context, item: Item, why: String) {
        val backup = item.backup!!
        val whole = runCatching {
            write(context, item.uri, context.contentResolver.openInputStream(Media.original(context, backup))!!)
            hash(context, Media.original(context, item.uri)) == item.originalHash
        }.getOrDefault(false)
        if (whole) {
            drop(context, backup)
            Store.get(context).save(item.copy(status = Status.REVIEW, backup = null, note = why))
        } else {
            // Still noted as half done, so that Repair and the next start try again.
            Store.get(context).save(item.copy(status = Status.REPLACING, note = "Interrupted. Free some space, then tap Repair."))
        }
    }

    /** Moves originals that an earlier version kept in the gallery, or inside the app, to where they belong. */
    @Synchronized
    fun hideKept(context: Context) {
        val store = Store.get(context)
        for (item in store.get(Status.DONE)) {
            val old = item.backup?.takeIf { it.scheme == "file" || "video" in it.pathSegments } ?: continue
            runCatching {
                val hidden = keep(context, item, Media.original(context, old), item.originalHash!!)
                store.save(item.copy(backup = hidden))
                // Only now, with a proven copy noted down, does the visible one go.
                drop(context, old)
            }
        }
    }

    /** After videos were deleted: their kept originals, unfinished copies and records go too. */
    @Synchronized
    fun forget(context: Context, uris: List<Uri>) {
        val store = Store.get(context)
        for (item in uris.mapNotNull(store::byUri)) {
            item.backup?.let { runCatching { drop(context, it) } }
            item.output?.let { File(it).delete() }
            store.delete(item)
        }
    }

    /** Deletes a kept original. */
    fun drop(context: Context, backup: Uri) {
        if (backup.scheme != "file") {
            context.contentResolver.delete(backup, null, null)
            return
        }
        val file = File(backup.path!!)
        check(file.delete() || !file.exists()) { "could not delete the kept original" }
    }

    /** Copies [source] into the folder of kept originals and proves the copy. */
    private fun keep(context: Context, item: Item, source: Uri, expected: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${item.name}.original")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, KEPT_FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val copy = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)) { "could not keep a copy" }
        try {
            resolver.openInputStream(source)!!.use { input ->
                resolver.openFileDescriptor(copy, "w")!!.use { descriptor ->
                    java.io.FileOutputStream(descriptor.fileDescriptor).use { out ->
                        input.copyTo(out, 1 shl 20)
                        out.fd.sync()
                    }
                }
            }
            check(hash(context, copy) == expected) { "the kept copy does not match the original" }
            resolver.update(copy, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(copy, null, null)
            throw e
        }
        return copy
    }

    private fun finish(context: Context, item: Item) {
        touch(context, item)
        item.output?.let { File(it).delete() }
        val done = item.copy(status = Status.DONE, output = null, note = null, replacedAt = System.currentTimeMillis())
        Store.get(context).save(done)
        if (Settings(context).keepOriginalDays == 0) purge(context)
    }

    private fun skip(context: Context, item: Item, why: String) {
        item.output?.let { File(it).delete() }
        Store.get(context).save(item.copy(status = Status.SKIPPED, output = null, note = why))
    }

    /** Gives the file its old date again and makes the gallery look at it anew. */
    private fun touch(context: Context, item: Item) {
        look(context, path(context, item.uri) ?: return, item.modified * 1000)
    }

    private fun path(context: Context, video: Uri): String? =
        context.contentResolver.query(video, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }

    private fun look(context: Context, path: String, dated: Long) {
        runCatching { File(path).setLastModified(dated) }
        // Wait, so the gallery shows the new size before we call the job done.
        val scanned = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(path), null) { _, _ -> scanned.countDown() }
        scanned.await(10, TimeUnit.SECONDS)
    }

    private fun write(context: Context, target: Uri, source: InputStream) {
        source.use { input ->
            context.contentResolver.openFileDescriptor(target, "rwt")!!.use { descriptor ->
                java.io.FileOutputStream(descriptor.fileDescriptor).use { out ->
                    input.copyTo(out, 1 shl 20)
                    out.fd.sync()
                }
            }
        }
    }

    fun hash(context: Context, uri: Uri): String = context.contentResolver.openInputStream(uri)!!.use { hash(it) }

    private fun hash(input: InputStream, length: Long = Long.MAX_VALUE): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        var left = length
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) break
            digest.update(buffer, 0, n)
            left -= n
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
