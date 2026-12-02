package app.vitranslator.phone

import app.vitranslator.phone.card.UvcFormats
import app.vitranslator.phone.card.UvcFormats.Kind
import app.vitranslator.phone.card.UvcFormats.Mode
import app.vitranslator.phone.card.UvcPixels
import app.vitranslator.phone.card.uvcOpenFailed
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** The USB video driver's plain parts: the card's descriptors, the mode chosen, the YUV colours. */
class UvcTest {
    // ---- descriptors, as a capture card's (USB Video Class 1.5)

    private class Desc {
        val out = ByteArrayOutputStream()
        fun add(vararg b: Int) = apply { out.write(byteArrayOf((b.size + 1).toByte(), *b.map { it.toByte() }.toByteArray())) }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun le16(v: Int) = intArrayOf(v and 255, (v shr 8) and 255)
    private fun le32(v: Long) = intArrayOf((v and 255).toInt(), ((v shr 8) and 255).toInt(), ((v shr 16) and 255).toInt(), ((v shr 24) and 255).toInt())

    /** an interface descriptor (after bLength): class, subclass */
    private fun Desc.itf(cls: Int, sub: Int, alt: Int = 0) = add(0x04, 1, alt, 0, cls, sub, 0, 0)

    private fun Desc.mjpegFormat(index: Int, frames: Int) = add(0x24, 0x06, index, frames, 0, 1, 0, 0, 0, 0)

    private fun Desc.rawFormat(index: Int, frames: Int, fourcc: String) =
        add(0x24, 0x04, index, frames, *fourcc.map { it.code }.toIntArray(), 0x00, 0x00, 0x10, 0x00, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71, 16, 1, 0, 0, 0, 0)

    /** a frame descriptor with discrete intervals (100 ns units) */
    private fun Desc.frame(sub: Int, index: Int, w: Int, h: Int, vararg intervals: Long) =
        add(0x24, sub, index, 0, *le16(w), *le16(h), *le32(1), *le32(1), *le32(w * h * 2L), *le32(intervals.first()), intervals.size,
            *intervals.flatMap { le32(it).toList() }.toIntArray())

    private fun Desc.frameContinuous(sub: Int, index: Int, w: Int, h: Int, min: Long, max: Long, step: Long) =
        add(0x24, sub, index, 0, *le16(w), *le16(h), *le32(1), *le32(1), *le32(w * h * 2L), *le32(min), 0, *le32(min), *le32(max), *le32(step))

    /** a card like most HDMI ones: MJPEG up to 1080p60, YUY2 only small or slow */
    private fun card(): ByteArray = Desc()
        .add(0x01, 0x00, 0x02, 0xEF, 0x02, 0x01, 0x40, 0x34, 0x12, 0x78, 0x56, 0x00, 0x01, 1, 2, 3, 1) // device
        .add(0x02, 0x00, 0x00, 2, 1, 0, 0x80, 250) // configuration (its total length isn't read)
        .itf(0x0E, 0x01) // video control
        .add(0x24, 0x01, 0x00, 0x01, 0x30, 0x00) // VC header (any class-specific one there is skipped)
        .itf(0x0E, 0x02) // video streaming
        .add(0x24, 0x01, 2, 0x00, 0x00, 0x81, 0, 0, 0, 0, 0, 0, 0) // VS input header
        .mjpegFormat(1, 3)
        .frame(0x07, 1, 1920, 1080, 166_666, 333_333)
        .frame(0x07, 2, 1280, 720, 166_666, 333_333)
        .frame(0x07, 3, 3840, 2160, 333_333)
        .add(0x24, 0x0D, 1, 1, 4) // colour matching
        .rawFormat(2, 2, "YUY2")
        .frame(0x05, 1, 1920, 1080, 2_000_000) // 5 fps
        .frame(0x05, 2, 1280, 720, 1_000_000) // 10 fps
        .itf(0x0E, 0x02, alt = 1) // an alternate setting (isochronous endpoints), no formats of its own
        .add(0x05, 0x81, 0x05, 0x00, 0x14, 0x01) // endpoint
        .itf(0x01, 0x01) // audio control: the formats end
        .add(0x24, 0x06, 1, 1, 0, 1, 0, 0, 0, 0) // (an audio descriptor that would look like an MJPEG format)
        .bytes()

