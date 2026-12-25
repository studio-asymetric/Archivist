package app.archivist

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream

/**
 * Says of a video file that Archivist made it, so that after a new install or on a new phone it is
 * not compressed a second time. It is an MP4 "free" box at the very end, which players pass over.
 */
object Marker {
    private val TEXT = "archivist-compressed".toByteArray()
    private val BOX = byteArrayOf(0, 0, 0, (8 + TEXT.size).toByte()) + "free".toByteArray() + TEXT
    val length = BOX.size

    fun add(file: File) = file.appendBytes(BOX)

    /**
     * Marks a video already on the phone, by adding to its end. Needs write permission. Nothing
     * before the end is touched, and a write that fails is cut off again.
     */
    fun add(context: Context, video: Uri) = end(context, video) { channel ->
        val before = channel.size()
        try {
            val box = java.nio.ByteBuffer.wrap(BOX)
            while (box.hasRemaining()) channel.write(box, before + box.position())
            channel.force(true)
        } catch (e: Exception) {
            channel.truncate(before)
            throw e
        }
    }

    fun remove(context: Context, video: Uri) = end(context, video) { it.truncate(it.size() - BOX.size) }

    private fun end(context: Context, video: Uri, change: (java.nio.channels.FileChannel) -> Unit) {
        context.contentResolver.openFileDescriptor(video, "rw")!!.use { descriptor ->
            java.io.FileOutputStream(descriptor.fileDescriptor).channel.use(change)
        }
    }

    /** False also when the file cannot be read. */
    fun has(context: Context, video: Uri): Boolean = runCatching {
        context.contentResolver.openFileDescriptor(video, "r")!!.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
                if (channel.size() < BOX.size) return false
                val end = java.nio.ByteBuffer.allocate(BOX.size)
                channel.position(channel.size() - BOX.size)
                while (end.hasRemaining() && channel.read(end) >= 0) Unit
                end.array().contentEquals(BOX)
            }
        }
    }.getOrDefault(false)
}
