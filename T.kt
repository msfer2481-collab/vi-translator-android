package app.vitranslator.phone.ui

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.Locale

/**
 * The interface's words, as the desktop app's: each phrase is looked up by its English text in the
 * shared core's dictionaries (uiPhrases: the desktop's, then the phone apps' and this app's own, all
 * kept in vi-translator-client-core); a phrase missing from them stays English. {name} placeholders
 * are filled from [vars]. A build without the core's library speaks English.
 */
object T {
    data class UiLang(val code: String, val name: String, val rtl: Boolean)

    var langs: List<UiLang> = listOf(UiLang("en", "English", false))
        private set

    /** the interface language in use */
    var code = "en"
        private set

    val rtl get() = langs.firstOrNull { it.code == code }?.rtl ?: false

    private var dict: Map<String, String> = emptyMap()

    fun load(@Suppress("UNUSED_PARAMETER") ctx: Context, wanted: String) {
        if (langs.size == 1) langs = readLangs()
        code = langs.firstOrNull { it.code == wanted }?.code ?: "en"
        dict = if (code == "en") emptyMap() else read(code)
    }

    /** The interface language for a phone whose own language is [locale] (the desktop's choice for a new install). */
    fun fromLocale(locale: Locale): String {
        val tag = locale.toLanguageTag()
        val exact = langs.firstOrNull { it.code.equals(tag, true) }
        if (exact != null) return exact.code
        return when (locale.language) {
            "zh" -> if (tag.contains("Hant") || locale.country in listOf("TW", "HK", "MO")) "zh-Hant" else "zh-Hans"
            "es" -> if (locale.country == "ES") "es-ES" else "es-MX"
            "pt" -> "pt-BR"
            "in" -> "id"
            "tl" -> "fil"
            else -> langs.firstOrNull { it.code == locale.language }?.code ?: "en"
        }
    }

    operator fun invoke(en: String, vararg vars: Pair<String, Any?>): String {
        var s = dict[en] ?: en
        for ((k, v) in vars) s = s.replace("{$k}", v.toString())
        return s
    }

    /** [ar] when the interface is Arabic, else [en] looked up as usual (for this app's own new phrases, missing from the core's dictionaries). */
    fun bi(en: String, ar: String): String = if (code == "ar") ar else invoke(en)

    // (Throwable: UnsatisfiedLinkError in a build without the core's library)
    private fun readLangs(): List<UiLang> = try {
        app.vitranslator.core.uiLanguages().map { UiLang(it.code, it.name, it.rtl) }.ifEmpty { langs }
    } catch (e: Throwable) {
        Log.w("T", "no interface languages from the core: $e")
        listOf(UiLang("en", "English", false))
    }

    private fun read(code: String): Map<String, String> = try {
        val o = JSONObject(app.vitranslator.core.uiPhrases(code, "android"))
        o.keys().asSequence().associateWith { o.getString(it) }
    } catch (e: Throwable) {
        emptyMap()
    }
}
