package app.vitranslator.phone.ui

import android.app.Dialog
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.vitranslator.phone.App
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.R
import app.vitranslator.phone.core.Line
import app.vitranslator.phone.ps.Ps5
import app.vitranslator.phone.ps.VideoOut
import app.vitranslator.phone.ps.chiaki.Chiaki
import app.vitranslator.phone.read.Reader
import app.vitranslator.phone.run.Live
import app.vitranslator.phone.run.TranslateService
import app.vitranslator.phone.xbox.XboxActivity

/**
 * Home: the picture with the read areas and their translations, what is happening (ready or
 * translating, the picture source, the translator, the read areas), one big Start / Stop (the phone's
 * own step: it connects to the console), the Overlays and Live translations switches, where the
 * translations show, and the live translations.
 */
class PlayPanel(h: Host) : Panel(h) {
    private val start: TextView
    private val startNote: TextView
    private val preview = PreviewView(k, cfg)
    private val stageMsg: LinearLayout
    private val stats: TextView
    /** the stream line (stream_stats): the Remote Play stream's fps, decode time, losses, bitrate, picture and decoder */
    private val streamLine: TextView

    /**
     * The translations over the picture as the TVs draw them: the core's own TV page, loaded from
     * this phone, transparent (game pages included). Touches go through to the picture.
     */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private val tvPage = android.webkit.WebView(h.act).apply {
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        overlaySizes(settings)
        isClickable = false
        isFocusable = false
        visibility = View.GONE
    }
    private var overlayUrl: String? = null

    /** the stream's video as it plays ([app.vitranslator.phone.ps.VideoOut]), under the preview */
    private val video = android.view.SurfaceView(h.act)

    /** the stream running at the last refresh (its picture cleared when it stops) */
    private var wasRunning = false
    private val glance = k.column()
    private val statusDot = View(h.act)
    private val statusText = k.text("", k.base - 1f, k.text, k.bold).apply {
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val title = k.text("", k.base + 15f, k.text, k.heavy).apply { setLineSpacing(0f, 1f) }
    private val profileChip = k.text("", k.base - 1f, k.text, k.bold).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = k.dp(150)
    }
    /** where the translations are shown, each switched on or off at once (the desktop's Play "Show on" card) */
    private val outputs = k.column()
    private var tvs: List<app.vitranslator.phone.core.Tv> = emptyList()
    private var ticks = 0
    private var allOffShown = false
    private val log = k.column()
    private val paused: TextView
    private var langs = App.core.languages()

    /** lines older than this were cleared from the list (clear) */
    private var clearedAt = 0L

    /** the picture full screen, while open: its translations follow the preview's */
    private var full: PreviewView? = null

    /** the full screen picture's window, and whether turning the phone sideways opened it (turning it back closes it) */
    private var fullDialog: Dialog? = null
    private var fullByTurning = false

    /** the live translations full screen, while open */
    private var liveFull: LiveFull? = null

    /** the full screen picture's controls (close, snapshot, the state), while open */
    private var fullControls: View? = null
    private var fullStatus: TextView? = null
    private var fullDot: View? = null
    private var fullStats: TextView? = null

    init {
        // ---- who we are, and the game profile in use (to its screen)
        val logo = android.widget.ImageView(h.act).apply {
            setImageResource(R.mipmap.ic_launcher)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            background = k.round(Color.TRANSPARENT, 12)
            layoutParams = LinearLayout.LayoutParams(k.dp(40), k.dp(40))
        }
        profileChip.apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(k.tinted(R.drawable.ic_profile, k.text, 18), null, null, null)
            compoundDrawablePadding = k.dp(8)
            background = k.round(k.panel, 999, k.line)
            setPadding(k.dp(14), k.dp(10), k.dp(14), k.dp(10))
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            contentDescription = T("Game profile")
            setOnClickListener { h.go("profile") }
        }
        add(k.row(logo, k.grow(k.text("VI Translator", k.base + 4f, k.text, k.heavy)), profileChip, gap = 12).apply {
            setPadding(0, k.dp(10), 0, k.dp(2))
        })

        // ---- start / stop (added under the state, below)
        start = k.button(T("Start translating"), primary = true, icon = R.drawable.ic_play) { startOrStop() }.apply {
            textSize = k.base + 3f
            minHeight = k.dp(62)
        }
        startNote = k.muted("", small = true).apply {
            gravity = Gravity.CENTER
            setPadding(k.dp(8), k.dp(8), k.dp(8), 0)
        }

