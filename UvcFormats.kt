package app.vitranslator.phone.card

/**
 * What a USB video (UVC) capture card can send, read from its USB descriptors (as Android's
 * UsbDeviceConnection.rawDescriptors gives them: the device's, then its configurations'), and the
 * mode the app asks for: plain Kotlin, so it is tested without a card (UvcTest).
 *
 * Only the formats the app reads: MJPEG (decoded by Android) and uncompressed YUY2 and NV12. A
 * card's frame rates are frame intervals in 100 ns units; libuvc matches a discrete one when
 * 10,000,000 / interval (an integer division, so 59.94 is 59) is the rate asked for.
 */
object UvcFormats {
    /** the formats the app reads; the codes are the native side's (uvc-jni.c FMT_*) */
    enum class Kind(val code: Int) { MJPEG(1), YUY2(2), NV12(3) }

    /** one picture size of a format, with its frame rates (fps, as libuvc counts them) */
    data class Frame(val width: Int, val height: Int, val fps: List<Int>) {
        val area get() = width.toLong() * height
    }

    /** a format the card has: [kind] null for one the app doesn't read (H.264, other raw ones), [name] for the log */
    data class Format(val kind: Kind?, val name: String, val frames: List<Frame>)

    /** a mode to ask the card for; fps 0 is "the first rate it has for that size" (libuvc) */
    data class Mode(val kind: Kind, val width: Int, val height: Int, val fps: Int) {
        override fun toString() = "$kind ${width}x$height@${if (fps == 0) "any" else fps.toString()}"
    }

    // USB descriptor types and UVC's (USB Video Class 1.5, section 3)
    private const val DT_INTERFACE = 0x04
    private const val CS_INTERFACE = 0x24
    private const val CLASS_VIDEO = 0x0E
    private const val SUBCLASS_STREAMING = 0x02
    private const val VS_FORMAT_UNCOMPRESSED = 0x04
    private const val VS_FRAME_UNCOMPRESSED = 0x05
    private const val VS_FORMAT_MJPEG = 0x06
    private const val VS_FRAME_MJPEG = 0x07

    /** the rates the app can ask for in a card's continuous range (a card's own odd rates are taken when they're all it has; [rateScore] orders them) */
    private val WANTED_FPS = listOf(60, 30)

    /**
     * The video streaming formats in [raw], in the card's order. Anything malformed ends the reading
     * there (what was read is kept): a descriptor is never trusted past its own length.
     */
    fun parse(raw: ByteArray): List<Format> {
        val out = ArrayList<Format>()
        var streaming = false
        var kind: Kind? = null
        var name = ""
        var frames = ArrayList<Frame>()
        var open = false
        fun close() {
            if (open) out.add(Format(kind, name, frames))
            open = false
        }
        var i = 0
        while (i + 2 <= raw.size) {
            val len = u8(raw, i)
            if (len < 2 || i + len > raw.size) break
            val type = u8(raw, i + 1)
            if (type == DT_INTERFACE && len >= 9) {
                // (a new interface: the video streaming one's formats follow it, alternate settings included)
                val cls = u8(raw, i + 5)
                val sub = u8(raw, i + 6)
                val now = cls == CLASS_VIDEO && sub == SUBCLASS_STREAMING
                if (!now) close()
                streaming = now
            } else if (type == CS_INTERFACE && streaming && len >= 3) {
                when (u8(raw, i + 2)) {
                    VS_FORMAT_UNCOMPRESSED -> if (len >= 21) {
                        close()
                        val fourcc = String(CharArray(4) { (raw[i + 5 + it].toInt() and 255).toChar() })
                        kind = when (fourcc) {
                            "YUY2" -> Kind.YUY2
                            "NV12" -> Kind.NV12
                            else -> null
                        }
                        name = fourcc.trim { it <= ' ' || it.code > 126 }.ifEmpty { "raw" }
                        frames = ArrayList()
                        open = true
                    }
                    VS_FORMAT_MJPEG -> if (len >= 11) {
                        close()
                        kind = Kind.MJPEG
                        name = "MJPEG"
                        frames = ArrayList()
                        open = true
                    }
                    VS_FRAME_UNCOMPRESSED, VS_FRAME_MJPEG -> if (open && len >= 26) frame(raw, i, len)?.let { frames.add(it) }
                    else -> {
                        // (another format, e.g. H.264 or frame-based: its frames aren't this format's)
                        val sub = u8(raw, i + 2)
                        if (sub == 0x10 || sub == 0x13 || sub == 0x0C) {
                            close()
                            kind = null
                            name = if (sub == 0x13) "H.264" else "other"
                            frames = ArrayList()
                            open = true
                        }
                    }
                }
            }
            i += len
        }
        close()
        return out
    }

