package app.vitranslator.phone.screen

import app.vitranslator.phone.core.Core
import app.vitranslator.phone.read.Frame
import app.vitranslator.phone.read.Levels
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
        val snapshot = ScreenFrame(plane, rowStride = 6, width = 1, height = 2, levels = Levels.none()).snapshot()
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
            val captureWidth = width + 160
            val stride = captureWidth * 4 + 64
            val plane = ByteBuffer.allocateDirect(stride * height)
            for (y in 0 until height) {
                plane.position(y * stride + 80 * 4)
                plane.put(packed, y * width * 4, width * 4)
            }
            plane.clear()
            val viewport = checkNotNull(ScreenViewport.detect(plane, stride, captureWidth, height))
            assertEquals(fixture, ScreenViewport(80, 0, width, height), viewport)
            for (threaded in listOf(false, true)) {
                val expected = receive(reference, threaded)
                val actual = receive(ScreenFrame(plane, stride, viewport.width, viewport.height, viewport.left, viewport.top, Levels.none()), threaded)
                assertEquals(fixture, expected.second, actual.second)
                assertEquals(fixture, expected.third, actual.third)
                assertArrayEquals(fixture, expected.first, actual.first)
            }
        }
    }

    @Test fun gameWithoutSymmetricBarsKeepsItsOriginalDimensions() {
        val width = 960
        val height = 400
        val plane = ByteBuffer.wrap(ByteArray(width * height * 4) { 80 })
        assertEquals(ScreenViewport(0, 0, width, height), ScreenViewport.detect(plane, width * 4, width, height))
    }

    @Test fun portraitCaptureRecoversLandscapeGameAndDoesNotInterpretAFadeAsLayoutChange() {
        val width = 320
        val height = 640
        val stride = width * 4
        val plane = ByteBuffer.allocate(stride * height)
        assertEquals(null, ScreenViewport.detect(plane, stride, width, height))
        for (y in 230 until 410) for (x in 0 until width) plane.put(y * stride + x * 4, 70)
        assertEquals(ScreenViewport(0, 230, 320, 180), ScreenViewport.detect(plane, stride, width, height))
    }

    @Test fun asymmetricGrayMarginsAndTouchControlsDoNotDisplaceTheGame() {
        val width = 440
        val height = 240
        val stride = width * 4
        val rgba = ByteBuffer.allocate(stride * height)
        for (y in 0 until height) for (x in 0 until width) {
            val value: Byte = when {
                x in 24 until 344 && y in 10 until 190 -> 110
                x in 385..412 && y in 40..62 -> 100
                else -> 24
            }
            for (channel in 0..2) rgba.put(y * stride + x * 4 + channel, value)
        }
        assertEquals(ScreenViewport(24, 10, 320, 180), ScreenViewport.detect(rgba, stride, width, height))
    }

    @Test fun sameAspectTaskCanContainInsetGame() {
        val width = 640
        val height = 360
        val plane = ByteBuffer.allocate(width * height * 4)
        for (y in 36 until 324) for (x in 64 until 576) {
            val p = (y * width + x) * 4
            for (channel in 0..2) plane.put(p + channel, 120)
        }
        assertEquals(ScreenViewport(64, 36, 512, 288), ScreenViewport.detect(plane, width * 4, width, height))
    }

    @Test fun capturedVideoUsesTheConsoleLevelsAndKeepsTheSnapshotOnReplay() {
        val plane = ByteBuffer.wrap(byteArrayOf(16, 16, 16, -1, -21, -21, -21, -1))
        val frame = ScreenFrame(plane, 8, 2, 1, levels = Levels.display())
        val first = frame.rgba()
        assertArrayEquals(byteArrayOf(0, 0, 0, -1, -1, -1, -1, -1), first)
        assertTrue(first === frame.rgba())
        assertEquals("16-235", frame.levels())

        val full = byteArrayOf(0, 0, 0, -1, -1, -1, -1, -1)
        val fullRangeFrame = ScreenFrame(ByteBuffer.wrap(full), 8, 2, 1, levels = Levels.display())
        assertArrayEquals(full, fullRangeFrame.rgba())
    }

    @Test fun probeDistinguishesDisplayCompositingFromCleanGameFrames() {
        val plane = ByteBuffer.allocate(24 * 12 * 4)
        repeat(4) { assertFalse(ScreenViewport.containsProbe(plane, 96, 24, 12)) }
        for (y in 4..8) for (x in 10..14) {
            val p = y * 96 + x * 4
            plane.put(p, 240.toByte())
            plane.put(p + 1, 35)
            plane.put(p + 2, 210.toByte())
        }
        assertTrue(ScreenViewport.containsProbe(plane, 96, 24, 12))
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
