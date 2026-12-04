package app.vitranslator.phone.screen

import app.vitranslator.phone.core.Word
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTextTest {
    @Test fun groupsWordsByLineAndClipsBoundsToCapturedFrame() {
        val lines = screenLines(listOf(
            Word("Open", -4, 20, 28, 40, 0),
            Word("map", 32, 21, 56, 42, 0),
            Word("Continue", 70, 50, 110, 100, 1),
            Word("outside", 105, 0, 110, 10, 2),
            Word(" ", 0, 0, 5, 5, 3),
        ), 100, 100)

        assertEquals(listOf(
            ScreenLine("Open map", ScreenBounds(0f, 0.2f, 0.56f, 0.42f)),
            ScreenLine("Continue", ScreenBounds(0.7f, 0.5f, 1f, 1f)),
        ), lines)
    }

    @Test fun scalesCoordinatesAndCompensatesForOverlayWindowOrigin() {
        val bounds = ScreenBounds(0.25f, 0.125f, 0.5f, 0.25f)
        assertEquals(ScreenBounds(100f, 90f, 200f, 190f), bounds.atDisplay(400, 800, 0, 10))
        assertEquals(ScreenBounds(190f, 50f, 390f, 100f), bounds.atDisplay(800, 400, 10, 0))
    }

    @Test fun orientationSelectionFollowsActualCaptureSize() {
        assertTrue(ScreenOrientation.AUTO.accepts(1080, 1920))
        assertTrue(ScreenOrientation.AUTO.accepts(1920, 1080))
        assertTrue(ScreenOrientation.PORTRAIT.accepts(1080, 1920))
        assertFalse(ScreenOrientation.PORTRAIT.accepts(1920, 1080))
        assertTrue(ScreenOrientation.LANDSCAPE.accepts(1920, 1080))
        assertFalse(ScreenOrientation.LANDSCAPE.accepts(1080, 1920))
    }

    @Test fun retriesUnavailableTranslationsAndReusesSuccessfulResultsAcrossPositions() {
        val requested = mutableListOf<String>()
        val cache = ScreenTranslations { text ->
            requested += text
            if (requested.size == 1) null else "افتح الخريطة"
        }
        assertNull(cache.get("Open map"))
        assertEquals("افتح الخريطة", cache.get("Open  map"))
        assertEquals("افتح الخريطة", cache.get(" Open map "))
        assertEquals(listOf("Open map", "Open map"), requested)
    }

    @Test fun aFrameCanDeferNewLookupsWithoutLosingCachedLines() {
        val cache = ScreenTranslations { "ترجمة" }
        assertEquals("ترجمة", cache.get("Play"))
        assertEquals("ترجمة", cache.get("Play") { false })
        assertNull(cache.get("Continue") { false })
        assertEquals("ترجمة", cache.get("Continue"))
    }

    @Test fun paddedRowsProduceTheSamePixelsAndFingerprintAsPackedRows() {
        val packed = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val padded = ByteBuffer.wrap(byteArrayOf(99, 1, 2, 3, 4, 98, 97, 5, 6, 7, 8)).apply { position(1) }
        val target = ByteBuffer.allocate(packed.size)

        val fingerprint = copyScreenPixels(padded, target, rowBytes = 4, stride = 6, rows = 2)

        assertArrayEquals(packed, ByteArray(packed.size).also(target::get))
        assertEquals(1, padded.position())
        assertEquals(fingerprint, copyScreenPixels(ByteBuffer.wrap(packed), target, rowBytes = 4, stride = 4, rows = 2))
    }

    @Test fun evictsOldTranslationsAndRetainsRecentlyUsedOnes() {
        val requested = mutableListOf<String>()
        val cache = ScreenTranslations { text -> requested += text; text }
        repeat(256) { cache.get("Line $it") }
        cache.get("Line 0")
        cache.get("New line")
        cache.get("Line 0")
        cache.get("Line 1")
        assertEquals(258, requested.size)
        assertEquals("Line 1", requested.last())
    }
}
