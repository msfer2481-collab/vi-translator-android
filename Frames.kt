package app.vitranslator.phone.read

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.Image
import java.nio.ByteBuffer

/** A picture of the game, whatever it came from. */
interface Frame {
    /** The producer copies without stalling its thread ([snapshotLater] is truly asynchronous: GlFrames with a pixel buffer). */
    val async: Boolean get() = false

    /**
     * A copy, taken on the producer's thread while the frame is still there (quick: no
     * conversion); [Snapshot.rgba] then makes the RGBA picture on the reading thread.
     */
    fun snapshot(): Snapshot

    /**
     * The copy for a producer that can make it without waiting (the threaded stream option): [done]
     * gets it, or null when it failed, exactly once, maybe later and on another thread. The frame
     * can be let go once this returns. As [snapshot] for the others.
     */
    fun snapshotLater(done: (Snapshot?) -> Unit) {
        val s = try {
            snapshot()
        } catch (e: RuntimeException) {
            android.util.Log.w("Frame", "copy failed", e)
            null
        }
        done(s)
    }
}

interface Snapshot {
    val width: Int
    val height: Int

    /** The picture as RGBA, 4 bytes a pixel, row after row. */
    fun rgba(): ByteArray

    /** The black and white the picture was stretched from ([Levels.shown]), once [rgba] made it; "" when none. */
    fun levels(): String = ""
}

/** A frame the Xbox player was copied into (ARGB_8888: RGBA in memory). */
class BitmapFrame(private val bitmap: Bitmap) : Frame {
    override fun snapshot(): Snapshot {
        val b = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        return object : Snapshot {
            override val width = b.width
            override val height = b.height
            override fun rgba(): ByteArray {
                val out = ByteBuffer.allocate(b.byteCount)
                b.copyPixelsToBuffer(out)
                b.recycle()
                return out.array()
            }
        }
    }
}

/**
 * A frame from the PS5's video decoder (YUV 4:2:0, as the decoder wrote it into the ImageReader).
 * The planes are copied as they are; the colours are converted later, off the decoder's way.
 */
class YuvFrame(private val image: Image, private val levels: Levels = Levels.ps5()) : Frame {
    override fun snapshot(): Snapshot {
        // (the decoder's buffers may be a little bigger than the picture, 1088 rows for 1080: its crop is the picture)
        val pic = image.cropRect.takeIf { !it.isEmpty } ?: Rect(0, 0, image.width, image.height)
        val p = image.planes
        return YuvSnapshot(
            pic,
            bytes(p[0].buffer), p[0].rowStride, p[0].pixelStride,
            bytes(p[1].buffer), bytes(p[2].buffer), p[1].rowStride, p[1].pixelStride,
            levels,
        )
    }

    private fun bytes(b: ByteBuffer): ByteArray {
        val d = b.duplicate()
        d.rewind()
        return ByteArray(d.remaining()).also { d.get(it) }
    }
}

class YuvSnapshot(
    private val pic: Rect,
    private val y: ByteArray,
    private val yRow: Int,
    private val yPix: Int,
    private val u: ByteArray,
    private val v: ByteArray,
    private val cRow: Int,
    private val cPix: Int,
    private val levels: Levels,
) : Snapshot {
    override val width get() = pic.width()
    override val height get() = pic.height()

    /**
     * BT.709 limited range (an HD stream's) to RGBA, then the stream's own black and white stretched
     * to the HDMI picture's ([Levels]: the game pages' colour checks are tuned on that picture).
     */
    override fun rgba(): ByteArray {
        val w = width
        val h = height
        val out = ByteArray(w * h * 4)
        var i = 0
        for (row in pic.top until pic.top + h) {
            val yBase = row * yRow
            val cBase = (row shr 1) * cRow
            for (col in pic.left until pic.left + w) {
                val ci = cBase + (col shr 1) * cPix
                pixel(out, i, y[yBase + col * yPix].toInt() and 255, u[ci].toInt() and 255, v[ci].toInt() and 255)
                i += 4
            }
        }
        levels.apply(out, w, h)
        return out
    }

    override fun levels() = levels.shown

    companion object {
        /** One pixel's Y, U, V (0..255) as RGBA at out[i]: BT.709, limited range (16-235) to full. */
        @Suppress("NOTHING_TO_INLINE")
        inline fun pixel(out: ByteArray, i: Int, y: Int, u: Int, v: Int) {
            val uu = u - 128
            val vv = v - 128
            // (fixed point, x1024, rounded)
            val c = 1192 * (y - 16).coerceAtLeast(0) + 512
            out[i] = ((c + 1836 * vv) shr 10).coerceIn(0, 255).toByte()
            out[i + 1] = ((c - 218 * uu - 546 * vv) shr 10).coerceIn(0, 255).toByte()
            out[i + 2] = ((c + 2163 * uu) shr 10).coerceIn(0, 255).toByte()
            out[i + 3] = -1
        }
    }
}

/**
 * A picture of the phone's own screen (MediaProjection's ImageReader, RGBA_8888). The copy is made only when the
 * Reader takes the frame (about 4 a second, in [snapshot], while the image is still open): the screen gives
 * 60 or more frames a second, and copying each would load the phone for nothing.
 */
class ScreenFrame(private val img: Image) : Frame {
    override fun snapshot(): Snapshot {
        val w = img.width
        val h = img.height
        val plane = img.planes[0]
        val row = w * 4
        val stride = plane.rowStride
        val src = plane.buffer
        val out = ByteArray(row * h)
        if (stride == row) {
            src.rewind()
            src.get(out, 0, minOf(out.size, src.remaining()))
        } else {
            for (y in 0 until h) {
                src.position(y * stride)
                src.get(out, y * row, row)
            }
        }
        return object : Snapshot {
            override val width = w
            override val height = h
            override fun rgba() = out
        }
    }
}
