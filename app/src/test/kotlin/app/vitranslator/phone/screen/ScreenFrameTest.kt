package app.vitranslator.phone.screen

import app.vitranslator.phone.core.Core
import app.vitranslator.phone.read.Frame
import app.vitranslator.phone.read.Reader
import app.vitranslator.phone.read.Snapshot
import app.vitranslator.phone.read.StreamOptions
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ScreenFrameTest {
    @Test fun orientationSelectionFollowsActualCaptureSize() {
        assertTrue(ScreenOrientation.AUTO.accepts(1080, 1920))
        assertTrue(ScreenOrientation.AUTO.accepts(1920, 1080))
        assertTrue(ScreenOrientation.PORTRAIT.accepts(1080, 1920))
        assertFalse(ScreenOrientation.PORTRAIT.accepts(1920, 1080))
        assertTrue(ScreenOrientation.LANDSCAPE.accepts(1920, 1080))
        assertFalse(ScreenOrientation.LANDSCAPE.accepts(1080, 1920))
    }

    @Test fun snapshotOwnsItsPixelsAfterTheImageIsReleased() {
        val plane = ByteBuffer.wrap(byteArrayOf(99, 1, 2, 3, 4, 98, 97, 5, 6, 7, 8)).apply { position(1) }
        val snapshot = ScreenFrame(plane, rowStride = 6, width = 1, height = 2).snapshot()
        assertEquals(1, plane.position())
        plane.put(1, 0)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), snapshot.rgba())
    }

    @Test fun identicalGameFramesReachCoreProcessFrameWithTheSamePixelsAndDimensions() {
        val coreDir = System.getenv("VIT_CORE_DIR")
        assumeTrue("Set VIT_CORE_DIR to the pinned native core checkout", !coreDir.isNullOrBlank())
        for (fixture in listOf("map_box.png", "map_index_box.png", "map_plain.png", "map_index_fog.png")) {
            val image = ImageIO.read(File(coreDir, "tests/frames/$fixture"))
            val width = image.width
            val height = image.height
            val packed = ByteArray(width * height * 4)
            image.getRGB(0, 0, width, height, null, 0, width).forEachIndexed { i, argb ->
                packed[4 * i] = (argb shr 16).toByte()
                packed[4 * i + 1] = (argb shr 8).toByte()
                packed[4 * i + 2] = argb.toByte()
                packed[4 * i + 3] = (argb ushr 24).toByte()
            }
            // The reference models an already-normalized stream frame, at the same reader boundary.
            val reference = object : Frame {
                override fun snapshot() = object : Snapshot {
                    override val width = image.width
                    override val height = image.height
                    override fun rgba() = packed
                }
            }
            val stride = width * 4 + 64
            val plane = ByteBuffer.allocateDirect(stride * height)
            for (y in 0 until height) {
                plane.position(y * stride)
                plane.put(packed, y * width * 4, width * 4)
            }
            plane.flip()
            for (threaded in listOf(false, true)) {
                val expected = receive(reference, threaded)
                val actual = receive(ScreenFrame(plane, stride, width, height), threaded)
                assertEquals(fixture, expected.second, actual.second)
                assertEquals(fixture, expected.third, actual.third)
                assertArrayEquals(fixture, expected.first, actual.first)
            }
        }
    }

    private fun receive(frame: Frame, threaded: Boolean): Triple<ByteArray, Int, Int> {
        val received = CompletableFuture<Triple<ByteArray, Int, Int>>()
        val core = Proxy.newProxyInstance(Core::class.java.classLoader, arrayOf(Core::class.java)) { _, method, args ->
            when (method.name) {
                "processFrame" -> {
                    received.complete(Triple(args[0] as ByteArray, args[1] as Int, args[2] as Int))
                    0L
                }
                "noPicture" -> null
                else -> error("Unexpected core call: ${method.name}")
            }
        } as Core
        val reader = Reader(core).apply { options = StreamOptions(threaded = threaded) }
        return try {
            assertTrue(reader.offer(frame))
            received.get(5, TimeUnit.SECONDS)
        } finally {
            reader.close()
        }
    }
}
