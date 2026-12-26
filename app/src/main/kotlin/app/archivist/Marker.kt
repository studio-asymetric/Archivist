package app.archivist

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream

/**
 * Says of a video file that Archivist is done with it, because it made it or because it would hardly
 * shrink, so that after a new install or on a new phone it is left alone. It is an MP4 "free" box
 * of 28 bytes at the very end, which players pass over.
 */
object Marker {
    enum class Kind(text: String) {
        COMPRESSED("archivist-compressed"),
        /** The same length, so that either can be taken off the same way. */
        SMALL("archivist-keep-as-is");

        val box = byteArrayOf(0, 0, 0, (8 + text.length).toByte()) + "free".toByteArray() + text.toByteArray()
    }

    val length = Kind.COMPRESSED.box.size

    fun add(file: File) = file.appendBytes(Kind.COMPRESSED.box)

    /**
     * Marks a video already on the phone, by adding to its end. Needs write permission. Nothing
     * before the end is touched, and a write that fails is cut off again.
     */
    fun add(context: Context, video: Uri, kind: Kind = Kind.COMPRESSED) = end(context, video) { channel ->
        val before = channel.size()
        try {
            val box = java.nio.ByteBuffer.wrap(kind.box)
            while (box.hasRemaining()) channel.write(box, before + box.position())
            channel.force(true)
        } catch (e: Exception) {
            channel.truncate(before)
            throw e
        }
    }

    fun remove(context: Context, video: Uri) = end(context, video) { it.truncate(it.size() - length) }

    private fun end(context: Context, video: Uri, change: (java.nio.channels.FileChannel) -> Unit) {
        context.contentResolver.openFileDescriptor(video, "rw")!!.use { descriptor ->
            java.io.FileOutputStream(descriptor.fileDescriptor).channel.use(change)
        }
    }

    /**
     * Whether a note can go after the end without changing how the file is read. It must be made of
     * whole boxes, none of them running "to the end of the file", which would take the note in.
     * Samsung's cameras keep details of their own that are found from the very end, so those files
     * are left as they are.
     */
    fun fits(context: Context, video: Uri): Boolean = read(context, video) { channel ->
        var at = 0L
        val size = channel.size()
        while (at + 8 <= size) {
            val head = bytes(channel, at, 8)
            var box = head.getInt(0).toLong() and 0xffffffffL
            if (box == 1L) box = if (at + 16 <= size) bytes(channel, at + 8, 8).getLong(0) else return@read false
            if (box < 8 || box > size - at) return@read false
            at += box
        }
        at == size && size > 4 && String(bytes(channel, size - 4, 4).array()) != "SEFT"
    } == true

    /** What the note at the end says, or null. Also null when the file cannot be read. */
    fun kind(context: Context, video: Uri): Kind? = read(context, video) { channel ->
        if (channel.size() < length) return@read null
        val end = bytes(channel, channel.size() - length, length).array()
        Kind.entries.firstOrNull { it.box.contentEquals(end) }
    }

    fun has(context: Context, video: Uri): Boolean = kind(context, video) != null

    private fun bytes(channel: java.nio.channels.FileChannel, at: Long, count: Int): java.nio.ByteBuffer {
        val buffer = java.nio.ByteBuffer.allocate(count)
        while (buffer.hasRemaining()) check(channel.read(buffer, at + buffer.position()) >= 0)
        return buffer
    }

    private fun <T> read(context: Context, video: Uri, look: (java.nio.channels.FileChannel) -> T): T? = runCatching {
        context.contentResolver.openFileDescriptor(video, "r")!!.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).channel.use(look)
        }
    }.getOrNull()
}
