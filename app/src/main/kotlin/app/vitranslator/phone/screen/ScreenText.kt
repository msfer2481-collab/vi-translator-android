package app.vitranslator.phone.screen

import app.vitranslator.phone.core.Word
import java.nio.ByteBuffer
import java.util.zip.CRC32

internal enum class ScreenOrientation {
    AUTO, PORTRAIT, LANDSCAPE;

    fun accepts(width: Int, height: Int): Boolean = when (this) {
        AUTO -> true
        PORTRAIT -> height >= width
        LANDSCAPE -> width >= height
    }
}

internal data class ScreenBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun atDisplay(width: Int, height: Int, offsetX: Int, offsetY: Int) = ScreenBounds(
        left * width - offsetX, top * height - offsetY,
        right * width - offsetX, bottom * height - offsetY,
    )
}

internal data class ScreenLine(val text: String, val bounds: ScreenBounds)

internal fun screenLines(words: List<Word>, width: Int, height: Int): List<ScreenLine> =
    words.asSequence()
        .filter { it.text.isNotBlank() && it.right > it.left && it.bottom > it.top }
        .groupBy { it.line }
        .values.mapNotNull { line ->
            val left = line.minOf { it.left }.coerceIn(0, width)
            val top = line.minOf { it.top }.coerceIn(0, height)
            val right = line.maxOf { it.right }.coerceIn(0, width)
            val bottom = line.maxOf { it.bottom }.coerceIn(0, height)
            if (left >= right || top >= bottom) return@mapNotNull null
            ScreenLine(
                line.joinToString(" ") { it.text.trim() },
                ScreenBounds(left.toFloat() / width, top.toFloat() / height, right.toFloat() / width, bottom.toFloat() / height),
            )
        }

/** Copy RGBA without the ImageReader's row padding and leave the result ready to read. */
internal fun copyScreenPixels(source: ByteBuffer, target: ByteBuffer, rowBytes: Int, stride: Int, rows: Int): Long {
    val rgba = source.duplicate()
    val start = rgba.position()
    val limit = rgba.limit()
    target.clear()
    for (row in 0 until rows) {
        val offset = start + row * stride
        rgba.limit(limit)
        rgba.position(offset)
        rgba.limit(offset + rowBytes)
        target.put(rgba)
    }
    target.flip()
    val checksum = CRC32().apply { update(target) }.value
    target.rewind()
    return checksum
}

internal class ScreenTranslations(private val translate: (String) -> String?) {
    private val cache = LinkedHashMap<String, String>(128, 0.75f, true)

    fun get(text: String, allowTranslation: () -> Boolean = { true }): String? {
        val key = text.trim().replace(WHITESPACE, " ")
        if (key.isEmpty()) return null
        cache[key]?.let { return it }
        if (!allowTranslation()) return null
        val translated = translate(key)?.takeIf(String::isNotBlank) ?: return null
        cache[key] = translated
        if (cache.size > 256) cache.remove(cache.keys.first())
        return translated
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
    }
}