    @Test
    fun aCardsFormatsAreRead() {
        val f = UvcFormats.parse(card())
        assertEquals(listOf("MJPEG", "YUY2"), f.map { it.name })
        assertEquals(Kind.MJPEG, f[0].kind)
        assertEquals(Kind.YUY2, f[1].kind)
        assertEquals(listOf(1920 to 1080, 1280 to 720, 3840 to 2160), f[0].frames.map { it.width to it.height })
        assertEquals(listOf(60, 30), f[0].frames[0].fps)
        assertEquals(listOf(30), f[0].frames[2].fps)
        assertEquals(listOf(5), f[1].frames[0].fps)
        assertEquals("MJPEG 1920x1080@60,30 1280x720@60,30 3840x2160@30; YUY2 1920x1080@5 1280x720@10", UvcFormats.describe(f))
    }

    @Test
    fun a1080pCardStreams1080p60InMjpeg() {
        val c = UvcFormats.candidates(UvcFormats.parse(card()), big = false)
        // (60 before 30: the smoothest picture first, as a camera app shows it)
        assertEquals(Mode(Kind.MJPEG, 1920, 1080, 60), c[0])
        assertEquals(Mode(Kind.MJPEG, 1920, 1080, 30), c[1])
        // (then MJPEG at 720p before YUY2 at 1080p, which is only 5 fps; 4K, too big, last)
        assertEquals(Mode(Kind.MJPEG, 1280, 720, 60), c[2])
        assertEquals(Mode(Kind.MJPEG, 1280, 720, 30), c[3])
        assertEquals(Mode(Kind.YUY2, 1920, 1080, 5), c[4])
        assertEquals(Mode(Kind.MJPEG, 3840, 2160, 30), c.last())
    }

    @Test
    fun the4kSwitchTakesTheLargest() {
        val c = UvcFormats.candidates(UvcFormats.parse(card()), big = true)
        assertEquals(Mode(Kind.MJPEG, 3840, 2160, 30), c[0])
    }

    @Test
    fun mjpegAt720pAndUpComesFirst() {
        val raw = Desc().itf(0x0E, 0x02)
            .rawFormat(1, 2, "NV12").frame(0x05, 1, 1920, 1080, 333_333).frame(0x05, 2, 640, 480, 333_333)
            .mjpegFormat(2, 2).frame(0x07, 1, 1280, 720, 166_666).frame(0x07, 2, 640, 480, 166_666)
            .bytes()
        val c = UvcFormats.candidates(UvcFormats.parse(raw), big = false)
        assertEquals(
            listOf(Mode(Kind.MJPEG, 1280, 720, 60), Mode(Kind.NV12, 1920, 1080, 30), Mode(Kind.MJPEG, 640, 480, 60), Mode(Kind.NV12, 640, 480, 30)),
            c,
        )
    }

    /** a MACROSILICON MS2109 card's list (USB 2): MJPEG 1080p only at 30, YUY2 large only slow */
    @Test
    fun aMacrosiliconCardStreamsMjpeg1080p() {
        val raw = Desc().itf(0x0E, 0x02)
            .rawFormat(1, 3, "YUY2")
            .frame(0x05, 1, 1920, 1080, 2_000_000)
            .frame(0x05, 2, 1280, 720, 1_000_000)
            .frame(0x05, 3, 640, 480, 333_333)
            .mjpegFormat(2, 3)
            .frame(0x07, 1, 1920, 1080, 333_333, 400_000, 500_000)
            .frame(0x07, 2, 1280, 720, 166_666, 333_333)
            .frame(0x07, 3, 640, 480, 166_666, 333_333)
            .bytes()
        val c = UvcFormats.candidates(UvcFormats.parse(raw), big = false)
        assertEquals(
            listOf(Mode(Kind.MJPEG, 1920, 1080, 30), Mode(Kind.MJPEG, 1920, 1080, 25), Mode(Kind.MJPEG, 1920, 1080, 20), Mode(Kind.MJPEG, 1280, 720, 30), Mode(Kind.MJPEG, 1280, 720, 60)),
            c.take(5),
        )
    }

