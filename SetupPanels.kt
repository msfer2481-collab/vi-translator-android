package app.vitranslator.phone.ui

import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import app.vitranslator.phone.App
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.R
import app.vitranslator.phone.core.PairResult
import app.vitranslator.phone.core.Tv
import app.vitranslator.phone.ps.Ps5
import app.vitranslator.phone.ps.PsnLoginActivity
import app.vitranslator.phone.ps.chiaki.Chiaki
import app.vitranslator.phone.ps.chiaki.DiscoveryHost
import app.vitranslator.phone.ps.chiaki.DiscoveryService
import app.vitranslator.phone.ps.chiaki.Regist
import org.json.JSONObject

// ------------------------------------------------------------------------------------- Source

/**
 * Source: where the picture comes from. The desktop picks a window, a capture card or OBS; the phone
 * reads the console itself: a PS5 (PS Remote Play, set up once: find it, sign in to PSN for the
 * account ID, the PIN it shows) or an Xbox (Xbox Remote Play: a Microsoft sign-in by code, the console chosen once). Then the desktop's Timing.
 */
class SourcePanel(h: Host) : Panel(h) {
    private val ps5 = Ps5Link(h) { refresh() }
    private val xbox = XboxLink(h) { refresh() }

    override fun refresh() {
        view.removeAllViews()
        val prefs = Prefs(h.act)
        add(k.pageTitle(T("Source"), T("Where the app reads the game's picture from")))
        // (the consoles as three tiles; what the chosen one does under them)
        add(LinearLayout(h.act).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            addView(consoleTile("ps5", R.drawable.ic_profile, "PlayStation 5", prefs.console == "ps5"), LinearLayout.LayoutParams(0, -1, 1f))
            addView(consoleTile("xbox", R.drawable.ic_source, "Xbox", prefs.console == "xbox"), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = k.dp(10) })
            addView(consoleTile("card", R.drawable.ic_camera, T("Capture card"), prefs.console == "card"), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = k.dp(10) })
            addView(consoleTile("screen", R.drawable.ic_phone, T.bi("Phone screen", "شاشة الجوال"), prefs.console == "screen"), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = k.dp(10) })
        })
        val about = when (prefs.console) {
            "ps5" -> T("PS Remote Play: the phone streams the PS5's picture to read it (no sound). Works with the phone's screen off.")
            "xbox" -> if (prefs.xboxWebPlayer) T("Microsoft's Remote Play player, in the app. Keep the phone's screen on while playing.") else T("Xbox Remote Play: the phone streams the Xbox's picture to read it (no sound). Works with the phone's screen off.")
            "card" -> T("Any console: its HDMI goes into a USB capture card plugged into the phone. Works with the phone's screen off.")
            "screen" -> T.bi("Any console: a camera app (USB Camera) shows the capture card smoothly, and this app reads the phone's screen and draws the translations over it. The phone's screen must stay on.", "أي جهاز: تطبيق كاميرا (USB Camera) يعرض الكارت بسلاسة، وهذا التطبيق يقرأ شاشة الجوال ويرسم الترجمة فوقها. يجب أن تبقى شاشة الجوال شغّالة.")
            else -> T("The phone reads the game from your console over the home network; the TV keeps showing the console as usual. Only the translations go to the TV.")
        }
        add(k.muted(about, small = true).apply { setPadding(k.dp(4), k.dp(12), k.dp(4), 0) })
        if (prefs.console == "ps5") ps5Setup()
        if (prefs.console == "xbox") xboxSetup()
        if (prefs.console == "card") cardSetup() else stopWatchingCard()
        if (prefs.console == "screen") screenSetup()
        fold("timing", R.drawable.ic_refresh, T("Timing")) { timing() }
        if (prefs.console == "ps5" || (prefs.console == "xbox" && !prefs.xboxWebPlayer)) fold("streaming", R.drawable.ic_source, T("Streaming")) { streaming(prefs) }
    }

    /**
     * A section that opens and closes (Timing, Streaming): its name in a box, the settings [build] adds
     * under it while it's open. Whether it's open is kept while the app runs.
     */
    private fun fold(id: String, icon: Int, title: String, build: () -> Unit) {
        val open = id in opened
        val chevron = k.chevron().apply { rotation = if (open) 90f * (if (T.rtl) -1 else 1) else 0f }
        val head = k.row(k.iconChip(icon, k.accentUi, 44, 22), k.grow(k.text(title, k.base + 1.5f, k.text, k.heavy)), chevron, gap = 14).apply {
            minimumHeight = k.dp(52)
            isClickable = true
            setOnClickListener {
                if (open) opened -= id else opened += id
                refresh()
            }
        }
        val box = k.box(16, head).apply { layoutParams = lp(14) }
        add(box)
        if (!open) return
        val before = view.childCount
        build()
        val kids = (before until view.childCount).map { view.getChildAt(it) }
        kids.forEach { view.removeView(it) }
        kids.forEach { box.addView(it) }
    }

    private fun consoleTile(id: String, icon: Int, name: String, on: Boolean): View = k.column(
        k.icon(icon, if (on) k.orange else k.muted, 26),
        k.text(name, k.base - 0.5f, if (on) k.text else k.muted, k.bold).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, k.dp(8), 0, 0)
        },
    ).apply {
        gravity = android.view.Gravity.CENTER
        background = if (on) k.round(k.panel2, 20, k.accentUi, 2) else k.round(k.panel, 20, k.line)
        setPadding(k.dp(6), k.dp(16), k.dp(6), k.dp(14))
        isClickable = true
        contentDescription = name
        setOnClickListener {
            if (Prefs(h.act).console != id) {
                Prefs(h.act).console = id
                refresh()
            }
        }
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(top) }

    /**
     * The Remote Play stream's options: the core's Streaming settings (the PS5's and the Xbox's resolution,
     * the same as their "Stream quality" above, the stream line, the threaded copy, the read rate, the
     * decoder, the codec, frame rate and bitrate, fast recovery), then this
     * app's own low-latency decoding switch (PS5). They take effect when translating starts again.
     */
    private fun streaming(prefs: Prefs) {
        val items = Schema.items("streaming")
        if (items.isEmpty()) return
        val ps = prefs.console == "ps5"
        for (i in items) {
            val key = i.optString("key")
            // (frame rate, bitrate and codec are the PS5's only)
            if (!ps && key in listOf("stream_fps", "stream_bitrate_kbps", "stream_codec")) continue
            // (a resolution still 0, not yet given by the app: the schema's phone default)
            add(k.item(i, { key2 -> cfg.value(key2)?.takeUnless { it == 0 } }) { key2, x ->
                cfg.put(key2, x)
                // (the consoles' "Stream quality" above show the same setting)
                if (key2 == "ps5_resolution" || key2 == "xbox_resolution") refresh()
            })
        }
        // (PS5 only: WebRTC makes the Xbox's decoder itself)
        if (prefs.console != "ps5") return
        add(k.check(T("Low-latency decoding"), prefs.streamLowLatency) { prefs.streamLowLatency = it })
        add(k.muted(T("With the hardware decoder: asks the phone's decoder to give each frame at once (Android 11 and later, and some phone makers' decoders). Off: as before."), small = true))
    }

    /** stops watching USB and the cameras (while the card's setup shows) */
    private var unwatchCard: (() -> Unit)? = null

    /**
     * The capture card: how to plug it in, then where the phone sees it, step by step (UsbCards):
     * listed as a camera (it can be read), or only as a USB device (with or without the
     * permission to use it), or not at all; kept up to date as it is plugged in and out. Then the 4K picture.
     */
    private fun cardSetup() {
        if (unwatchCard == null) unwatchCard = app.vitranslator.phone.card.UsbCards.watch(h.act) {
            if (Prefs(h.act).console == "card") refresh() else stopWatchingCard()
        }
        add(k.section(T("Capture card")))
        add(k.muted("1. " + T("Plug the console's HDMI into the card's HDMI in, and the card's HDMI out into the TV (if it has one).")))
        add(k.muted("2. " + T("Plug the card's USB into the phone (USB-C, or with a USB-C adapter or hub).")))
        add(k.muted("3. " + T("Press Start translating on Home.")))
        val st = app.vitranslator.phone.card.UsbCards.check(h.act)
        // (a card seen over USB the app may use is read with its own USB video driver)
        val found = st.kind == app.vitranslator.phone.card.UsbCards.Kind.CAMERA || st.kind == app.vitranslator.phone.card.UsbCards.Kind.USB_NOT_CAMERA
        add(k.row(k.grow(k.text(CardText.status(st), k.base - 1f, if (found) k.text else k.muted, k.bold)),
            k.button(T("Check again")) { refresh() }, gap = 10).apply { layoutParams = lp(10) })
        val dev = st.device
        if (st.kind == app.vitranslator.phone.card.UsbCards.Kind.USB_NEEDS_PERMISSION && dev != null) {
            add(k.button(T("Allow USB access"), primary = true) {
                val ask = {
                    app.vitranslator.phone.card.UsbCards.requestPermission(h.act, dev) { granted ->
                        if (!granted) android.widget.Toast.makeText(h.act, T("USB access wasn't allowed. Plug the card in again to be asked again."), android.widget.Toast.LENGTH_LONG).show()
                        refresh()
                    }
                }
                // (Android 14 and later turn a USB video device down without a word to an app without the camera
                // permission — "Camera permission required for USB video class devices": that one first)
                if (h.act.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) ask()
                else {
                    (h.act as? MainActivity)?.afterCamera = ask
                    h.act.requestPermissions(arrayOf(android.Manifest.permission.CAMERA), MainActivity.ASK_CAMERA_USB)
                }
            }.apply { layoutParams = lp(8) })
        }
        val drivers = listOf(
            app.vitranslator.phone.card.CardStream.DRIVER_AUTO to T("Automatic: as a camera, else the app's USB driver"),
            app.vitranslator.phone.card.CardStream.DRIVER_CAMERA to T("As a camera (Android's)"),
            app.vitranslator.phone.card.CardStream.DRIVER_USB to T("The app's USB video driver"),
        )
        add(k.field(T("Read the card"), k.select(drivers, Prefs(h.act).cardDriver, T("Read the card")) { Prefs(h.act).cardDriver = it },
            T("Automatic is right for most phones. Choose the app's USB driver if the card is listed as a camera but shows no picture.")))
        add(k.check(T("4K picture"), Prefs(h.act).card4k) { Prefs(h.act).card4k = it })
        add(k.muted(T("Off: 1080p, which is plenty for reading text and what most cards send. On: the card's largest picture, up to 4K (slower to read)."), small = true))
        add(k.check(T("The game's sound on the phone"), Prefs(h.act).cardSound) { on ->
            Prefs(h.act).cardSound = on
            if (on && !app.vitranslator.phone.card.CardAudio.allowed(h.act)) {
                h.act.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), MainActivity.ASK_MIC)
            }
        })
        add(k.muted(T("Plays the card's sound on the phone's speaker or headphones. Android asks for the microphone permission for it: that's how an app hears a USB sound device. Off: the sound only goes out of the card's HDMI out."), small = true))
        add(k.gap(14))
    }

    /** "Phone screen": the steps, and the permission to draw over other apps. */
    private fun screenSetup() {
        add(k.section(T.bi("Phone screen", "شاشة الجوال")))
        add(k.muted("1. " + T.bi("Plug the capture card into the phone and open your camera app (USB Camera): it shows the game.", "وصّل الكارت بالجوال وافتح تطبيق الكاميرا (USB Camera): يعرض اللعبة.")))
        add(k.muted("2. " + T.bi("Allow “Display over other apps” for VI Translator (the button below).", "اسمح بـ«العرض فوق التطبيقات الأخرى» لـ VI Translator (الزر أدناه).")))
        add(k.muted("3. " + T.bi("Press Start translating on Home, choose “Entire screen” when Android asks, then go back to the camera app, full screen.", "اضغط ابدأ الترجمة في الرئيسية، واختر «الشاشة بالكامل» عندما يسأل أندرويد، ثم ارجع لتطبيق الكاميرا بملء الشاشة.")))
        val ok = android.provider.Settings.canDrawOverlays(h.act)
        add(k.row(k.grow(k.text(if (ok) T.bi("Display over other apps: allowed ✓", "العرض فوق التطبيقات: مسموح ✓") else T.bi("Display over other apps: not allowed yet", "العرض فوق التطبيقات: غير مسموح بعد"), k.base - 1f, if (ok) k.text else k.muted, k.bold)),
            k.button(if (ok) T("Check again") else T.bi("Allow", "اسمح"), primary = !ok) {
                if (ok) refresh()
                else h.act.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + h.act.packageName)))
            }, gap = 10).apply { layoutParams = lp(10) })
        val pm = h.act.packageManager
        val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != h.act.packageName }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
        val options = listOf("" to T.bi("None (I open it myself)", "بدون (أفتحه بنفسي)")) + apps
        add(k.field(T.bi("Open this app after starting", "افتح هذا التطبيق بعد البدء"),
            k.select(options, Prefs(h.act).screenApp, T.bi("Open this app after starting", "افتح هذا التطبيق بعد البدء")) { Prefs(h.act).screenApp = it },
            T.bi("Choose your camera app (USB Camera): it opens by itself once the screen capture is allowed.", "اختر تطبيق الكاميرا (USB Camera): يفتح تلقائياً بعد السماح بالتقاط الشاشة.")))
        add(k.muted(T.bi("The translations are only drawn over the screen; touches go through to the app below. If Android offers “A single app”, choose “Entire screen” instead.", "الترجمة تُرسم فوق الشاشة فقط واللمس يمرّ للتطبيق تحتها. إذا عرض أندرويد «تطبيق واحد» فاختر «الشاشة بالكامل»."), small = true))
        add(k.gap(14))
    }

    private fun ps5Setup() {
        ps5.build(view)
    }

    /** The Xbox: a Microsoft sign-in by code and the console, once (XboxLink). */
    private fun xboxSetup() {
        xbox.build(view)
    }

    override fun tick() {
        // (back from the player: show whether the sign-in worked)
        if (Prefs(h.act).console == "xbox" && Prefs(h.act).xboxWebPlayer) {
            val now = app.vitranslator.phone.xbox.XboxActivity.signedIn()
            if (now != lastSigned) {
                lastSigned = now
                refresh()
            }
        }
    }

    private var lastSigned: Boolean? = null

    override fun result(requestCode: Int, resultCode: Int, data: Intent?) {
        ps5.result(requestCode, resultCode, data)
    }

    /** The desktop's Timing form (the core's settings schema): what is read how often, and how long text must settle. */
    private fun timing() {
        val items = Schema.items("timing")
        // the timed ones: the game profile's timing unless the player chose their own (as the desktop)
        val timed = items.filter { it.optBoolean("timed") }.map { it.optString("key") }
        val game = cfg.activeProfile()?.optJSONObject("timing") ?: JSONObject()
        val gameHas = timed.any { game.optDouble(it, 0.0) > 0 }
        fun inUse(key: String) = if (cfg.bool("timing_custom") || game.optDouble(key, 0.0) <= 0) cfg.num(key) else game.optDouble(key)
        for (i in items) {
            val key = i.optString("key")
            add(k.item(i, { if (key in timed) inUse(key) else cfg.value(key) }) { _, x ->
                if (key in timed && !cfg.bool("timing_custom")) {
                    for (t in timed) cfg.c.put(t, inUse(t))
                    cfg.put("timing_custom", true)
                    timed.forEach { cfg.touched(it) }
                }
                cfg.put(key, x)
            })
        }
        if (gameHas && cfg.bool("timing_custom")) {
            add(k.button(T("Use the game's timing")) {
                cfg.put("timing_custom", false)
                refresh()
            }.apply { layoutParams = lp(12) })
        }
    }

    private fun stopWatchingCard() {
        unwatchCard?.invoke()
        unwatchCard = null
    }

    override fun close() {
        ps5.close()
        xbox.close()
        stopWatchingCard()
    }

    companion object {
        /** the sections open (Timing, Streaming) */
        private val opened = HashSet<String>()
    }
}

