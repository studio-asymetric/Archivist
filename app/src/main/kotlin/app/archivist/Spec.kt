package app.archivist

/** The five steps of the effort slider, as named in HandBrake and x265. */
val EFFORTS = listOf("fast", "medium", "slow", "slower", "placebo")

/**
 * One picture target for everything; effort only changes how long it takes and how small the file
 * gets. The numbers come from measurements: speed on a Pixel 9 (HDR 1080p clip), likeness by SSIM
 * on that clip and six others.
 */
object Tuning {
    /**
     * x265's quality number that reaches the target at this effort. Never shown to the user.
     * The same number gives a better but larger picture at slow and above, so they get a higher one.
     */
    fun crf(effort: String) = when (effort) {
        "fast", "medium" -> 24
        else -> 26
    }

    /** File size and working time compared with "fast", at the same picture. */
    fun sizeAgainstFast(effort: String) = when (effort) {
        "fast", "medium" -> 1f
        "slow" -> 0.93f
        else -> 0.91f
    }

    fun timeAgainstFast(effort: String) = when (effort) {
        "fast", "medium" -> 1f
        "slow" -> 3f
        "slower" -> 13f
        else -> 40f
    }

    /** The video chip has no effort setting; this bitrate (for 1080p60) reaches about the same picture. */
    const val HARDWARE_BITRATE = 19_000_000
}

/** Short sides offered when resolution is changed. 0 keeps the original. */
val RESOLUTIONS = listOf(0 to "Original", 2160 to "4K", 1440 to "1440p", 1080 to "1080p", 720 to "720p")

/** Everything that decides how one video is compressed. */
data class Spec(
    /** true: x265 on the processor. false: the phone's video chip. */
    val software: Boolean,
    val effort: String,
    /** Quality scale for software: lower is better and larger. */
    val crf: Int,
    /** Target for hardware, given for 1080p60 and scaled per video. */
    val hardwareBitrate: Int,
    val shortSide: Int,
) {
    fun encode() = "$software;$effort;$crf;$hardwareBitrate;$shortSide"

    /** For "try again": one clear step up in quality. */
    fun better() = copy(crf = (crf - 3).coerceAtLeast(14), hardwareBitrate = hardwareBitrate * 3 / 2)

    /** Output size for a source of the given size: standard short sides only, same proportions, never enlarged. */
    fun outputSize(width: Int, height: Int): Pair<Int, Int> {
        val short = minOf(width, height)
        if (shortSide == 0 || shortSide >= short) return width to height
        fun even(v: Int) = (v.toLong() * shortSide / short).toInt() / 2 * 2
        return even(width) to even(height)
    }

    companion object {
        fun decode(text: String): Spec {
            val p = text.split(';')
            return Spec(p[0].toBoolean(), p[1], p[2].toInt(), p[3].toInt(), p[4].toInt())
        }
    }
}