    @Test
    fun formatsTheAppDoesntReadAreSkipped() {
        val raw = Desc().itf(0x0E, 0x02)
            .add(0x24, 0x13, 1, 1, *IntArray(24)) // H.264
            .frame(0x14, 1, 1920, 1080, 333_333) // (its frame type)
            .rawFormat(2, 1, "UYVY").frame(0x05, 1, 1920, 1080, 333_333)
            .bytes()
        val f = UvcFormats.parse(raw)
        assertEquals(listOf("H.264", "UYVY"), f.map { it.name })
        assertNull(f[0].kind)
        assertNull(f[1].kind)
        assertTrue(UvcFormats.candidates(f, big = false).isEmpty())
    }

    @Test
    fun continuousRatesTake60And30OnTheStep() {
        val raw = Desc().itf(0x0E, 0x02).mjpegFormat(1, 1).frameContinuous(0x07, 1, 1920, 1080, 166_666, 333_333, 166_667).bytes()
        assertEquals(listOf(60, 30), UvcFormats.parse(raw)[0].frames[0].fps)
        // off the step: "the first it has"
        assertEquals(listOf(0), UvcFormats.continuousRates(170_000, 400_000, 7))
        assertEquals(listOf(30), UvcFormats.continuousRates(333_333, 333_333, 0))
        assertTrue(UvcFormats.continuousRates(0, 0, 0).isEmpty())
    }

    @Test
    fun brokenDescriptorsDontThrow() {
        val good = card()
        for (cut in good.indices) UvcFormats.parse(good.copyOf(cut))
        assertTrue(UvcFormats.parse(byteArrayOf(0, 0, 0)).isEmpty())
        // a length running past the end: what came before is kept
        val raw = Desc().itf(0x0E, 0x02).mjpegFormat(1, 1).frame(0x07, 1, 1280, 720, 333_333).bytes() + byteArrayOf(40, 0x24, 0x07)
        assertEquals(1, UvcFormats.parse(raw)[0].frames.size)
    }

    // ---- colours

    private fun rgb(out: ByteArray, i: Int) = Triple(out[i * 4].toInt() and 255, out[i * 4 + 1].toInt() and 255, out[i * 4 + 2].toInt() and 255)

    @Test
    fun yuy2LimitedRangeComesOutFull() {
        // black (16), white (235), then 709 red (Y 63, U 102, V 240)
        val src = byteArrayOf(16, -128, 235.toByte(), -128, 63, 102, 63, 240.toByte())
        val out = UvcPixels.yuy2(src, 4, 1)
        assertEquals(Triple(0, 0, 0), rgb(out, 0))
        assertEquals(Triple(255, 255, 255), rgb(out, 1))
        val red = rgb(out, 2)
        assertTrue("$red", red.first > 250 && red.second < 5 && red.third < 5)
        assertEquals(-1, out[3].toInt())
    }

    @Test
    fun nv12SharesItsColourOverTwoByTwo() {
        // 2x2: Y 16, 235 / 235, 16; one U V pair (grey)
        val src = byteArrayOf(16, 235.toByte(), 235.toByte(), 16, -128, -128)
        val out = UvcPixels.nv12(src, 2, 2)
        assertEquals(listOf(0, 255, 255, 0), (0 until 4).map { rgb(out, it).first })
    }

    // (a MACROSILICON card on 1.3.2: opened, then "Unknown error" from a tagged pointer read as an error)
    @Test
    fun aTaggedPointerIsAGoodHandle() {
        assertFalse(uvcOpenFailed(0xb400007a1c2d3e40uL.toLong()))   // 64-bit Android 11+, heap tag 0xb4
        assertFalse(uvcOpenFailed(0xb3c0a120L.toInt().toLong()))     // 32-bit, from 0x80000000 up
        assertFalse(uvcOpenFailed(0x7a1c2d3e40L))
        assertTrue(uvcOpenFailed(0L))
        assertTrue(uvcOpenFailed(-1L))    // UVC_ERROR_IO
        assertTrue(uvcOpenFailed(-3L))    // ACCESS
        assertTrue(uvcOpenFailed(-99L))   // OTHER
    }
}