// ------------------------------------------------------------------------------------- Show on

/**
 * Show on: the TVs (the desktop's "Show on a TV": connect with the code the TV shows), the live
 * translations on other devices (the home-network page), and the preview's options.
 */
class ShowPanel(h: Host) : Panel(h) {
    private val tvFound = k.column()
    private val tvConnected = k.column()
    private val lanInfo = k.callout()

    override fun refresh() {
        view.removeAllViews()
        add(k.pageTitle(T("Show on"), T("Where you want to see the translations")))

        // ---- a TV: the main way, as a card of its own with a small TV drawn in it
        val tvCard = k.box(18,
            k.row(
                k.grow(k.column(
                    k.text(T("Show on a TV"), k.base + 4f, k.text, k.heavy),
                    k.muted(T("The translations over the game on a Google TV, Android TV, LG or Samsung TV, with the VI Translator app. Open the app on the TV, then connect it here with the code it shows."), small = true).apply { setPadding(0, k.dp(6), 0, 0) },
                )),
                tvDrawing(),
                gap = 14,
            ).apply { gravity = android.view.Gravity.TOP },
            k.button(T("Connect a TV"), primary = true, icon = R.drawable.ic_tv) { findTvs() }.apply {
                background = k.sunset(999)
                minHeight = k.dp(54)
                layoutParams = lp(16)
            },
            k.text("Google TV · Android TV · LG · Samsung", k.base - 2f, k.muted).apply {
                gravity = android.view.Gravity.CENTER
                textDirection = View.TEXT_DIRECTION_LTR
                setPadding(0, k.dp(8), 0, 0)
            },
        ).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf((k.pink and 0x00ffffff) or 0x2e000000, k.panel, (k.orange and 0x00ffffff) or 0x14000000),
            ).apply {
                cornerRadius = k.dp(24).toFloat()
                setStroke(k.dp(1), (k.pink and 0x00ffffff) or 0x55000000)
            }
        }
        add(tvCard)
        (tvFound.parent as? android.view.ViewGroup)?.removeView(tvFound)
        add(tvFound)
        add(k.link(T("Type the TV's address")) { typeAddress() })
        (tvConnected.parent as? android.view.ViewGroup)?.removeView(tvConnected)
        add(tvConnected)
        listTvs()

        // ---- this phone (the desktop's "Overlays on this PC": the translations drawn over the picture in this app)
        add(k.section(T("Overlays on this phone")))
        add(k.box(16, k.row(k.iconChip(R.drawable.ic_phone, k.accentUi, 44, 22),
            k.grow(k.check(T("Show the overlays on this phone"), cfg.bool("device_overlays", true)) { cfg.put("device_overlays", it, now = true) }), gap = 14)).apply {
            setPadding(k.dp(16), k.dp(6), k.dp(16), k.dp(6))
        })

        // ---- other devices: the home-network page
        add(k.section(T("Other devices")))
        val lan = k.box(16)
        Schema.item("sharing", "lan_page")?.let { i ->
            val sw = k.item(i, { cfg.value(it) }) { key, on ->
                cfg.put(key, on)
                updateLan()
            }
            lan.addView(k.row(k.iconChip(R.drawable.ic_wifi, k.accentUi, 44, 22), k.grow(sw), gap = 14).apply { gravity = android.view.Gravity.TOP })
        }
        (lanInfo.parent as? android.view.ViewGroup)?.removeView(lanInfo)
        (qr.parent as? android.view.ViewGroup)?.removeView(qr)
        (copy.parent as? android.view.ViewGroup)?.removeView(copy)
        lan.addView(k.row(k.grow(lanInfo), copy, gap = 10).apply { layoutParams = lp(8) })
        lan.addView(qr)
        Schema.item("sharing", "lan_control")?.let { i -> lan.addView(k.item(i, { cfg.value(it) }) { key, on -> cfg.put(key, on) }) }
        add(lan)
        updateLan()

        // ---- the preview's options
        add(k.section(T("Preview")))
        val before = view.childCount
        // (the corner can be chosen while the badge is on)
        configItems("preview") { if (it == "fps_badge") refresh() }
        val kids = (before until view.childCount).map { view.getChildAt(it) }
        kids.forEach { view.removeView(it) }
        add(k.box(16).apply {
            setPadding(k.dp(16), k.dp(4), k.dp(16), k.dp(12))
            kids.forEach { addView(it) }
        })
    }

    /** A small TV with a sunset on it and a subtitle line: what showing on a TV gives. */
    private fun tvDrawing(): View {
        val screen = android.widget.FrameLayout(h.act).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xff3a1a5c.toInt(), 0xffc2407a.toInt(), 0xffff8a3d.toInt()),
            ).apply {
                cornerRadius = k.dp(10).toFloat()
                setStroke(k.dp(2), 0xff8a7fa0.toInt())
            }
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            addView(View(h.act).apply { background = k.round(0xffffd98a.toInt(), 999) }, android.widget.FrameLayout.LayoutParams(k.dp(28), k.dp(28), android.view.Gravity.CENTER).apply { topMargin = k.dp(8) })
            addView(View(h.act).apply { setBackgroundColor(0xff120c1c.toInt()) }, android.widget.FrameLayout.LayoutParams(-1, k.dp(18), android.view.Gravity.BOTTOM))
            addView(View(h.act).apply { background = k.round(Color.WHITE, 2) }, android.widget.FrameLayout.LayoutParams(k.dp(54), k.dp(3), android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply { bottomMargin = k.dp(8) })
        }
        val stand = View(h.act).apply { background = k.round(0xff8a7fa0.toInt(), 999) }
        return k.column().apply {
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            addView(screen, LinearLayout.LayoutParams(k.dp(110), k.dp(70)))
            addView(stand, LinearLayout.LayoutParams(k.dp(34), k.dp(4)).apply { topMargin = k.dp(6) })
        }
    }

    /** copies the home-network page's address */
    private val copy = k.iconButton(R.drawable.ic_copy, T("Copy the link")) {
        val url = lanUrl ?: return@iconButton
        val cm = h.act.getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("VI Translator", url))
        android.widget.Toast.makeText(h.act, T("Copied."), android.widget.Toast.LENGTH_SHORT).show()
    }.apply { visibility = View.GONE }
    private var lanUrl: String? = null

    private fun lp(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(top) }

    private val qr = android.webkit.WebView(h.act).apply {
        setBackgroundColor(Color.WHITE)
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(k.dp(170), k.dp(170)).apply { topMargin = k.dp(8) }
    }

    private fun updateLan(tries: Int = 0) {
        if (!cfg.bool("lan_page")) {
            lanInfo.text = T("Off. Turn it on to read the live translations on another device on your home network.")
            qr.visibility = View.GONE
            copy.visibility = View.GONE
            return
        }
        // (the setting is saved first; the page starts with it)
        cfg.flush()
        h.io {
            val info = try {
                App.core.lanInfo()?.let { JSONObject(it) }
            } catch (e: Exception) {
                null
            }
            h.ui {
                val url = info?.takeUnless { it.isNull("url") }?.optString("url").orEmpty()
                val error = info?.takeUnless { it.isNull("error") }?.optString("error").orEmpty()
                lanInfo.text = when {
                    info == null -> T("Not in the phone app yet: coming with an update.")
                    url.isNotEmpty() -> T("Open {url} on a phone, tablet or PC on the same network.", "url" to url)
                    error.isNotEmpty() -> T("The page couldn't start ({error}). Another program may be using this port.", "error" to error)
                    else -> T("Starting…")
                }
                lanUrl = url.ifEmpty { null }
                copy.visibility = if (url.isNotEmpty()) View.VISIBLE else View.GONE
                val svg = info?.takeUnless { it.isNull("qr") }?.optString("qr").orEmpty()
                qr.visibility = if (url.isNotEmpty() && svg.contains("<svg")) View.VISIBLE else View.GONE
                if (qr.visibility == View.VISIBLE) {
                    val page = "<html><body style=\"margin:0;background:#fff\">" + svg.replace("<svg", "<svg style=\"width:100%;height:100%\"") + "</body></html>"
                    qr.loadDataWithBaseURL(null, page, "text/html", "utf-8", null)
                }
                if (url.isEmpty() && error.isEmpty() && info != null && tries < 20) view.postDelayed({ updateLan(tries + 1) }, 400)
            }
        }
    }

    private fun listTvs() {
        h.io {
            val tvs = try {
                App.core.pairedTvs()
            } catch (e: Exception) {
                emptyList()
            }
            h.ui {
                tvConnected.removeAllViews()
                if (tvs.isEmpty()) return@ui
                tvConnected.addView(k.section(T("Connected TVs")))
                val list = k.box(12).apply { setPadding(k.dp(14), k.dp(4), k.dp(8), k.dp(4)) }
                tvConnected.addView(list)
                for ((n, tv) in tvs.withIndex()) {
                    if (n > 0) list.addView(k.divider())
                    list.addView(k.row(
                        k.iconChip(R.drawable.ic_tv, if (tv.online == true) k.ok else k.muted, 44, 22),
                        k.grow(k.column(
                            k.text(tv.name + if (tv.address.isEmpty()) "" else " · ${tv.address}", k.base, k.text, k.bold),
                            k.muted(when (tv.online) {
                                true -> T("Showing the translations")
                                false -> T("Not connected now (the TV is off, or VI Translator isn't open on it)")
                                null -> ""
                            }, small = true),
                        )),
                        // (its translations on or off at once, while translating: it stays connected)
                        k.switch("", tv.on, small = true) { on -> h.io { App.core.setTvOn(tv.id, on) } }.apply {
                            contentDescription = T("Show the translations on this TV")
                        },
                        k.link(T("Remove")) { forget(tv) },
                        gap = 10,
                    ).apply {
                        setPadding(0, k.dp(10), 0, k.dp(10))
                    })
                }
            }
        }
    }

    private fun forget(tv: Tv) {
        k.ask(T("Disconnect {name}?", "name" to tv.name), T("Remove")) {
            h.io {
                App.core.forgetTv(tv.id)
                h.ui { listTvs() }
            }
        }
    }

    private fun findTvs() {
        tvFound.removeAllViews()
        tvFound.addView(k.muted(T("Looking for TVs on the home network…"), small = true).apply { setPadding(0, k.dp(10), 0, 0) })
        h.io {
            val tvs = App.core.findTvs()
            h.ui {
                tvFound.removeAllViews()
                if (tvs.isEmpty()) {
                    tvFound.addView(k.callout(T("No TV found. Is VI Translator open on the TV, on the same network? You can also type its address.")).apply { layoutParams = lp(10) })
                    return@ui
                }
                for (tv in tvs) {
                    tvFound.addView(k.row(
                        k.icon(R.drawable.ic_tv, k.muted, 20),
                        k.grow(k.text(tv.name, k.base, k.text, k.bold)),
                        k.button(T("Connect"), primary = true) { askCode(tv.address, tv.name) },
                        gap = 10,
                    ).apply {
                        background = k.round(k.panel, 12, k.line)
                        setPadding(k.dp(12), k.dp(6), k.dp(6), k.dp(6))
                        layoutParams = lp(8)
                    })
                }
            }
        }
    }

    private fun typeAddress() {
        val e = k.input("", "192.168.1.30", ltr = true) {}
        var d: android.app.Dialog? = null
        d = k.dialog(k.card(18, k.text(T("The TV's address"), k.base + 0.5f, k.text, k.bold), k.gap(10), e, k.gap(12),
            k.button(T("Next"), primary = true) {
                d?.dismiss()
                if (e.text.isNotBlank()) askCode(e.text.toString().trim(), e.text.toString().trim())
            }))
        d.show()
    }

    /** The code the TV shows, then connect. */
    private fun askCode(address: String, name: String) {
        val e = k.input("", "000000", number = true, ltr = true) {}
        val msg = k.muted("", small = true)
        var d: android.app.Dialog? = null
        d = k.dialog(k.card(18, k.text(T("Enter the code {name} shows", "name" to name), k.base + 0.5f, k.text, k.bold), k.gap(10), e, msg, k.gap(12),
            k.button(T("Connect"), primary = true) {
                val code = e.text.toString().filter { it.isDigit() }
                if (code.length != 6) {
                    msg.text = T("The code has 6 digits.")
                    return@button
                }
                msg.text = T("Connecting…")
                h.io {
                    val r = App.core.pairTv(address, code)
                    h.ui {
                        msg.text = when (r) {
                            PairResult.OK -> T("Connected")
                            PairResult.WRONG_CODE -> T("That isn't the code the TV shows.")
                            PairResult.NEW_CODE -> T("Too many wrong codes: the TV shows a new one.")
                            PairResult.NOT_SHARING -> T("This phone isn't on a home network: connect it to the same Wi-Fi as the TV.")
                            PairResult.UNREACHABLE -> T("The TV didn't answer. Is VI Translator still open on it?")
                        }
                        if (r == PairResult.OK) {
                            d?.dismiss()
                            tvFound.removeAllViews()
                            listTvs()
                        }
                    }
                }
            }))
        d.show()
    }
}