        // ---- the picture
        stageMsg = k.column().apply { gravity = Gravity.CENTER }
        stats = k.text("", k.base - 2f, Color.WHITE, k.bold).apply {
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            setPadding(k.dp(8), k.dp(6), k.dp(8), k.dp(6))
        }
        streamLine = k.text("", k.base - 4f, Color.WHITE).apply {
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            setBackgroundColor(0x66000000)
            setPadding(k.dp(6), k.dp(3), k.dp(6), k.dp(3))
            visibility = View.GONE
        }
        val buttons = k.row(
            k.iconButton(R.drawable.ic_camera, T("Translate the whole picture")) { snapshot() },
            k.iconButton(R.drawable.ic_fullscreen, T("Full screen")) { fullScreen() },
            gap = 8,
        )
        val stage = FrameLayout(h.act).apply {
            background = k.round(k.stage, 22, k.line)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            // (the stream's video, under the preview: drawn there by the stream itself, every frame)
            addView(video, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START))
            addView(preview, FrameLayout.LayoutParams(-1, -2))
            // (sized to the picture, not to the stage: a page stretched to "match parent" in a stage
            // that wraps its content keeps the size it had in landscape)
            addView(tvPage, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START))
            addView(stageMsg, FrameLayout.LayoutParams(-1, -1))
            addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
            addView(streamLine, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(0, 0, k.dp(100), 0) })
            addView(buttons, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(k.dp(10), k.dp(10), k.dp(10), k.dp(10)) })
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) }
        }
        preview.tapped = { id -> preview.selected = id }
        preview.overVideo = true
        preview.videoChanged = { stageMessage() }
        pinOver(video, preview)
        showVideo(video) { fullDialog == null }
        pinOver(tvPage, preview)
        add(stage)

        // ---- what is happening: the state, its title, then the source, the translator and the read areas
        statusDot.layoutParams = LinearLayout.LayoutParams(k.dp(8), k.dp(8))
        add(k.row(statusDot, statusText, gap = 8).apply {
            background = k.round(k.panel, 999, k.line)
            setPadding(k.dp(14), k.dp(8), k.dp(14), k.dp(8))
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(18) }
        })
        add(title.apply { setPadding(0, k.dp(10), 0, k.dp(6)) })
        add(glance)
        add(start.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(14) } })
        add(startNote)

        // ---- the quick switches (the desktop header's): over the game, and the live translations
        val overlays = toggleCard(R.drawable.ic_show, T("Overlays"), cfg.bool("overlays_enabled", true)) {
            cfg.put("overlays_enabled", it)
            listTvs()
        }
        val live = toggleCard(R.drawable.ic_translator, T("Live translations"), cfg.bool("live_translations", true)) {
            cfg.put("live_translations", it)
            refresh()
        }
        add(LinearLayout(h.act).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(overlays, LinearLayout.LayoutParams(0, -1, 1f))
            addView(live, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = k.dp(12) })
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(18) }
        })
        add(outputs.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })

        // ---- live translations
        paused = k.badge(T("Paused"))
        val head = k.row(
            View(h.act).apply {
                background = k.round(k.neon, 999)
                layoutParams = LinearLayout.LayoutParams(k.dp(7), k.dp(7))
            },
            k.label(T("Live translations")),
            paused,
            k.grow(View(h.act)),
            k.link(T("clear")) {
                clearedAt = App.core.lines(1).lastOrNull()?.id ?: 0L
                lines()
            },
            k.iconButton(R.drawable.ic_fullscreen, T("Live translations full screen")) { liveFullScreen() },
        )
        add(k.box(14, head, k.gap(6), log).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })
    }

    /** A quick switch as a card: its icon, its switch, its name, and whether it is on. */
    private fun toggleCard(icon: Int, name: String, on: Boolean, changed: (Boolean) -> Unit): View {
        val state = k.text(T(if (on) "Turned on" else "Turned off"), k.base - 1.5f, k.muted)
        lateinit var sw: SwitchRow
        sw = k.switch("", on, small = true) {
            state.text = T(if (it) "Turned on" else "Turned off")
            changed(it)
        }.apply { contentDescription = name }
        return k.column(
            k.row(k.iconChip(icon, k.accentUi, 40, 20), k.grow(View(h.act)), sw, gap = 8),
            k.text(name, k.base + 1f, k.text, k.heavy).apply { setPadding(0, k.dp(10), 0, 0) },
            state,
        ).apply {
            background = k.round(k.panel, 22, k.line)
            setPadding(k.dp(14), k.dp(14), k.dp(14), k.dp(14))
            isClickable = true
            setOnClickListener { sw.performClick() }
        }
    }

    override fun refresh() {
        langs = App.core.languages()
        if (overlayUrl == null) h.io {
            val url = App.core.localViewerUrl()
            if (url != null) h.ui {
                overlayUrl = url
                tvPage.webViewClient = retryingPage(url)
                tvPage.loadUrl(url)
                tvPage.visibility = View.VISIBLE
                // (the TV page draws the translations: the preview's own drawing of them stops)
                preview.drawText = false
            }
        }
        // (without the core's TV page, the preview draws the translations itself: this phone's overlay switch too)
        if (overlayUrl == null) preview.drawText = cfg.bool("device_overlays", true)
        val running = Live.state in listOf(Live.State.STARTING, Live.State.CONNECTING, Live.State.READING)
        // (stopped: the picture goes — the stream's video surface kept its last frame on screen, frozen; hidden, its
        // surface goes with it, and a new one comes when it's shown again for the next stream)
        if (running != wasRunning) {
            wasRunning = running
            video.visibility = if (running) View.VISIBLE else View.INVISIBLE
            if (!running) {
                preview.picture = null
                stageMessage()
            }
        }
        fullState()
        start.text = if (running) T("Stop") else T("Start translating")
        start.background = if (running) k.round(k.panel2, 999, k.muted, 1.5) else k.sunset(999)
        start.setTextColor(if (running) k.text else Color.WHITE)
        start.setCompoundDrawablesRelativeWithIntrinsicBounds(if (running) k.tinted(R.drawable.ic_stop, k.err, 20) else k.tinted(R.drawable.ic_play, Color.WHITE, 20), null, null, null)
        // (what is happening: the state in a few words, and the screen's title)
        val (st, color) = h.status()
        statusText.text = st
        statusText.setTextColor(if (Live.state == Live.State.FAILED) k.err else k.text)
        statusDot.background = k.round(color, 999)
        title.text = when (Live.state) {
            Live.State.READING -> T("Translating")
            Live.State.STARTING, Live.State.CONNECTING -> T("Starting…")
            else -> T("Ready to translate")
        }
        profileChip.text = cfg.activeProfile()?.optString("name").orEmpty().ifEmpty { T("Game profile") }
        val console = Prefs(h.act).console
        startNote.text = when {
            console == "xbox" && Prefs(h.act).xboxWebPlayer -> T("Xbox: Microsoft's Remote Play player opens; keep the phone's screen on while playing.")
            console == "xbox" -> T("Keep VI Translator open while playing (with an Xbox the screen can be off).")
            console == "ps5" -> T("Keep VI Translator open while playing (with a PS5 the screen can be off).")
            console == "card" -> T("Keep the capture card plugged into the phone while playing (the screen can be off).")
            console == "screen" -> T.bi("After starting, open your camera app (USB Camera) full screen: the translations appear over it. The screen must stay on.", "بعد البدء افتح تطبيق الكاميرا (USB Camera) بملء الشاشة: ستظهر الترجمة فوقه. يجب أن تبقى الشاشة شغّالة.")
            else -> T("Choose your console in Source first.")
        }
        val rtl = langs.firstOrNull { it.code == cfg.str("target_lang", "ar") }?.rtl ?: true
        preview.rtl = rtl
        stageMessage()
        glance()
        listTvs()
        paused.visibility = if (cfg.bool("live_translations", true)) View.GONE else View.VISIBLE
        lines()
    }

    private fun stageMessage() {
        stageMsg.removeAllViews()
        val on = Prefs(h.act).preview
        stageMsg.visibility = View.VISIBLE
        when {
            !on -> {
                stageMsg.addView(k.icon(R.drawable.ic_eye_off, k.muted, 28))
                stageMsg.addView(k.text(T("Preview is off"), k.base + 1f, Color.WHITE, k.bold).apply { gravity = Gravity.CENTER; setPadding(0, k.dp(6), 0, 0) })
                stageMsg.addView(k.text(T("Translations keep working. Turn it on to see the game here."), k.base - 1.5f, 0xffa193b5.toInt()).apply { gravity = Gravity.CENTER })
                stageMsg.addView(k.button(T("Turn on preview")) {
                    Prefs(h.act).preview = true
                    h.rerender()
                }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(8) } })
                stageMsg.setBackgroundColor(k.stage)
            }
            preview.picture == null && !VideoOut.drawing -> {
                stageMsg.addView(k.text(T("No picture yet"), k.base + 1f, Color.WHITE, k.bold).apply { gravity = Gravity.CENTER })
                val detail = Live.detail
                val msg = when {
                    // (why it stopped, in full: the status line above is one line)
                    Live.state == Live.State.FAILED && !detail.isNullOrBlank() -> T("Stopped: {reason}", "reason" to detail)
                    Live.state == Live.State.IDLE || Live.state == Live.State.ENDED || Live.state == Live.State.FAILED ->
                        T("Press Start translating: the picture shows here once the console is connected.")
                    // (the capture card: which way it's being read)
                    Live.state == Live.State.CONNECTING && !detail.isNullOrBlank() -> detail
                    else -> T("Waiting for the console's picture…")
                }
                val color = if (Live.state == Live.State.FAILED && !detail.isNullOrBlank()) 0xffff8a80.toInt() else 0xffa193b5.toInt()
                stageMsg.addView(k.text(msg, k.base - 1.5f, color).apply { gravity = Gravity.CENTER; setPadding(k.dp(20), k.dp(4), k.dp(20), 0) })
                stageMsg.background = null
            }
            else -> stageMsg.visibility = View.GONE
        }
    }

    fun picture(b: Bitmap) {
        // (full screen: only it, the Play tab's preview is hidden behind it)
        full?.let {
            it.picture = b
            return
        }
        val had = preview.picture != null
        preview.picture = b
        if (!had) {
            stageMessage()
            // (the phone already sideways when the picture came: full screen now)
            if (h.act.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) turned(true)
        }
    }

    /** The full screen's state pill (what is happening) and its read rate, while it is open. */
    private fun fullState() {
        val t = fullStatus ?: return
        val (st, color) = h.status()
        t.text = if (Live.state == Live.State.READING) T("Translating") else st
        fullDot?.background = k.round(color, 999)
        val r = App.reader
        fullStats?.text = if (r != null && Live.state == Live.State.READING) T("{n} read · {ms} ms", "n" to r.read, "ms" to r.lastMs) else ""
    }

    override fun tick() {
        fullState()
        // (the TVs' online dots: asked again every few seconds)
        if (++ticks % 3 == 0) listTvs()
        val r = App.reader
        stats.text = if (r != null && Live.state == Live.State.READING) T("{n} read · {ms} ms", "n" to r.read, "ms" to r.lastMs) + r.levels.let { if (it.isEmpty()) "" else " · $it" } else ""
        stats.visibility = if (stats.text.isEmpty() || !cfg.bool("fps_badge", false)) View.GONE else View.VISIBLE
        val ss = App.streamStats
        val reading = r != null && Live.state == Live.State.READING
        val line = if (ss != null && reading) ss.line(android.os.SystemClock.elapsedRealtime(), r!!.shown) else ""
        // (the Xbox's Home check, also while paused: what the console says is in front, or why it can't be asked)
        val check = Live.xboxCheck?.takeIf { reading }?.let { T("Xbox in front: {app}", "app" to it) }
        // (the capture card: the picture it sends, "MJPEG 1920x1080@30", and the modes it tried before)
        val card = Live.cardMode?.takeIf { reading }
        streamLine.text = listOf(line, check ?: "", card ?: "").filter { it.isNotEmpty() }.joinToString(" · ")
        streamLine.visibility = if (streamLine.text.isEmpty()) View.GONE else View.VISIBLE
    }

    // ---- what is running, at a glance: the source, the translator and the read areas, each to its screen
    private fun glance() {
        glance.removeAllViews()
        val console = Prefs(h.act).console
        val ps = Ps5.saved(h.act)
        val source = when (console) {
            "ps5" -> if (ps != null) "PlayStation 5 · ${ps.nickname.ifEmpty { ps.host }}" else T("PlayStation 5 (not linked yet)")
            "xbox" -> "Xbox"
            "card" -> T("Capture card")
            "screen" -> T.bi("Phone screen (over USB Camera)", "شاشة الجوال (فوق تطبيق USB Camera)")
            else -> T("Not chosen yet")
        }
        val sourceNote = when {
            console == "ps5" && !Chiaki.available -> T("PS Remote Play isn't in this build of the app.")
            Live.state == Live.State.READING -> T("Reading the game")
            else -> ""
        }
        glance.addView(glanceLine(R.drawable.ic_source, T("Picture source"), source + if (sourceNote.isEmpty()) "" else " · $sourceNote") { h.go("source") })
        val lang = langs.firstOrNull { it.code == cfg.str("target_lang", "ar") }
        val engine = Schema.engineName(cfg.str("engine", "local"))
        glance.addView(glanceLine(R.drawable.ic_translator, T("Language"), (lang?.name ?: cfg.str("target_lang")) + " · " + engine) { h.go("translator") })
        val areas = cfg.areas()
        val names = (0 until areas.length()).map { areas.getJSONObject(it) }.filter { it.optBoolean("enabled", true) && !it.optBoolean("unlisted") }.joinToString(", ") { it.optString("name") }
        glance.addView(glanceLine(R.drawable.ic_areas, T("Read areas"), names.ifEmpty { "—" }) { h.go("areas") })
    }

    private fun glanceLine(icon: Int, key: String, value: String, change: () -> Unit): View =
        k.row(
            k.icon(icon, k.orange, 20),
            k.grow(k.text(value, k.base, k.text).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }),
            k.chevron(),
            gap = 12,
        ).apply {
            contentDescription = "$key: $value"
            minimumHeight = k.dp(44)
            setPadding(0, k.dp(4), 0, k.dp(4))
            isClickable = true
            setOnClickListener { change() }
        }

    // ---- Show on: this phone's overlay and each connected TV, each on or off at once while translating
    private fun listTvs() {
        h.io {
            val list = try { App.core.pairedTvs() } catch (e: Exception) { emptyList() }
            h.ui {
                if (list != tvs || outputs.childCount == 0 || allOffShown != !cfg.bool("overlays_enabled", true)) {
                    tvs = list
                    outputsCard()
                }
            }
        }
    }

    private fun outputsCard() {
        outputs.removeAllViews()
        val ic = k.icon(R.drawable.ic_show, k.accentUi, 20).apply {
            background = k.round(k.accentSoft, 10)
            setPadding(k.dp(8), k.dp(8), k.dp(8), k.dp(8))
            layoutParams = LinearLayout.LayoutParams(k.dp(38), k.dp(38))
            scaleType = android.widget.ImageView.ScaleType.CENTER
        }
        val body = k.column(k.label(T("Show on")))
        body.addView(k.switch(T("Overlays on this phone"), cfg.bool("device_overlays", true), small = true) {
            cfg.put("device_overlays", it, now = true)
        })
        for (tv in tvs) {
            body.addView(k.switch("📺 " + tv.name + if (tv.online == true) "  ●" else "", tv.on, small = true) { on ->
                tvs = tvs.map { t -> if (t.id == tv.id) t.copy(on = on) else t }
                h.io { App.core.setTvOn(tv.id, on) }
            })
        }
        val allOff = !cfg.bool("overlays_enabled", true)
        allOffShown = allOff
        body.addView(k.muted(
            if (allOff) T("Overlays are off for everything: turn on Overlays at the top.") else T("Turn each one on or off at any time, even while translating."),
            small = true,
        ).apply { if (allOff) setTextColor(k.warn) })
        outputs.addView(k.row(ic, k.grow(body), k.link(T("Change")) { h.go("show") }, gap = 12).apply {
            background = k.round(k.panel, 22, k.line)
            setPadding(k.dp(12), k.dp(12), k.dp(8), k.dp(12))
            gravity = android.view.Gravity.TOP
        })
    }

    // ---- the live translations: newest first, the English small above its translation
    override fun lines() {
        val all = App.core.lines(40)
        val ls = all.filter { it.id > clearedAt }.asReversed()
        val rtl = langs.firstOrNull { it.code == cfg.str("target_lang", "ar") }?.rtl ?: true
        // what each area shows now, drawn on the preview (gone when the game's text goes)
        preview.shown = App.core.onScreen()
        full?.shown = preview.shown
        liveFull?.update()
        log.removeAllViews()
        if (ls.isEmpty()) {
            log.addView(k.muted(T("Translations appear here as the game shows text."), small = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, k.dp(14), 0, k.dp(14))
            })
            return
        }
        for (l in ls.take(30)) log.addView(lineView(l, rtl))
    }

    private fun lineView(l: Line, rtl: Boolean) = k.column(
        k.text(l.original, k.base - 1f, k.muted).apply { textDirection = View.TEXT_DIRECTION_LTR },
        k.text(l.translated.ifEmpty { "…" }, k.base + 2.5f, k.text, if (rtl) k.font("Tajawal-Bold.ttf") else k.bold).apply {
            textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
        },
    ).apply {
        setPadding(0, k.dp(8), 0, k.dp(8))
        background = k.round(Color.TRANSPARENT, 0)
    }

    private fun snapshot() {
        Snaps.take(h) { snap, err ->
            if (snap != null) Snaps.got(h, snap)
            else android.widget.Toast.makeText(h.act, T("Could not translate the picture: {e}", "e" to (err ?: "")), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** The live translations full screen, upright or sideways, with the text size to choose (LiveFull). */
    private fun liveFullScreen() {
        val rtl = langs.firstOrNull { it.code == cfg.str("target_lang", "ar") }?.rtl ?: true
        val f = LiveFull(h.act, k, rtl) { App.core.lines(LiveFull.MAX_LINES).filter { it.id > clearedAt } }
        f.onClose = { liveFull = null }
        liveFull = f
        f.show()
    }

    override fun close() {
        fullDialog?.dismiss()
        tvPage.destroy()
    }

    // ---- start / stop (the phone connects to the console; the desktop reads a window)
    private fun startOrStop() {
        val running = Live.state in listOf(Live.State.STARTING, Live.State.CONNECTING, Live.State.READING)
        if (running) {
            TranslateService.stop(h.act)
            return
        }
        when (Prefs(h.act).console) {
            "ps5" -> TranslateService.start(h.act, TranslateService.Source.PS5)
            "xbox" -> if (Prefs(h.act).xboxWebPlayer) XboxActivity.open(h.act) else TranslateService.start(h.act, TranslateService.Source.XBOX)
            // (the card is a camera to Android: its permission first, then MainActivity starts it)
            // (and the microphone's for its sound, asked once with it: without it, the picture alone)
            "card" -> {
                val ask = listOfNotNull(
                    android.Manifest.permission.CAMERA.takeIf { h.act.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED },
                    android.Manifest.permission.RECORD_AUDIO.takeIf {
                        Prefs(h.act).cardSound && !Prefs(h.act).cardSoundAsked && h.act.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    },
                )
                if (ask.isEmpty()) TranslateService.start(h.act, TranslateService.Source.CARD)
                else {
                    if (android.Manifest.permission.RECORD_AUDIO in ask) Prefs(h.act).cardSoundAsked = true
                    h.act.requestPermissions(ask.toTypedArray(), MainActivity.ASK_CAMERA)
                }
            }
            // ("Phone screen": the permission to draw over other apps, then Android's screen capture request)
            "screen" -> {
                if (!android.provider.Settings.canDrawOverlays(h.act)) {
                    android.widget.Toast.makeText(h.act, T.bi("Allow “Display over other apps” for VI Translator, then press Start again.", "اسمح بـ«العرض فوق التطبيقات الأخرى» لـ VI Translator ثم اضغط ابدأ مرة أخرى."), android.widget.Toast.LENGTH_LONG).show()
                    h.act.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + h.act.packageName)))
                } else (h.act as? MainActivity)?.askScreenCapture()
            }
            else -> h.go("source")
        }
    }

    /**
     * The phone turned sideways ([landscape]) or upright again. Sideways, the Play tab's picture is
     * as wide as the screen, so its bottom (where the subtitles and their translations are) is below
     * the screen's edge: the picture opens full screen instead, whole, with its translations. Turned
     * upright again, that full screen closes (the one opened with its button stays).
     */
    fun turned(landscape: Boolean) {
        if (landscape) {
            if (fullDialog == null && preview.picture != null && Prefs(h.act).preview) fullScreen(byTurning = true)
        } else if (fullByTurning) {
            fullDialog?.dismiss()
        }
    }

    /**
     * The picture full screen, sideways (the desktop's full-screen preview), centred, with what each
     * area shows now drawn over it (Core.onScreen: gone when the game's text goes). The preview's
     * frames reach it through [picture], at up to the screen's width (the Play tab's smaller preview
     * takes them at half size); the Play tab's own preview waits meanwhile. Opened by turning the
     * phone ([byTurning]): it follows the phone, and closes when it's upright again.
     */
    /**
     * The core's page drawn at the sizes it asks for, as on the desktop: a web view's text otherwise
     * follows the phone's font size setting, and never goes under 8 px — over the small preview the
     * game's words are 5 or 6 px high, and their Arabic came out half as big again as the English.
     */
    private fun overlaySizes(s: android.webkit.WebSettings) {
        s.textZoom = 100
        s.minimumFontSize = 1
        s.minimumLogicalFontSize = 1
    }

    /** Keeps [page] (in the same FrameLayout as [picture]) exactly over the picture: its size and place. */
    /** [v]'s surface given to the stream to draw its video in ([VideoOut]) while it's there, when [mine] says it's the one shown. */
    private fun showVideo(v: android.view.SurfaceView, mine: () -> Boolean) {
        v.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                if (mine()) VideoOut.set(holder.surface)
            }

            override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
                VideoOut.clear(holder.surface)
            }
        })
    }

    private fun pinOver(page: View, picture: View) {
        picture.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
            val lp = page.layoutParams as FrameLayout.LayoutParams
            // (from the left edge, whatever the app's language: in Arabic the layout runs right to left, START is
            // the right edge, and the left margin was dropped — the page sat one black bar's width to the right of
            // a picture narrower than the screen, its translations off their lines)
            val left = Gravity.TOP or Gravity.LEFT
            if (lp.width != r - l || lp.height != b - t || lp.leftMargin != v.left || lp.topMargin != v.top || lp.gravity != left) {
                lp.gravity = left
                lp.width = r - l
                lp.height = b - t
                lp.leftMargin = v.left
                lp.topMargin = v.top
                page.post { page.layoutParams = lp }
            }
        }
    }

    /**
     * The overlay page's loader: a page that didn't load (the core's server slow to answer, the app just
     * started) is loaded again a second later, its error page never shown over the picture.
     */
    private fun retryingPage(url: String) = object : android.webkit.WebViewClient() {
        private var failed = false

        override fun onPageStarted(view: android.webkit.WebView, started: String?, favicon: android.graphics.Bitmap?) {
            failed = false
        }

        override fun onReceivedError(view: android.webkit.WebView, request: android.webkit.WebResourceRequest, error: android.webkit.WebResourceError) {
            if (!request.isForMainFrame) return
            failed = true
            view.visibility = View.INVISIBLE
            view.postDelayed({ view.loadUrl(url) }, 1000)
        }

        override fun onPageFinished(view: android.webkit.WebView, loaded: String?) {
            if (failed) return
            if (view.visibility == View.INVISIBLE) view.visibility = View.VISIBLE
        }
    }

    private fun fullScreen(byTurning: Boolean = false) {
        if (fullDialog != null) return
        val d = Dialog(h.act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        // As on the desktop: the translations over the picture are the core's own drawing (its TV page:
        // game pages, menus, the map and the buttons as well as the lines), the same size as the picture.
        // (asked here too: the Play tab's copy comes later, from its first refresh)
        val url = overlayUrl ?: App.core.localViewerUrl()
        val big = PreviewView(k, cfg).apply {
            picture = preview.picture
            shown = preview.shown
            rtl = preview.rtl
            // (without the core's page, the picture draws the lines itself)
            drawText = url == null
            overVideo = true
        }
        // (the stream's video full screen, under the picture: see the Play tab's)
        val bigVideo = android.view.SurfaceView(h.act)
        showVideo(bigVideo) { true }
        val page = url?.let { u ->
            @android.annotation.SuppressLint("SetJavaScriptEnabled")
            val w = android.webkit.WebView(h.act).apply {
                setBackgroundColor(Color.TRANSPARENT)
                settings.javaScriptEnabled = true
                overlaySizes(settings)
                isClickable = false
                isFocusable = false
                webViewClient = retryingPage(u)
                loadUrl(u)
            }
            w
        }
        // (the controls over the picture: close and snapshot at one end, the state at the other; a tap on the
        // picture hides or shows them, and they hide by themselves after a few seconds)
        val dot = View(h.act).apply { layoutParams = LinearLayout.LayoutParams(k.dp(8), k.dp(8)) }
        val stText = k.text("", k.base - 1f, Color.WHITE, k.bold).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = k.dp(260) }
        val fps = k.text("", k.base - 1f, Color.WHITE, k.bold).apply {
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            textDirection = View.TEXT_DIRECTION_LTR
        }
        fun round(icon: Int, desc: String, click: () -> Unit) = k.iconButton(icon, desc, click).apply {
            setImageDrawable(k.tinted(icon, Color.WHITE, 22))
            background = k.round(0x66000000, 999, 0x33ffffff)
            layoutParams = LinearLayout.LayoutParams(k.dp(52), k.dp(52))
        }
        val buttons = k.row(
            round(R.drawable.ic_camera, T("Translate the whole picture")) { snapshot() },
            // (close at the screen's edge)
            round(R.drawable.ic_close, T("Close")) { d.dismiss() },
            gap = 10,
        )
        val state = k.row(fps, k.row(dot, stText, gap = 8).apply {
            background = k.round(0x88000000.toInt(), 999, 0x33ffffff)
            setPadding(k.dp(14), k.dp(10), k.dp(16), k.dp(10))
        }, gap = 14)
        val controls = FrameLayout(h.act).apply {
            layoutDirection = if (T.rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            addView(state, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
            addView(buttons, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
            setPadding(k.dp(20), k.dp(16), k.dp(20), k.dp(16))
            // (clear of the system bars and a camera cutout: a navigation bar at the side in landscape,
            // a punch hole at the top, would cover the close button and the state otherwise)
            setOnApplyWindowInsetsListener { v, insets ->
                val (l, t, r) = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    // (the bars are hidden: their room while a swipe shows them, and the cutout's)
                    val i = insets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.displayCutout()).let { c ->
                        val b = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                        android.graphics.Insets.max(c, b)
                    }
                    Triple(i.left, i.top, i.right)
                } else {
                    @Suppress("DEPRECATION")
                    Triple(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight)
                }
                v.setPadding(k.dp(20) + l, k.dp(16) + t, k.dp(20) + r, k.dp(16))
                insets
            }
        }
        val hide = Runnable { controls.animate().alpha(0f).setDuration(250).withEndAction { controls.visibility = View.GONE } }
        fun showControls() {
            controls.animate().cancel()
            controls.visibility = View.VISIBLE
            controls.alpha = 1f
            controls.removeCallbacks(hide)
            controls.postDelayed(hide, 4000)
        }
        // (the page exactly over the picture: given the picture's size and place each time it's laid out;
        // a touch on the controls goes to them, any other one to the picture: it hides or shows them)
        val root = object : FrameLayout(h.act) {
            override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
                if (controls.visibility == View.VISIBLE) {
                    val hit = android.graphics.Rect()
                    for (v in listOf(buttons, state)) {
                        v.getGlobalVisibleRect(hit)
                        if (hit.contains(ev.rawX.toInt(), ev.rawY.toInt())) return false
                    }
                }
                return true
            }
        }.apply {
            setBackgroundColor(Color.BLACK)
            addView(bigVideo, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START))
            addView(big, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            page?.let { addView(it, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START)) }
            addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            setOnClickListener { if (controls.visibility == View.VISIBLE) hide.run() else showControls() }
        }
        fullControls = controls
        fullStatus = stText
        fullDot = dot
        fullStats = fps
        fullState()
        showControls()
        pinOver(bigVideo, big)
        page?.let { pinOver(it, big) }
        d.setContentView(root)
        val before = h.act.requestedOrientation
        if (!byTurning) h.act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        d.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        d.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        // (the system bars hidden, as a video player does: a swipe from the edge shows them for a moment;
        // a navigation bar left showing covered the picture's bottom, or the close button at the side)
        d.window?.let { w ->
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                w.attributes = w.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false)
                w.insetsController?.let { c ->
                    c.hide(android.view.WindowInsets.Type.systemBars())
                    c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                w.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            }
        }
        val dm = h.act.resources.displayMetrics
        Reader.previewWidth = maxOf(dm.widthPixels, dm.heightPixels).coerceIn(Reader.PREVIEW_WIDTH, 1920)
        full = big
        fullDialog = d
        fullByTurning = byTurning
        d.setOnDismissListener {
            full = null
            fullControls = null
            fullStatus = null
            fullDot = null
            fullStats = null
            fullDialog = null
            fullByTurning = false
            Reader.previewWidth = Reader.PREVIEW_WIDTH
            page?.destroy()
            // (the video back on the Play tab's preview)
            video.holder.surface?.takeIf { it.isValid }?.let { VideoOut.set(it) }
            if (!byTurning) h.act.requestedOrientation = before
            big.picture?.let { preview.picture = it }
        }
        d.show()
    }
}
