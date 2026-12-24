package app.archivist

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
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
 * The caller must already hold Android's write permission for the video.
 */
object Replacer {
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

        val originalHash = hash(context, Media.original(context, item.uri))
        val backup = backUp(context, item, originalHash)
        val journal = item.copy(
            status = Status.REPLACING, backup = backup, originalHash = originalHash,
            newHash = output.inputStream().use(::hash), note = null,
        )
        store.save(journal)

        try {
            write(context, journal.uri, FileInputStream(output))
            check(hash(context, Media.original(context, journal.uri)) == journal.newHash) { "copy does not match" }
        } catch (e: Exception) {
            write(context, journal.uri, context.contentResolver.openInputStream(Media.original(context, backup))!!)
            store.save(journal.copy(status = Status.REVIEW, note = "Replacing failed, the original was put back"))
            return
        }
        finish(context, journal)
    }

    /** After a crash or empty battery in the middle of [replace]. */
    fun recover(context: Context) {
        val store = Store.get(context)
        for (item in store.get(Status.REPLACING)) {
            try {
                when (hash(context, Media.original(context, item.uri))) {
                    item.newHash -> finish(context, item)
                    item.originalHash -> store.save(item.copy(status = Status.REVIEW))
                    else -> {
                        write(context, item.uri, context.contentResolver.openInputStream(Media.original(context, item.backup!!))!!)
                        store.save(item.copy(status = Status.REVIEW, note = "Replacing was interrupted, the original was put back"))
                    }
                }
            } catch (e: SecurityException) {
                store.save(item.copy(note = "Interrupted. Tap Repair to put the original back."))
            }
        }
    }

    /** Puts a kept original back. Needs write permission, like [replace]. */
    fun restore(context: Context, item: Item) {
        val backup = item.backup ?: return
        write(context, item.uri, context.contentResolver.openInputStream(Media.original(context, backup))!!)
        check(hash(context, Media.original(context, item.uri)) == item.originalHash) { "restore does not match" }
        touch(context, item)
        context.contentResolver.delete(backup, null, null)
        Store.get(context).save(item.copy(status = Status.RESTORED, backup = null))
    }

    /** Removes originals whose safety period is over. This is when space is really freed. */
    fun purge(context: Context, now: Long = System.currentTimeMillis()) {
        val store = Store.get(context)
        val keep = Settings(context).keepOriginalDays * 86_400_000L
        for (item in store.get(Status.DONE)) {
            val backup = item.backup ?: continue
            if (now - item.replacedAt < keep) continue
            runCatching { context.contentResolver.delete(backup, null, null) }
                .onSuccess { store.save(item.copy(backup = null)) }
        }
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
        val path = context.contentResolver.query(item.uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return
        runCatching { File(path).setLastModified(item.modified * 1000) }
        // Wait, so the gallery shows the new size before we call the job done.
        val scanned = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(path), null) { _, _ -> scanned.countDown() }
        scanned.await(10, TimeUnit.SECONDS)
    }

    private fun backUp(context: Context, item: Item, expected: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${item.id} ${item.name}")
            put(MediaStore.MediaColumns.MIME_TYPE, resolver.getType(item.uri) ?: "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, ORIGINALS_FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val copy = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
        try {
            write(context, copy, resolver.openInputStream(Media.original(context, item.uri))!!)
            check(hash(context, Media.original(context, copy)) == expected) { "backup does not match the original" }
            resolver.update(copy, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(copy, null, null)
            throw e
        }
        return copy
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

    fun hash(context: Context, uri: Uri): String = context.contentResolver.openInputStream(uri)!!.use(::hash)

    private fun hash(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