// ------------------------------------------------------------------------------------- Snapshot

/** Snapshot: the whole picture translated at once, like a translated photo; and its service. */
class SnapshotPanel(h: Host) : Panel(h) {
    private val status = k.callout()

    override fun refresh() {
        view.removeAllViews()
        add(k.h3(T("Snapshot")))
        add(k.muted(T("Translates all the text on the game's picture at once and shows it over the picture, like a translated photo: menus, the map, the phone, a car's stats.")))
        add(k.button(T("Translate the whole picture"), primary = true, icon = R.drawable.ic_camera) { take() }.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) }
        })
        status.visibility = View.GONE
        add(status.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(8) } })
        add(k.h3(T("Snapshot service")))
        form()
    }

    private fun take() {
        status.visibility = View.VISIBLE
        status.setTextColor(k.text)
        status.text = T("Translating the whole picture…")
        Snaps.take(h) { snap, err ->
            if (snap != null) {
                status.text = Snaps.got(h, snap)
            } else {
                status.text = T("Could not translate the picture: {e}", "e" to (err ?: ""))
                status.setTextColor(k.err)
            }
        }
    }

    private fun form() {
        // the services: the live translations' own, the translation services (Claude and ChatGPT read the
        // picture itself), and the image services (the core's settings schema)
        val opts = mutableListOf("" to T("Same as live translations ({name})", "name" to Schema.engineName(cfg.str("engine"))))
        val reads = Schema.strings("snap_reads_picture")
        for (e in Schema.list("engines")) {
            val id = e.optString("id")
            if (id == "local") continue
            opts += id to if (id in reads) T("{name} — reads the picture", "name" to T(e.optString("name"))) else T(e.optString("name"))
        }
        for (e in Schema.list("snap_services")) opts += e.optString("id") to T(e.optString("name"))
        val svc = cfg.str("snap_service")
        val used = svc.ifEmpty { cfg.str("engine") }
        val notes = Schema.obj("snap_help")
        val help = notes.optString(used).ifEmpty { notes.optString("") }.takeIf { it.isNotEmpty() }?.let { T(it) }
        add(k.field(T("Service"), k.select(opts, svc) {
            cfg.put("snap_service", it)
            refresh()
        }, help))
        // its key and model, where the picture goes, the home-network page's snapshots
        configItems("snapshot")
        add(k.muted(T("Text a game page marks as private (other players' names) is never read or sent: it's covered in the picture."), small = true).apply { setPadding(0, k.dp(10), 0, 0) })
    }
}