    /** a frame descriptor (UVC 1.5 3.9.2.2 / MJPEG 3.1.2): its size and rates */
    private fun frame(raw: ByteArray, i: Int, len: Int): Frame? {
        val w = u16(raw, i + 5)
        val h = u16(raw, i + 7)
        if (w <= 0 || h <= 0) return null
        val n = u8(raw, i + 25)
        val fps = if (n == 0) {
            // continuous: min, max, step
            if (len < 38) return null
            continuousRates(u32(raw, i + 26), u32(raw, i + 30), u32(raw, i + 34))
        } else {
            if (len < 26 + 4 * n) return null
            (0 until n).map { u32(raw, i + 26 + 4 * it) }.filter { it > 0 }.map { (10_000_000L / it).toInt() }
        }
        return Frame(w, h, fps.distinct())
    }

    /**
     * The rates libuvc accepts from a continuous range: 60 and 30 when the range has them on its
     * step, else 0 ("the first it has", its fastest).
     */
    fun continuousRates(min: Long, max: Long, step: Long): List<Int> {
        if (min <= 0 || max < min) return emptyList()
        val ok = WANTED_FPS.filter { f ->
            val iv = 10_000_000L / f
            val off = iv - min
            iv in min..max && (off == 0L || (step > 0 && off % step == 0L))
        }
        return ok.ifEmpty { listOf(0) }
    }

    /**
     * The modes to try, best first (the next is tried when one doesn't start or sends nothing).
     * First MJPEG from 1280x720 up to 1920x1080 (or with [big] up to 3840x2160), what cards send at
     * full rate over any USB link and what other USB camera apps read them with (MJPEG 1920x1080,
     * then 1280x720); then the uncompressed ones in that range at 25 fps or more (they need a fast
     * USB link); then the rest. In each: the largest picture (larger than the limit counts less),
     * then MJPEG, then the rate ([rateScore]: 30 before 60). Up to [most].
     */
    fun candidates(formats: List<Format>, big: Boolean, most: Int = 8): List<Mode> {
        val limit = if (big) 3840L * 2160 else 1920L * 1080
        val modes = ArrayList<Pair<Mode, Long>>()
        for (f in formats) {
            val kind = f.kind ?: continue
            for (fr in f.frames) {
                val sizeScore = if (fr.area <= limit) fr.area else limit - (fr.area - limit) / 4
                for (fps in fr.fps.ifEmpty { listOf(0) }) {
                    val rate = if (fps == 0) 30 else fps
                    val kindScore = if (kind == Kind.MJPEG) 2 else 1
                    val inRange = fr.area in MIN_AREA..limit
                    val tier = when {
                        inRange && kind == Kind.MJPEG -> 2
                        inRange && rate >= 25 -> 1
                        else -> 0
                    }
                    // (at the same size: MJPEG, then the rate)
                    modes.add(Mode(kind, fr.width, fr.height, fps) to (tier * TIER + sizeScore * 1000 + kindScore * 300L + rateScore(rate)))
                }
            }
        }
        return modes.sortedByDescending { it.second }.map { it.first }.distinct().take(most)
    }

    /**
     * How good a frame rate is for the app (higher first; under 300 so it never outweighs a size or MJPEG):
     * 30 (25 to 30) first, then up to 60, then slower ones. The preview shows at most 30 frames a
     * second and the reading takes about 4, so 60 only doubles what crosses the USB link and what
     * the phone takes in, and over a USB 2 link the card squeezes each JPEG harder to fit twice the
     * frames, which blurs the subtitles the app reads.
     */
    private fun rateScore(fps: Int): Int = when {
        // (the smoothest picture first, as a camera app shows it: 60, then 50, then 30)
        fps in 50..60 -> 250 + fps
        fps in 25..30 -> 200 + fps
        fps > 30 -> 100 + fps.coerceAtMost(60)
        else -> fps
    }

    /** 1280x720: smaller pictures are tried last */
    private const val MIN_AREA = 1280L * 720

    /** (above any size score: 8K's area times 1000, and the rate) */
    private const val TIER = 1_000_000_000_000_000L

    /** the card's formats in a line, for the log and a report ("MJPEG 1920x1080@60,30 ...; YUY2 ...") */
    fun describe(formats: List<Format>): String = formats.joinToString("; ") { f ->
        f.name + " " + f.frames.joinToString(" ") { "${it.width}x${it.height}@${it.fps.joinToString(",")}" }
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 255
    private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
    private fun u32(b: ByteArray, i: Int): Long = (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)
}
