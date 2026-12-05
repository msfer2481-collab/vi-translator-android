package app.vitranslator.phone.read

/**
 * A stream's black and white levels, measured on its own frames, and the stretch that puts them where
 * the game pages' colour checks expect them ([TARGET_BLACK], [TARGET_WHITE]).
 *
 * The streams differ: the PS5's Remote Play picture (SDR) carries the game's black and white at the
 * video range's 16 and 235 once more (a fixed stretch was tuned on it); with HDR on, the console
 * tone-maps the picture for the stream itself and the levels move again; the Xbox's WebRTC picture has
 * its own (a stretch tuned on the PS5's loses the map's info boxes on a picture with the game's own
 * levels: the core's page checks on its saved frames). So each frame's
 * darkest and brightest (a few in ten thousand of a sample of its pixels, by luma) are noted, and the
 * stream's black is the darkest of the last [WINDOW_MS], its white the brightest. A frame with a black
 * page or white words moves them at once; a dim scene only after a while without any.
 *
 * Until the stream has shown its own, the console's usual levels ([seedBlack], [seedWhite]) count as
 * one frame's, kept for [SEED_MS].
 *
 * The stretch only ever widens the picture (a black above [TARGET_BLACK] down to it, a white below
 * [TARGET_WHITE] up to it), at most [MAX_GAIN] times; a stream already as wide is left as is.
 * Thread-safe: frames are measured on the reading thread.
 */
class Levels(
    private val seedBlack: Int,
    private val seedWhite: Int,
    private val auto: Boolean = true,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Seen(val at: Long, val black: Int, val white: Int)

    private val seen = ArrayDeque<Seen>()
    private val start = clock()

    /** The black and white the last frame was stretched from, e.g. "16-235" (for the stream line). */
    @Volatile
    var shown = ""
        private set

    /** The stretch as a table, 0..255 → 0..255, for the current black and white (null: none needed). */
    fun table(black: Int, white: Int): ByteArray? {
        val (sb, db) = if (black > TARGET_BLACK) black to TARGET_BLACK else 0 to 0
        val (sw, dw) = if (white < TARGET_WHITE) white to TARGET_WHITE else 255 to 255
        if (sb == db && sw == dw) return null
        val gain = minOf((dw - db).toFloat() / maxOf(sw - sb, 1), MAX_GAIN)
        return ByteArray(256) { v -> Math.round(db + (v - sb) * gain).coerceIn(0, 255).toByte() }
    }

    /** The frame (RGBA, as the video's range gives it) measured, and stretched in place. */
    fun apply(rgba: ByteArray, w: Int, h: Int) {
        val (black, white) = if (auto) measure(rgba, w, h) else seedBlack to seedWhite
        shown = "$black-$white"
        val t = table(black, white) ?: return
        var i = 0
        val n = minOf(rgba.size, w * h * 4)
        while (i < n) {
            rgba[i] = t[rgba[i].toInt() and 255]
            rgba[i + 1] = t[rgba[i + 1].toInt() and 255]
            rgba[i + 2] = t[rgba[i + 2].toInt() and 255]
            i += 4
        }
    }

    /** This frame's darkest and brightest noted; the stream's black and white as they now stand. */
    @Synchronized
    fun measure(rgba: ByteArray, w: Int, h: Int): Pair<Int, Int> {
        val hist = IntArray(256)
        var n = 0
        val step = maxOf(1, minOf(w, h) / 270)
        var y = 0
        while (y < h) {
            var i = y * w * 4
            val end = i + w * 4
            while (i < end && i + 2 < rgba.size) {
                val r = rgba[i].toInt() and 255
                val g = rgba[i + 1].toInt() and 255
                val b = rgba[i + 2].toInt() and 255
                hist[(54 * r + 183 * g + 19 * b) shr 8]++
                n++
                i += 4 * step
            }
            y += step
        }
        val now = clock()
        if (n > 0) {
            val few = maxOf(1, n * FEW / 10_000)
            var black = 0
            var c = 0
            while (black < 255) {
                c += hist[black]
                if (c >= few) break
                black++
            }
            var white = 255
            c = 0
            while (white > 0) {
                c += hist[white]
                if (c >= few) break
                white--
            }
            seen.addLast(Seen(now, black, white))
        }
        while (seen.isNotEmpty() && now - seen.first().at > WINDOW_MS) seen.removeFirst()
        while (seen.size > MAX_SEEN) seen.removeFirst()
        var black = seen.minOfOrNull { it.black } ?: seedBlack
        var white = seen.maxOfOrNull { it.white } ?: seedWhite
        if (now - start < SEED_MS) {
            black = minOf(black, seedBlack)
            white = maxOf(white, seedWhite)
        }
        // (a frame all one shade says nothing of the range: it must be at least this wide)
        if (white - black < MIN_RANGE) return seedBlack to seedWhite
        return black.coerceAtMost(MAX_BLACK) to white.coerceAtLeast(MIN_WHITE)
    }

    companion object {
        /**
         * Where a stream's black and white are put: the game's own (its screenshots, which the game pages'
         * colour checks are tested on, have 0 and 255; GTA VI's menus have both).
         */
        const val TARGET_BLACK = 0
        const val TARGET_WHITE = 255

        /** How long a frame's darkest and brightest count. */
        const val WINDOW_MS = 90_000L

        /** How long the console's usual levels count before the stream's own replace them. */
        const val SEED_MS = 15_000L

        /** A frame's darkest and brightest: this many in ten thousand of its pixels. */
        private const val FEW = 5
        private const val MAX_SEEN = 2048
        private const val MIN_RANGE = 96
        private const val MAX_BLACK = 64
        private const val MIN_WHITE = 176
        private const val MAX_GAIN = 1.7f

        /**
         * The PS5's Remote Play picture, SDR: the game's black and white come out at the video range's
         * 16 and 235 once more (as the fixed stretch the pages were tuned with took them).
         */
        fun ps5() = Levels(16, 235)

        /** The Xbox's WebRTC picture: assumed the video range's own until its frames say otherwise. */
        fun xbox() = Levels(TARGET_BLACK, TARGET_WHITE)

        /** A composed display may already be full range, or contain a limited-range video layer. */
        fun display() = Levels(16, 235)

        /** A picture left as the video's range gives it. */
        fun none() = Levels(TARGET_BLACK, TARGET_WHITE, auto = false)

        /**
         * A capture card through the camera: the GPU takes the camera's YUV as full range, but the card
         * sends HDMI's video range (16-235), so it's stretched to full once (as the card's USB path does).
         */
        fun card() = Levels(16, 235, auto = false)
    }
}
