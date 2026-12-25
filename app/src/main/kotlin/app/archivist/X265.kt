package app.archivist

import java.nio.ByteBuffer

/** The x265 software encoder (GPL), see app/src/main/cpp. */
object X265 {
    init {
        System.loadLibrary("archivist")
    }

    external fun open(width: Int, height: Int, fps: Int, preset: String, crf: Float, fullRange: Int, primaries: Int, transfer: Int, matrix: Int, depth: Int = 8, tone: Int = 0,
        /** HDR10 only, see [Rules.hdr10]. */
        display: String = "", light: String = "",
    ): Long
    external fun headers(handle: Long): ByteArray
    external fun encode(
        handle: Long, y: ByteBuffer, yRow: Int, yPixel: Int, u: ByteBuffer, uRow: Int, uPixel: Int,
        v: ByteBuffer, vRow: Int, vPixel: Int, left: Int, top: Int, width: Int, height: Int, pts: Long,
    ): ByteArray?
    external fun flush(handle: Long): ByteArray?
    external fun pts(handle: Long): Long
    external fun key(handle: Long): Boolean
    external fun close(handle: Long)
}
