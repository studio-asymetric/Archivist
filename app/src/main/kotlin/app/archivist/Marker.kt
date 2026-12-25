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

    fun add(file: File) = file.appendBytes(BOX)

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
