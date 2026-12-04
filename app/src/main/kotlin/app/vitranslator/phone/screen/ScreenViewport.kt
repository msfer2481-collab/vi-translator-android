package app.vitranslator.phone.screen

import java.nio.ByteBuffer
import kotlin.math.abs

internal data class ScreenViewport(val left: Int, val top: Int, val width: Int, val height: Int) {
    companion object {
        /** Recognize symmetric, near-black video bars around a 16:9 stream. Keep native-sized games as-is. */
        fun detect(pixels: ByteBuffer, stride: Int, width: Int, height: Int): ScreenViewport? {
            val full = ScreenViewport(0, 0, width, height)
            val videoWidth = (height * 16 + 4) / 9
            val videoHeight = (width * 9 + 8) / 16
            val horizontal = width > videoWidth
            val margin = if (horizontal) (width - videoWidth) / 2 else (height - videoHeight) / 2
            if (margin < 8) return full
            val offset = pixels.position()
            fun dark(x: Int, y: Int): Boolean {
                val p = offset + y * stride + x * 4
                return (0..2).all { (pixels.get(p + it).toInt() and 255) <= 16 }
            }
            val across = if (horizontal) height else width
            val along = if (horizontal) width else height
            fun darkLine(at: Int): Boolean = (1..15).all {
                val cross = it * across / 16
                if (horizontal) dark(at, cross) else dark(cross, at)
            }
            if (!listOf(1, margin / 2, margin - 3).all { darkLine(it) && darkLine(along - 1 - it) }) return full
            // A fade to black must not be mistaken for a change of viewport.
            if (listOf(margin + 4, along - margin - 5, along / 2).all(::darkLine)) return null
            return if (horizontal) ScreenViewport(margin, 0, videoWidth, height)
            else ScreenViewport(0, margin, width, videoHeight)
        }

        fun containsProbe(pixels: ByteBuffer, stride: Int, width: Int, height: Int): Boolean {
            if (width < 5 || height < 5) return false
            val offset = pixels.position()
            return (-2..2).all { dy ->
                (-2..2).all { dx ->
                    val p = offset + (height / 2 + dy) * stride + (width / 2 + dx) * 4
                    (pixels.get(p).toInt() and 255) >= 200 &&
                        (pixels.get(p + 1).toInt() and 255) <= 90 &&
                        abs((pixels.get(p + 2).toInt() and 255) - 213) <= 55
                }
            }
        }
    }
}
