package app.archivist

import android.content.Context
import android.net.Uri
import androidx.media3.container.MdtaMetadataEntry
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * The named tags a camera writes into an MP4 (maker, model, capture frame rate). Android's own
 * reader does not hand them out, so they are read straight from the file and written again.
 */
object Tags {
    private const val TEXT = 1
    private const val FLOAT = 23

    fun read(context: Context, uri: Uri): List<MdtaMetadataEntry> = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
            FileInputStream(fd.fileDescriptor).use { read(it.channel) }
        }
    }.getOrDefault(emptyList())

    private fun read(file: FileChannel): List<MdtaMetadataEntry> {
        val moov = children(file, 0, file.size()).firstOrNull { it.type == "moov" } ?: return emptyList()
        val meta = children(file, moov.start, moov.end).firstOrNull { it.type == "meta" } ?: return emptyList()
        if (meta.end - meta.start !in 8..65_536) return emptyList()
        val data = bytes(file, meta.start, (meta.end - meta.start).toInt())
        // Some writers put a version number in front of the boxes inside, others do not.
        val from = if (data.getInt(0) == 0) 4 else 0
        val boxes = boxes(data, from, data.limit())
        val keys = boxes["keys"]?.let { (start, _) ->
            var at = start + 8
            List(data.getInt(start + 4)) {
                val size = data.getInt(at)
                String(data.array(), at + 8, size - 8).also { at += size }
            }
        } ?: return emptyList()
        val (start, end) = boxes["ilst"] ?: return emptyList()
        val found = mutableListOf<MdtaMetadataEntry>()
        var at = start
        while (at + 24 <= end) {
            val size = data.getInt(at)
            val key = keys.getOrNull(data.getInt(at + 4) - 1)
            val length = data.getInt(at + 8) - 16
            val type = data.getInt(at + 16)
            if (key != null && (type == TEXT || type == FLOAT) && length >= 0 && at + 24 + length <= end) {
                found += MdtaMetadataEntry(key, data.array().copyOfRange(at + 24, at + 24 + length), type)
            }
            if (size < 8) break
            at += size
        }
        return found
    }

    private class Box(val type: String, val start: Long, val end: Long)

    private fun children(file: FileChannel, from: Long, to: Long): Sequence<Box> = sequence {
        var at = from
        while (at + 8 <= to) {
            val head = bytes(file, at, 8)
            var size = head.getInt(0).toLong() and 0xffffffffL
            val type = String(head.array(), 4, 4, Charsets.ISO_8859_1)
            var header = 8L
            if (size == 1L) {
                size = bytes(file, at + 8, 8).getLong(0)
                header = 16
            }
            if (size == 0L) size = to - at
            if (size < header) break
            yield(Box(type, at + header, at + size))
            at += size
        }
    }

    private fun bytes(file: FileChannel, at: Long, count: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(count)
        while (buffer.hasRemaining()) check(file.read(buffer, at + buffer.position()) >= 0)
        return buffer
    }

    /** Where the contents of each box between [from] and [to] begin and end. */
    private fun boxes(data: ByteBuffer, from: Int, to: Int): Map<String, Pair<Int, Int>> {
        val found = mutableMapOf<String, Pair<Int, Int>>()
        var at = from
        while (at + 8 <= to) {
            val size = data.getInt(at)
            if (size < 8 || at + size > to) break
            found[String(data.array(), at + 4, 4, Charsets.ISO_8859_1)] = at + 8 to at + size
            at += size
        }
        return found
    }
}
