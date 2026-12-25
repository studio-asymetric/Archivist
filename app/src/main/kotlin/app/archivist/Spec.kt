package app.archivist

/** The effort scale, as named in HandBrake and x265. */
val EFFORTS = listOf("fast", "medium", "slow", "slower")
const val RECOMMENDED_EFFORT = "fast"

/** HandBrake's kind of quality number (RF), as set at "fast". Lower keeps more detail. */
const val RECOMMENDED_QUALITY = 22
val QUALITY_RANGE = 16..28

/**
 * Sizes of video that each have a quality number of their own: the fewer pixels, the more each one
 * matters. [usual] lies inside the range HandBrake's documentation long gave for each size.
 */
enum class Size(val label: String, val usual: Int) {
    UHD("4K", 24), FHD("1080p", 21), HD("720p and smaller", 19);

    companion object {
        fun of(shortSide: Int) = if (shortSide >= 1440) UHD else if (shortSide >= 1000) FHD else HD
    }
}

/** The three choices that are enough for most people, as steps away from each size's usual number. */
enum class Preset(val label: String, val step: Int) { SMALL("Save space", 3), BALANCED("Balanced", 0), BEST("Best quality", -3) }

/**
 * One picture target for everything; effort only changes how long it takes and how small the file
 * gets. The numbers come from measurements: speed on a Pixel 9 (HDR 1080p clip), likeness by SSIM
 * on that clip and six others.
 */
object Tuning {
    /**
     * x265's quality number that reaches the target at this effort. The quality setting moves it.
     * The same number gives a better but larger picture at slower efforts, so they get a higher one.
     * Measured on 13 videos: at these numbers every effort gives the same picture on average
     * (SSIM within 0.2 dB, on the better side).
     */
    fun crf(effort: String) = when (effort) {
        "fast" -> 24f
        "medium" -> 24.5f
        "slow" -> 26f
        else -> 26.5f
    }

    /** File size and working time compared with "fast", at the numbers above. */
    fun sizeAgainstFast(effort: String) = when (effort) {
        "fast" -> 1f
        "medium" -> 0.99f
        "slow" -> 0.93f
        else -> 0.865f
    }

    fun timeAgainstFast(effort: String) = when (effort) {
        "fast", "medium" -> 1f
        "slow" -> 3f
        else -> 13f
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
    val crf: Float,
    /** Target for hardware, given for 1080p60 and scaled per video. */
    val hardwareBitrate: Int,
    val shortSide: Int,
    /** HDR becomes ordinary colours. */
    val sdr: Boolean = false,
    /** The user chose to go ahead despite what [Rules.risk] warned about. */
    val anyway: Boolean = false,
    /** The quality number follows the settings for the size of the video, until work on it starts. */
    val auto: Boolean = false,
) {
    fun encode() = "$software;$effort;$crf;$hardwareBitrate;$shortSide" + (if (sdr) ";sdr" else "") + (if (anyway) ";anyway" else "") + if (auto) ";auto" else ""

    /** For "try again": one clear step up in quality. */
    fun better() = copy(crf = (crf - 3).coerceAtLeast(14f), hardwareBitrate = hardwareBitrate * 3 / 2, auto = false)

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
            return Spec(p[0].toBoolean(), p[1], p[2].toFloat(), p[3].toInt(), p[4].toInt(), "sdr" in p.drop(5), "anyway" in p.drop(5), "auto" in p.drop(5))
        }
    }
}