// ------------------------------------------------------------------------------------- Translator

/**
 * Translator, in three short sections: the service (VI Translator's ready translations, the translation
 * service and its key), the model and style (the language, the model, the Arabic variety, the notes
 * for the model), and the translation memory. The language is also a chip by the title.
 */
class TranslatorPanel(h: Host) : Panel(h) {
    private val memStats = k.callout()

    override fun refresh() {
        view.removeAllViews()
        val langs = App.core.languages()
        val lang = langs.firstOrNull { it.code == cfg.str("target_lang", "ar") }
        val engine = cfg.str("engine", "local")
        // (the title: the service, its model and the language in use; the language as a chip)
        val model = Schema.items("engine_fields").firstOrNull { it.optString("key").endsWith("_model") && Schema.holds(it.optJSONArray("when")) { k2 -> cfg.value(k2) } }
            ?.let { m -> Schema.options(m.optJSONArray("options")).firstOrNull { it.first == (cfg.value(m.optString("key")) ?: m.opt("default") ?: "").toString() }?.second?.substringBefore(" — ") }
        val chip = k.text(lang?.name ?: cfg.str("target_lang"), k.base - 0.5f, k.text, k.bold).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(k.tinted(R.drawable.ic_globe, k.accentUi, 18), null, null, null)
            compoundDrawablePadding = k.dp(8)
            background = k.round(k.panel, 999, k.line)
            setPadding(k.dp(14), k.dp(10), k.dp(14), k.dp(10))
            isClickable = true
            contentDescription = T("Language")
            setOnClickListener { pickLanguage(langs) }
        }
        add(k.pageTitle(T("Translator"), listOfNotNull(model ?: Schema.engineName(engine), lang?.name).joinToString(" · "), chip))
        add(k.segmented(listOf("service" to T("Service"), "model" to T("Model & style"), "memory" to T("Memory")), part) {
            part = it
            refresh()
        })
        when (part) {
            "model" -> modelPart(langs)
            "memory" -> memoryPart()
            else -> servicePart(engine)
        }
    }

    private fun pickLanguage(langs: List<app.vitranslator.phone.core.Language>) {
        k.pick(T("Language"), langs.map { it.code to if (it.english.isEmpty() || it.english == it.name) it.name else "${it.english} — ${it.name}" }, cfg.str("target_lang", "ar")) {
            cfg.put("target_lang", it, now = true)
            refresh()
        }
    }

    // ---- the service

    private fun servicePart(engine: String) {
        // VI Translator's ready translations first (on by default): turning them off asks first, as every line
        // then waits for the translator (and with "Translation memory only", lines not in the player's own memory
        // aren't translated at all)
        lateinit var shared: SwitchRow
        shared = k.switch(T("Use VI Translator's ready translations first"), cfg.bool("shared_translations", true)) { on ->
            if (on) {
                cfg.put("shared_translations", true)
                return@switch
            }
            shared.set(true)
            val none = cfg.str("engine", "local") == "local"
            val text = T("Turn off VI Translator's ready translations? Every line will then wait for the translator chosen below, so translations will come much slower.") +
                (if (none) " " + T("With no translation service chosen, lines not in your own memory won't be translated at all.") else "")
            k.ask(text, T("Turn off")) {
                shared.set(false)
                cfg.put("shared_translations", false)
            }
        }
        add(k.box(14, shared, k.muted(T("Most GTA VI lines are already translated and reviewed, and are shown instantly. Only lines not found there go to the translator chosen below. Keep this on: with it off, every line waits for the translator and translations come much slower."), small = true)).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(16) }
        })

        add(k.section(T("Translation service")))
        // (the core's list: on a phone, "local" is the translation memory only; it alone takes the whole width)
        val engines = Schema.list("engines")
        val local = engines.filter { it.optString("id") == "local" }
        val others = engines.filter { it.optString("id") != "local" }
        for (e in local) add(engineCard(e, engine))
        for (pair in others.chunked(2)) {
            add(LinearLayout(h.act).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(engineCard(pair[0], engine), LinearLayout.LayoutParams(0, -1, 1f))
                if (pair.size > 1) addView(engineCard(pair[1], engine), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = k.dp(10) })
                else addView(View(h.act), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = k.dp(10) })
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(10) }
            })
        }
        engines.firstOrNull { it.optString("id") == engine }?.let { e ->
            add(k.muted(T(e.optString("about")), small = true).apply { setPadding(k.dp(4), k.dp(12), k.dp(4), 0) })
        }
        // the free local translator: its language on this phone, or on its way, or why not
        if (engine == "local") {
            (localBox.parent as? android.view.ViewGroup)?.removeView(localBox)
            add(localBox.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })
            localState = null
            showLocal()
        }
        // the service's key (and server or region): the core's settings schema
        val keys = k.column()
        val before = view.childCount
        configItems("engine_fields", only = { it.optString("kind") in listOf("password", "text") })
        // (moved into a box of their own)
        val fields = (before until view.childCount).map { view.getChildAt(it) }
        if (fields.isNotEmpty()) {
            fields.forEach { view.removeView(it) }
            fields.forEach { keys.addView(it) }
            keys.addView(k.muted(T("Keys are saved only on this phone, in the app's settings."), small = true).apply { setPadding(0, k.dp(10), 0, 0) })
            add(k.box(14, keys).apply {
                setPadding(k.dp(16), k.dp(4), k.dp(16), k.dp(14))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(16) }
            })
        }
    }

    /** the free local translator's language: on this phone, downloading, or a button to download it */
    private val localBox = k.column()
    private var localState: Any? = null

    private fun showLocal() {
        val code = cfg.str("target_lang", "ar")
        val name = App.core.languages().firstOrNull { it.code == code }?.name ?: code
        h.io {
            val st = app.vitranslator.phone.run.MlTranslate.state(code)
            val why = app.vitranslator.phone.run.MlTranslate.failure(code)
            h.ui {
                val key = Triple(code, st, why)
                if (key == localState) return@ui
                localState = key
                localBox.removeAllViews()
                val download = { k.button(T("Download {lang}", "lang" to name), primary = true) {
                    app.vitranslator.phone.run.MlTranslate.startDownload(code) { h.ui { showLocal() } }
                    showLocal()
                }.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(10) } } }
                when (st) {
                    app.vitranslator.phone.run.MlTranslate.State.UNSUPPORTED -> localBox.addView(k.callout(T("The free local translator has no {lang}: choose another translation service.", "lang" to name), k.warn))
                    app.vitranslator.phone.run.MlTranslate.State.READY -> localBox.addView(k.row(k.icon(R.drawable.ic_check, k.ok, 20),
                        k.grow(k.text(T("{lang} is on this phone: it translates offline.", "lang" to name), k.base - 0.5f, k.ok, k.bold)), gap = 10).apply {
                        background = k.round((k.ok and 0x00ffffff) or 0x1a000000, 14)
                        setPadding(k.dp(14), k.dp(12), k.dp(14), k.dp(12))
                    })
                    app.vitranslator.phone.run.MlTranslate.State.DOWNLOADING -> localBox.addView(k.row(
                        android.widget.ProgressBar(h.act).apply { layoutParams = LinearLayout.LayoutParams(k.dp(22), k.dp(22)) },
                        k.grow(k.text(T("Downloading {lang} for the free local translator…", "lang" to name), k.base - 0.5f, k.text, k.bold)), gap = 12).apply {
                        background = k.round(k.panel2, 14)
                        setPadding(k.dp(14), k.dp(12), k.dp(14), k.dp(12))
                    })
                    app.vitranslator.phone.run.MlTranslate.State.FAILED -> {
                        localBox.addView(k.callout(T("{lang} couldn't be downloaded: {e}", "lang" to name, "e" to (why ?: "")), k.err))
                        localBox.addView(download())
                    }
                    app.vitranslator.phone.run.MlTranslate.State.MISSING -> localBox.addView(download())
                }
            }
        }
    }

    private fun engineCard(e: org.json.JSONObject, engine: String): View {
        val id = e.optString("id")
        val on = id == engine
        val radio = View(h.act).apply {
            background = if (on) k.sunset(999) else k.round(Color.TRANSPARENT, 999, k.muted, 1.5)
            layoutParams = LinearLayout.LayoutParams(k.dp(22), k.dp(22))
        }
        val badge = k.text(T(e.optString("badge")), k.base - 1.5f, if (on) k.orange else k.muted, if (on) k.bold else k.regular)
        return k.row(k.grow(k.column(k.text(T(e.optString("name")), k.base + 0.5f, k.text, k.bold), badge)), radio, gap = 10).apply {
            background = if (on) k.round(k.panel2, 18, k.accentUi, 2) else k.round(k.panel, 18, k.line)
            setPadding(k.dp(14), k.dp(12), k.dp(14), k.dp(12))
            minimumHeight = k.dp(70)
            isClickable = true
            setOnClickListener {
                cfg.put("engine", id)
                // (the free local translator: its language downloads now, the first time it's chosen)
                if (id == "local") app.vitranslator.phone.run.MlTranslate.startDownload(cfg.str("target_lang", "ar")) { h.ui { if (part == "service") showLocal() } }
                refresh()
            }
        }
    }

    // ---- the model and style

    private fun modelPart(langs: List<app.vitranslator.phone.core.Language>) {
        add(k.section(T("Language")))
        add(k.select(langs.map { it.code to if (it.english.isEmpty() || it.english == it.name) it.name else "${it.english} — ${it.name}" }, cfg.str("target_lang", "ar"), T("Language")) {
            cfg.put("target_lang", it, now = true)
            refresh()
        })
        var any = false
        for (i in Schema.items("engine_fields")) {
            val kind = i.optString("kind")
            if (kind == "password" || kind == "text") continue
            if (!Schema.holds(i.optJSONArray("when")) { cfg.value(it) ?: Schema.item("engine_fields", it)?.opt("default") }) continue
            any = true
            val key = i.optString("key")
            val v = (cfg.value(key) ?: i.opt("default") ?: "").toString()
            when {
                key.endsWith("_model") -> {
                    add(k.section(T(i.optString("label"))))
                    add(modelCards(Schema.options(i.optJSONArray("options")), v) { cfg.put(key, it); refresh() })
                }
                kind == "select" -> {
                    add(k.section(T(i.optString("label"))))
                    add(chips(Schema.options(i.optJSONArray("options")), v) { cfg.put(key, it); refresh() })
                }
                else -> add(k.item(i, { cfg.value(it) }) { k2, x -> cfg.put(k2, x) })
            }
        }
        if (!any) add(k.callout(T("This service has no model or style to choose.")).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(16) }
        })
    }

    /** The models side by side: the name big, what it costs under it ("Claude Haiku 5.5 — cheapest, fast"). */
    private fun modelCards(options: List<Pair<String, String>>, value: String, picked: (String) -> Unit): View {
        val r = LinearLayout(h.act).apply { orientation = LinearLayout.HORIZONTAL }
        for ((i, o) in options.withIndex()) {
            val on = o.first == value
            val name = o.second.substringBefore(" — ")
            val note = o.second.substringAfter(" — ", "")
            val c = k.column(
                k.text(name, k.base, k.text, k.heavy).apply { gravity = android.view.Gravity.CENTER; textDirection = View.TEXT_DIRECTION_LTR },
                k.text(note, k.base - 2f, if (on) k.orange else k.muted, if (on) k.bold else k.regular).apply { gravity = android.view.Gravity.CENTER; setPadding(0, k.dp(4), 0, 0) },
            ).apply {
                gravity = android.view.Gravity.CENTER
                background = if (on) k.round(k.panel2, 18, k.accentUi, 2) else k.round(k.panel, 18, k.line)
                setPadding(k.dp(8), k.dp(14), k.dp(8), k.dp(14))
                isClickable = true
                setOnClickListener { if (!on) picked(o.first) }
            }
            r.addView(c, LinearLayout.LayoutParams(0, -1, 1f).apply { if (i > 0) marginStart = k.dp(8) })
        }
        return r
    }

    /** A short choice as pills in a row (the Arabic variety): the chosen one in the sunset. */
    private fun chips(options: List<Pair<String, String>>, value: String, picked: (String) -> Unit): View {
        val r = k.row(gap = 8)
        for (o in options) {
            val on = o.first == value
            r.addView(k.text(o.second, k.base, if (on) Color.WHITE else k.text, k.bold).apply {
                background = if (on) k.sunset(999) else k.round(k.panel, 999, k.line)
                setPadding(k.dp(18), k.dp(12), k.dp(18), k.dp(12))
                isClickable = true
                setOnClickListener { if (!on) picked(o.first) }
            })
        }
        return k.hscroll(r)
    }

    // ---- the translation memory

    private fun memoryPart() {
        add(k.section(T("Translation memory")))
        add(k.muted(T("Remembers every translated line and reuses it instantly the next time it appears — no translator call, and no waiting for the line to settle."), small = true))
        (memStats.parent as? android.view.ViewGroup)?.removeView(memStats)
        add(memStats.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })
        add(k.button(T("Clear memory"), danger = true, icon = R.drawable.ic_trash) {
            k.ask(T("Forget all remembered translations?"), T("Clear memory")) {
                h.io {
                    val ok = App.core.memoryClear()
                    h.ui { if (!ok) memStats.text = T("Not in the phone app yet: coming with an update.") else tick() }
                }
            }
        }.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })
        ticks = 0
        tick()
    }

    /** the memory's numbers, every 2 s while shown (as the desktop) */
    private var ticks = 0

    override fun tick() {
        // (the local translator's language: downloading, then ready)
        if (part == "service" && cfg.str("engine", "local") == "local" && localBox.parent != null) showLocal()
        if (part != "memory" || ticks++ % 2 != 0) return
        h.io {
            val m = try {
                JSONObject(App.core.memoryStatsJson())
            } catch (e: Exception) {
                JSONObject()
            }
            val p = try {
                JSONObject(App.core.perfJson())
            } catch (e: Exception) {
                JSONObject()
            }
            h.ui { memStats.text = memoryText(m, p) }
        }
    }

    private fun memoryText(m: JSONObject, p: JSONObject): String {
        val lines = mutableListOf(T("{n} remembered line(s)", "n" to m.optInt("entries")))
        val hits = m.optInt("hits")
        val misses = m.optInt("misses")
        if (hits + misses > 0) {
            lines += T("This session: {hits} from memory, {misses} translated ({rate}% hits)", "hits" to hits, "misses" to misses, "rate" to Math.round(100.0 * hits / (hits + misses)))
            lines += T("Translation ready after the English appeared: memory {a} · translator {b}",
                "a" to (if (hits > 0) "${Math.round(m.optDouble("avg_hit_ms"))} ms" else "—"), "b" to (if (misses > 0) "${Math.round(m.optDouble("avg_miss_ms"))} ms" else "—"))
        } else {
            lines += T("No lines seen yet this session.")
        }
        p.optJSONObject("read")?.let { read ->
            fun ms(x: JSONObject?) = if (x != null) "${x.optInt("avg")} ms" else "—"
            lines += T("Last minute: reading {read} per pass · translating {tr} · translation ready {ready} after the English (slowest {max})",
                "read" to ms(read), "tr" to ms(p.optJSONObject("translate")), "ready" to ms(p.optJSONObject("ready")),
                "max" to (p.optJSONObject("ready")?.let { "${it.optInt("max")} ms" } ?: "—"))
            lines += T("Running for {m} min", "m" to p.optInt("minutes"))
        }
        return lines.joinToString("\n")
    }

    companion object {
        /** the section shown (kept while the app runs) */
        private var part = "service"
    }
}
