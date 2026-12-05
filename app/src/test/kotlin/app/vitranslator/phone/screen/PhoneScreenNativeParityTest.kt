package app.vitranslator.phone.screen

import app.vitranslator.core.Engine
import app.vitranslator.core.EngineListener
import app.vitranslator.core.OcrWord
import app.vitranslator.core.TextRecognizer
import app.vitranslator.core.TranslatedLine
import app.vitranslator.phone.read.Levels
import app.vitranslator.phone.read.Snapshot
import java.io.File
import java.net.Proxy
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** Opt in with VIT_CORE_DIR and VIT_HOST_CORE_LIBRARY (the pinned Linux UniFFI library). Needs Tesseract. */
class PhoneScreenNativeParityTest {
    @Test fun anInsetPhoneCaptureProducesTheSameArabicMenuAndMissionAsTheConsolePicture() {
        val source = System.getenv("VIT_CORE_DIR")
        val library = System.getenv("VIT_HOST_CORE_LIBRARY")
        assumeNotNull(source, library)
        System.setProperty("uniffi.component.vi_translator_ffi.libraryOverride", checkNotNull(library))
        val recognizer = FixtureRecognizer()

        for ((file, english, arabic) in listOf(
            Triple("map_box.png", "MAP", "الخريطة"),
            Triple("map_index_box.png", "Steal Vehicles for Moses", "سرقة مركبات لموزس"),
        )) {
            val image = ImageIO.read(File(source, "tests/frames/$file"))
            val width = image.width
            val height = image.height
            val packed = ByteArray(width * height * 4)
            image.getRGB(0, 0, width, height, null, 0, width).forEachIndexed { index, argb ->
                packed[4 * index] = (argb shr 16).toByte()
                packed[4 * index + 1] = (argb shr 8).toByte()
                packed[4 * index + 2] = argb.toByte()
                packed[4 * index + 3] = -1
            }
            // The selected task and the game are both 16:9. The task includes a border, as when
            // the video is inset by the streaming app. The old 16:9 early exit kept that border.
            val taskWidth = width + 320
            val taskHeight = height + 180
            val stride = taskWidth * 4 + 64
            val plane = ByteBuffer.allocate(stride * taskHeight)
            for (y in 0 until height) {
                plane.position((y + 90) * stride + 160 * 4)
                plane.put(packed, y * width * 4, width * 4)
            }
            plane.clear()
            val region = checkNotNull(ScreenViewport.detect(plane, stride, taskWidth, taskHeight))
            assertEquals(file, ScreenViewport(160, 90, width, height), region)
            val console = ScreenFrame(ByteBuffer.wrap(packed), width * 4, width, height, levels = Levels.ps5())
            val phone = ScreenFrame(plane, stride, region.width, region.height, region.left, region.top, Levels.display())
            val before = ScreenFrame(plane, stride, taskWidth, taskHeight, levels = Levels.none())

            val expected = viewerOutput(console, recognizer, english, arabic)
            val actual = viewerOutput(phone, recognizer, english, arabic)
            assertTrue("No Arabic result for $english on the reference source", expected.isNotEmpty())
            assertEquals("Arabic viewer state for $english", expected, actual)
            if (file == "map_box.png") {
                assertFalse(
                    "The untranslated task border should reproduce the previous failure",
                    viewerOutput(before, recognizer, english, arabic).isNotEmpty(),
                )
            }
        }
    }

    private fun viewerOutput(frame: Snapshot, recognizer: TextRecognizer, english: String, arabic: String): List<String> {
        val dir = Files.createTempDirectory("phone-parity").toFile()
        try {
            Engine(dir.absolutePath, dir.absolutePath, recognizer, SilentListener).use { engine ->
                engine.prepare("gta6", "ar")
                engine.updateConfig("""{"engine":"memory"}""")
                engine.startTvServer(0u)
                try {
                    val url = URI(checkNotNull(engine.localViewerUrl()))
                    assertTrue(get(url).contains("renderScreen"))
                    val json = url.resolve("tv.json?${url.rawQuery}")
                    repeat(5) {
                        engine.processFrame(frame.rgba(), frame.width.toUInt(), frame.height.toUInt())
                        val page = JSONObject(get(json)).optJSONObject("screen") ?: return@repeat
                        val entries = listOfNotNull(page.optJSONArray("labels"), page.optJSONArray("menu"))
                        for (items in entries) for (i in 0 until items.length()) {
                            val item = items.getJSONObject(i)
                            if (item.optString("en") == english && item.optString("ar") == arabic) {
                                val rect = item.getJSONObject("rect")
                                return listOf(page.getString("id"), english, arabic) +
                                    listOf("x", "y", "w", "h").map { rect.getDouble(it).toString() }
                            }
                        }
                    }
                    return emptyList()
                } finally {
                    engine.stopTvServer()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun get(uri: URI): String = uri.toURL().openConnection(Proxy.NO_PROXY).apply {
        connectTimeout = 3000
        readTimeout = 5000
    }.getInputStream().bufferedReader().use { it.readText() }

    private object SilentListener : EngineListener {
        override fun onTranslation(line: TranslatedLine) = Unit
        override fun onScreen(layoutJson: String?) = Unit
        override fun onStatus(message: String) = Unit
        override fun onEvent(name: String, json: String) = Unit
    }

    private class FixtureRecognizer : TextRecognizer {
        private val cache = HashMap<String, List<OcrWord>>()

        override fun maxDimension() = 4000u

        override fun recognize(bgra: ByteArray, width: UInt, height: UInt): List<OcrWord> {
            val gray = ByteArray(bgra.size / 4) { bgra[it * 4] }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(gray)
            val key = "${width}x$height:" + Base64.getEncoder().encodeToString(digest)
            return cache.getOrPut(key) {
                val process = ProcessBuilder("tesseract", "stdin", "stdout", "--psm", "11", "tsv")
                    .redirectError(File("/dev/null"))
                    .apply { environment()["OMP_THREAD_LIMIT"] = "1" }
                    .start()
                process.outputStream.use {
                    it.write("P5\n$width $height\n255\n".toByteArray())
                    it.write(gray)
                }
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.drop(1).mapNotNull { line ->
                        val fields = line.split('\t', limit = 12)
                        if (fields.size != 12 || fields[11].isBlank()) return@mapNotNull null
                        OcrWord(
                            (fields[2].toUInt() * 100u + fields[4].toUInt()), fields[11],
                            fields[6].toDouble(), fields[7].toDouble(), fields[8].toDouble(), fields[9].toDouble(),
                        )
                    }.toList()
                }.also { check(process.waitFor() == 0) { "Tesseract failed" } }
            }
        }
    }
}
