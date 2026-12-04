package app.vitranslator.phone.screen

import java.nio.ByteBuffer
import kotlin.math.abs

internal data class ScreenViewport(val left: Int, val top: Int, val width: Int, val height: Int) {
    companion object {
        /** Find the video inside a task, including uneven bars and occasional controls in the margins. */
        fun detect(pixels: ByteBuffer, stride: Int, width: Int, height: Int): ScreenViewport? {
            val full = ScreenViewport(0, 0, width, height)
            if (width < 32 || height < 32) return full
            val offset = pixels.position()
            fun dark(x: Int, y: Int): Boolean {
                val p = offset + y * stride + x * 4
                val r = pixels.get(p).toInt() and 255
                val g = pixels.get(p + 1).toInt() and 255
                val b = pixels.get(p + 2).toInt() and 255
                return maxOf(r, g, b) <= 32 && maxOf(r, g, b) - minOf(r, g, b) <= 8
            }
            if ((1..5).all { y -> (1..7).all { x -> dark(x * width / 8, y * height / 6) } }) return null
            if (abs(width * 9 - height * 16) <= 16 * 4) return full

            fun edge(horizontal: Boolean, reverse: Boolean): Int {
                val along = if (horizontal) width else height
                val across = if (horizontal) height else width
                fun hasPicture(distance: Int): Boolean {
                    val axis = if (reverse) along - 1 - distance else distance
                    return (1..19).count {
                        val cross = it * across / 20
                        if (horizontal) !dark(axis, cross) else !dark(cross, axis)
                    } > 4
                }
                if (hasPicture(1)) return 0
                var distance = 2
                while (distance < along * 3 / 4) {
                    if (hasPicture(distance) && hasPicture(distance + 2)) {
                        for (d in (distance - 2).coerceAtLeast(0)..distance) {
                            if (hasPicture(d)) return d
                        }
                    }
                    distance += 3
                }
                return 0
            }

            val left = edge(true, false)
            val top = edge(false, false)
            val croppedWidth = width - left - edge(true, true)
            val croppedHeight = height - top - edge(false, true)
            if (croppedWidth <= 0 || croppedHeight <= 0) return full
            val error = abs(croppedWidth * 9 - croppedHeight * 16)
            if (error > maxOf(64, croppedHeight * 16 / 50)) return full
            if (width - croppedWidth < 8 && height - croppedHeight < 8) return full
            return ScreenViewport(left, top, croppedWidth, croppedHeight)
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
