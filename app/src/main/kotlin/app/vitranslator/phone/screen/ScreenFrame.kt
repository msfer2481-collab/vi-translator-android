package app.vitranslator.phone.screen

import app.vitranslator.phone.read.Frame
import app.vitranslator.phone.read.Snapshot
import java.nio.ByteBuffer

internal enum class ScreenOrientation {
    AUTO, PORTRAIT, LANDSCAPE;

    fun accepts(width: Int, height: Int): Boolean = when (this) {
        AUTO -> true
        PORTRAIT -> height >= width
        LANDSCAPE -> width >= height
    }
}

/** Owns packed RGBA after the ImageReader's plane is released. */
internal class ScreenFrame(
    pixels: ByteBuffer,
    rowStride: Int,
    override val width: Int,
    override val height: Int,
    left: Int = 0,
    top: Int = 0,
) : Frame, Snapshot {
    private val packed = ByteArray(width * height * 4)

    init {
        val rgba = pixels.duplicate()
        val start = rgba.position() + top * rowStride + left * 4
        val limit = rgba.limit()
        val rowBytes = width * 4
        for (row in 0 until height) {
            rgba.limit(limit)
            rgba.position(start + row * rowStride)
            rgba.get(packed, row * rowBytes, rowBytes)
        }
    }

    override fun snapshot(): Snapshot = this
    override fun rgba(): ByteArray = packed
}
