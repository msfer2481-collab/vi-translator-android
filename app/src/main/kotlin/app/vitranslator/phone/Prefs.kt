package app.vitranslator.phone

import android.content.Context
import app.vitranslator.phone.screen.ScreenOrientation

/** The user's choices, kept across runs. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    /** "ps5", "xbox", "card" or "phone" ("" until chosen). */
    var console: String
        get() = p.getString("console", "") ?: ""
        set(v) = p.edit().putString("console", v).apply()

    internal var phoneScreenOrientation: ScreenOrientation
        get() = ScreenOrientation.entries.firstOrNull { it.name == p.getString("phone_screen_orientation", null) }
            ?: ScreenOrientation.AUTO
        set(v) = p.edit().putString("phone_screen_orientation", v.name).apply()

    var game: String
        get() = p.getString("game", "gta6") ?: "gta6"
        set(v) = p.edit().putString("game", v).apply()

    /** the language translated into */
    var language: String
        get() = p.getString("language", "ar") ?: "ar"
        set(v) = p.edit().putString("language", v).apply()

    /** the app's own language ("" for the phone's) */
    var uiLanguage: String
        get() = p.getString("ui_language", "") ?: ""
        set(v) = p.edit().putString("ui_language", v).apply()

    /** dark theme (the desktop's "theme" setting, kept here too for the first frame) */
    var dark: Boolean
        get() = p.getBoolean("dark", true)
        set(v) = p.edit().putBoolean("dark", v).apply()

    /** the live picture in the app (the header's Preview switch) */
    var preview: Boolean
        get() = p.getBoolean("preview", true)
        set(v) = p.edit().putBoolean("preview", v).apply()

    /** the screen last left: one of the bottom bar's (home, translator, source, show, more) or More's (profile, areas, pages, snapshot) */
    var lastScreen: String
        get() = p.getString("screen", "home") ?: "home"
        set(v) = p.edit().putString("screen", v).apply()

    /**
     * the PS5's and the Xbox's stream resolutions as this app kept them before the core's settings had
     * them (ps5_resolution, xbox_resolution in config.json now): 0 when never chosen. Only read, to move
     * them into the core once (App).
     */
    val savedPsResolution: Int
        get() = p.getInt("ps_resolution", 0)
    val savedXboxResolution: Int
        get() = p.getInt("xbox_resolution", 0)

    /** the Xbox through Microsoft's web player in the app (the old way: the screen stays on) instead of the app's own stream */
    var xboxWebPlayer: Boolean
        get() = p.getBoolean("xbox_web_player", false)
        set(v) = p.edit().putBoolean("xbox_web_player", v).apply()

    /**
     * the hardware video decoder's low-latency mode for Remote Play (Android 11's and the phone makers'
     * keys; the core's Streaming settings have no such setting, so it's kept here), off by default
     */
    var streamLowLatency: Boolean
        get() = p.getBoolean("stream_low_latency", false)
        set(v) = p.edit().putBoolean("stream_low_latency", v).apply()

    /**
     * how the capture card is read (CardStream.DRIVER_*): "auto" (as a camera when Android offers it,
     * else with the app's USB video driver), "camera" or "usb"
     */
    var cardDriver: String
        get() = p.getString("card_driver", "auto") ?: "auto"
        set(v) = p.edit().putString("card_driver", v).apply()

    /** the capture card's 4K picture (else 1080p, as the desktop's 4K switch) */
    var card4k: Boolean
        get() = p.getBoolean("card_4k", false)
        set(v) = p.edit().putBoolean("card_4k", v).apply()

    /** the microphone permission was asked for the card's sound once (Start doesn't ask again each time; the setting does) */
    var cardSoundAsked: Boolean
        get() = p.getBoolean("card_sound_asked", false)
        set(v) = p.edit().putBoolean("card_sound_asked", v).apply()

    /** the capture card's sound played on the phone (CardAudio) */
    var cardSound: Boolean
        get() = p.getBoolean("card_sound", true)
        set(v) = p.edit().putBoolean("card_sound", v).apply()

    // ---- the live translations full screen (LiveFull)

    /** the translations' text size there, in sp */
    var liveTextSize: Float
        get() = p.getFloat("live_text_size", 30f)
        set(v) = p.edit().putFloat("live_text_size", v).apply()

    /** the English line shown above each translation there */
    var liveEnglish: Boolean
        get() = p.getBoolean("live_english", true)
        set(v) = p.edit().putBoolean("live_english", v).apply()

    /** "auto" (turns with the phone), "portrait" or "landscape" */
    var liveRotation: String
        get() = p.getString("live_rotation", "auto") ?: "auto"
        set(v) = p.edit().putString("live_rotation", v).apply()
}
