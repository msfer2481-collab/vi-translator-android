package app.vitranslator.phone.ui

import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.vitranslator.phone.App
import app.vitranslator.phone.Lang
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.R
import app.vitranslator.phone.Updater
import app.vitranslator.phone.core.CoreListener
import app.vitranslator.phone.run.Live
import app.vitranslator.phone.run.TranslateService
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The app, as a phone app: one screen at a time over a floating bottom bar (Home, Translator, Source,
 * Show on, More). Home shows what is happening and starts or stops translating, with the picture and
 * the live translations; More leads to the less-used screens (Game profile, Read areas, Game pages,
 * Snapshot) and the app's own settings.
 */
class MainActivity : Activity(), Live.Watcher, CoreListener, Host {
    override lateinit var k: Kit
    override val cfg = Cfg(App.core)
    override val act: Activity get() = this
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool()

    private lateinit var body: FrameLayout
    private lateinit var savedLabel: TextView
    private lateinit var updateBar: LinearLayout
    private lateinit var bar: LinearLayout

    /** the screen shown: one of the bottom bar's, or one of More's (shown with a way back to More) */
    private var screen = "home"
    private var panel: Panel? = null
    private var coreStatus: String? = null
    private var loaded = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(Lang.wrap(base))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = Prefs(this)
        screen = (savedInstanceState?.getString("screen") ?: prefs.lastScreen).takeIf { it in SCREENS } ?: "home"
        T.load(this, prefs.uiLanguage.ifEmpty { "en" })
        k = Kit(this, prefs.dark)
        window.decorView.setBackgroundColor(k.bg)
        setContentView(FrameLayout(this).apply { setBackgroundColor(k.bg) })
        // the settings come from the core (its files): a moment off the main thread, then the screen
        io {
            val json = try {
                cfg.loadBlocking()
            } catch (e: Exception) {
                org.json.JSONObject()
            }
            ui {
                cfg.set(json)
                // the interface language and the theme are the desktop's settings; the phone's language picks the first
                var lang = cfg.str("ui_lang")
                if (lang.isEmpty()) {
                    T.load(this, "en")
                    lang = T.fromLocale(Locale.getDefault())
                    cfg.put("ui_lang", lang)
                }
                val dark = cfg.str("theme", "dark") != "light"
                if (lang != prefs.uiLanguage || dark != prefs.dark) {
                    prefs.uiLanguage = lang
                    prefs.dark = dark
                    cfg.flush()
                    recreate()
                    return@ui
                }
                loaded = true
                build()
                debugOptions(intent)
                offerCrash()
            }
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    /** what to do once the camera's permission is given (asked with [ASK_CAMERA_USB]) */
    var afterCamera: (() -> Unit)? = null

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == ASK_MIC) return
        if (requestCode == ASK_CAMERA_USB) {
            val then = afterCamera
            afterCamera = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) then?.invoke()
            else android.widget.Toast.makeText(this, T("The capture card needs the camera permission: Android lists capture cards as cameras."), android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode != ASK_CAMERA) return
        val camera = permissions.indexOf(Manifest.permission.CAMERA)
        if (camera < 0 || grantResults.getOrNull(camera) == PackageManager.PERMISSION_GRANTED) {
            TranslateService.start(this, TranslateService.Source.CARD)
        } else {
            android.widget.Toast.makeText(this, T("The capture card needs the camera permission: Android lists capture cards as cameras."), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("screen", screen)
    }

    // ---- the frame of the screen

    private fun build() {
        cfg.saved = { ok ->
            savedLabel.text = if (ok) T("Saved ✓") else T("Save failed")
            savedLabel.visibility = View.VISIBLE
            main.removeCallbacks(clearSaved)
            main.postDelayed(clearSaved, 1500)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        updateBar = k.row().apply {
            background = k.round(k.accentSoft, 0)
            setPadding(k.dp(16), k.dp(8), k.dp(16), k.dp(8))
            visibility = View.GONE
        }
        column.addView(updateBar)
        body = FrameLayout(this)
        column.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        bar = bottomBar()
        savedLabel = k.text("", k.base - 2f, k.text, k.bold).apply {
            background = k.round(k.panel2, 999, k.line)
            setPadding(k.dp(12), k.dp(6), k.dp(12), k.dp(6))
            visibility = View.GONE
        }
        // (the screens scroll under the floating bar: their content ends above it, see open())
        val root = FrameLayout(this).apply {
            setBackgroundColor(k.bg)
            layoutDirection = if (T.rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            addView(column, FrameLayout.LayoutParams(-1, -1))
            addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(k.dp(14), 0, k.dp(14), k.dp(10)) })
            addView(savedLabel, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = k.dp(8) })
        }
        root.clearOfSystemBars()
        setContentView(root)
        window.statusBarColor = k.bg
        window.navigationBarColor = k.bg
        @Suppress("DEPRECATION")
        if (!k.dark) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        showScreen()
        changed()
        showUpdate()
    }

    private val clearSaved = Runnable {
        savedLabel.text = ""
        savedLabel.visibility = View.GONE
    }

    /** The bottom bar's screens, in the order they show (the start of the bar first). */
    private val barItems = listOf(
        Triple("home", "Home", R.drawable.ic_home),
        Triple("translator", "Translator", R.drawable.ic_translator),
        Triple("source", "Source", R.drawable.ic_source),
        Triple("show", "Show on", R.drawable.ic_show),
        Triple("more", "More", R.drawable.ic_more),
    )

    /** The floating bottom bar: a pill over the screen's bottom, the screen shown lit. */
    private fun bottomBar(): LinearLayout {
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = k.round(k.panel2, 999, k.line)
            elevation = k.dp(10).toFloat()
            setPadding(k.dp(6), k.dp(6), k.dp(6), k.dp(6))
        }
        for ((id, label, _) in barItems) {
            val t = k.text(T(label), k.base - 2.5f, k.muted, k.bold).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                compoundDrawablePadding = k.dp(3)
                setPadding(k.dp(2), k.dp(8), k.dp(2), k.dp(7))
                minHeight = k.dp(56)
                tag = id
                contentDescription = T(label)
                isClickable = true
                setOnClickListener { go(id) }
            }
            b.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return b
    }

    /** The bar's item for [screen] lit (More for More's own screens). */
    private fun paintBar() {
        val lit = if (screen in barItems.map { it.first }) screen else "more"
        for (i in 0 until bar.childCount) {
            val t = bar.getChildAt(i) as TextView
            val on = t.tag == lit
            val icon = barItems[i].third
            t.setTextColor(if (on) k.accentUi else k.muted)
            t.setCompoundDrawablesRelativeWithIntrinsicBounds(null, k.tinted(icon, if (on) k.accentUi else k.muted, 22), null, null)
            t.background = if (on) k.round(k.accentSoft, 999, (k.accentUi and 0x00ffffff) or 0x55000000) else null
            t.isSelected = on
        }
    }

    private fun showScreen() {
        Prefs(this).lastScreen = screen
        paintBar()
        body.removeAllViews()
        panel?.close()
        App.reader?.preview = null
        val p = when (screen) {
            "home" -> PlayPanel(this)
            "translator" -> TranslatorPanel(this)
            "show" -> ShowPanel(this)
            "more" -> MorePanel(this)
            "snapshot" -> SnapshotPanel(this)
            "profile" -> ProfilePanel(this)
            "areas" -> AreasPanel(this)
            "pages" -> PagesPanel(this)
            else -> SourcePanel(this)
        }
        open(p, sub = screen in MORE_SCREENS)
        followBack()
    }

    private fun open(p: Panel, sub: Boolean) {
        panel = p
        val page = k.column()
        // (More's screens: their name, and the way back to More)
        if (sub) page.addView(backRow())
        page.addView(p.view, LinearLayout.LayoutParams(-1, -2))
        // (the end of the content clear of the floating bar)
        page.setPadding(k.dp(16), k.dp(if (sub) 4 else 8), k.dp(16), k.dp(110))
        body.addView(k.scroll(page), FrameLayout.LayoutParams(-1, -1))
        p.refresh()
        wirePreview()
    }

    private fun backRow(): View {
        val title = MORE_TITLES[screen] ?: ""
        val back = k.iconButton(R.drawable.ic_chevron, T("More")) { go("more") }.apply {
            // (the chevron points back: to the start of the screen)
            if (!T.rtl) scaleX = -1f
        }
        return k.row(back, k.grow(k.text(T(title), k.base + 9f, k.text, k.heavy)), gap = 12).apply {
            setPadding(0, k.dp(12), 0, k.dp(4))
        }
    }

    /** Back from [screen]: More's screens to More, the others to Home (Home leaves the app). False on Home. */
    private fun back(): Boolean = when {
        !loaded || screen == "home" -> false
        screen in MORE_SCREENS -> {
            go("more")
            true
        }
        else -> {
            go("home")
            true
        }
    }

    /**
     * Android 13 and later: back (the gesture too, which no longer calls onBackPressed) goes through
     * this callback while a screen other than Home shows; on Home none is registered, so back leaves
     * the app as the system does it (with its predictive animation).
     */
    private var backCallback: Any? = null

    private fun followBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val d = onBackInvokedDispatcher
        val wanted = loaded && screen != "home"
        val cb = backCallback as? android.window.OnBackInvokedCallback
        if (wanted && cb == null) {
            val c = android.window.OnBackInvokedCallback { back() }
            d.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, c)
            backCallback = c
        } else if (!wanted && cb != null) {
            d.unregisterOnBackInvokedCallback(cb)
            backCallback = null
        }
    }

    // (before Android 13: the back button)
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!back()) @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---- Host
    override fun go(tab: String) {
        if (!loaded) return
        screen = tab.takeIf { it in SCREENS } ?: "home"
        showScreen()
    }

    override fun rerender() {
        if (screen != "home") showScreen() else panel?.refresh()
    }

    override fun setDark(dark: Boolean) {
        if (dark == k.dark) return
        cfg.put("theme", if (dark) "dark" else "light", now = true)
        Prefs(this).dark = dark
        recreate()
    }

    override fun previewChanged() {
        panel?.refresh()
        wirePreview()
    }

    override fun io(block: () -> Unit) {
        pool.execute(block)
    }

    override fun ui(block: () -> Unit) {
        main.post(block)
    }

    override fun pickLanguage() {
        k.pick(T("App language"), T.langs.map { it.code to it.name }, T.code) { code ->
            cfg.put("ui_lang", code, now = true)
            Prefs(this).uiLanguage = code
            recreate()
        }
    }

    // ---- what's happening

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // (the phone turned sideways on Play: the picture full screen, as a video player does)
        if (loaded) (panel as? PlayPanel)?.turned(newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
    }

    override fun onResume() {
        super.onResume()
        Live.watch(this)
        App.core.setListener(this)
        main.post(tick)
        Updater.check(this) { main.post { showUpdate() } }
        if (loaded) {
            changed()
            showUpdate()
            wirePreview()
        }
    }

    override fun onPause() {
        Live.unwatch(this)
        App.core.setListener(null)
        main.removeCallbacks(tick)
        App.reader?.preview = null
        cfg.flush()
        super.onPause()
    }

    override fun onDestroy() {
        panel?.close()
        super.onDestroy()
    }

    /** The preview gets frames while it is on screen and switched on. */
    private fun wirePreview() {
        val p = panel as? PlayPanel
        App.reader?.preview = if (
            p != null && Prefs(this).preview && TranslateService.instance?.capturingPhoneScreen != true
        ) { bmp: Bitmap ->
            main.post {
                p.picture(bmp)
                App.reader?.previewDrawn()
            }
        } else null
    }

    private val tick = object : Runnable {
        override fun run() {
            if (loaded) {
                panel?.tick()
                if (panel is PlayPanel && App.reader != null && App.reader?.preview == null && Prefs(this@MainActivity).preview) wirePreview()
            }
            main.postDelayed(this, 1000)
        }
    }

    /** What is happening now, in a few words, and its colour (Home's status). */
    override fun status(): Pair<String, Int> = when (Live.state) {
        Live.State.IDLE -> (coreStatus ?: T("Ready")) to k.muted
        Live.State.STARTING -> T("Starting…") to k.warn
        // (the card: what's being tried shows on Home's picture)
        Live.State.CONNECTING -> (if (Prefs(this).console == "card") T("Opening the capture card…") else T("Connecting to the PS5…")) to k.warn
        Live.State.READING -> when {
            Live.cantDisplay -> T("The PS5 is showing something Remote Play can't stream") to k.ok
            Live.xboxHome -> T("Paused while the Xbox shows Home (so the game keeps HDR and Atmos)") to k.warn
            else -> (coreStatus ?: T("Translating")) to k.ok
        }
        Live.State.ENDED -> (T("Stopped") + (Live.detail?.let { " ($it)" } ?: "")) to k.muted
        Live.State.FAILED -> T("Stopped: {reason}", "reason" to (Live.detail ?: "")) to k.err
    }

    override fun changed() {
        if (!loaded) return
        if (Live.state == Live.State.READING) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        panel?.refresh()
    }

    override fun askPin(incorrect: Boolean) {
        val e = k.input("", T("Passcode"), password = true) {}
        var d: android.app.Dialog? = null
        d = k.dialog(
            k.card(
                18,
                k.text(T(if (incorrect) "Wrong passcode: try again" else "The PS5 asks for the account's passcode"), k.base + 0.5f),
                k.gap(12), e, k.gap(12),
                k.button(T("OK"), primary = true) {
                    TranslateService.instance?.pin(e.text.toString())
                    d?.dismiss()
                },
            ),
        )
        d.show()
    }

    override fun linesChanged() {
        main.post { if (loaded) panel?.lines() }
    }

    override fun status(message: String) {
        main.post {
            coreStatus = message.ifBlank { null }
            changed()
        }
    }

    private fun showUpdate() {
        if (!loaded) return
        val r = Updater.available
        updateBar.removeAllViews()
        updateBar.visibility = if (r != null) View.VISIBLE else View.GONE
        if (r == null) return
        val text = when (Updater.state) {
            Updater.State.DOWNLOADING -> T("Downloading the update…")
            Updater.State.INSTALLING -> T("Installing…")
            Updater.State.FAILED -> T("The update failed: try again")
            Updater.State.IDLE -> T("Version {v} is available.", "v" to r.version)
        }
        updateBar.addView(k.grow(k.text(text, k.base - 1f)))
        updateBar.addView(k.button(T("Update now"), primary = true) { Updater.install(this, r) { main.post { showUpdate() } } })
    }

    /** If the app ended with a crash last time: offer to copy the report (nothing is sent by itself). */
    private fun offerCrash() {
        val report = app.vitranslator.phone.Crashes.take(this) ?: return
        var d: android.app.Dialog? = null
        d = k.dialog(k.card(18,
            k.text(T("VI Translator closed unexpectedly last time"), k.base + 0.5f, k.text, k.bold),
            k.muted(T("Copy the details and send them to the developer, so the problem can be fixed."), small = true).apply { setPadding(0, k.dp(8), 0, 0) },
            k.gap(14),
            k.row(
                k.grow(k.button(T("Not now")) { d?.dismiss() }),
                k.grow(k.button(T("Copy the details"), primary = true) {
                    val cm = getSystemService(android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("VI Translator crash", report))
                    android.widget.Toast.makeText(this, T("Copied."), android.widget.Toast.LENGTH_SHORT).show()
                    d?.dismiss()
                }),
            ),
        ))
        d.show()
    }

    // ---- debug builds, for emulators: --es advertise 10.0.2.2:8791 (the stand-in core), --es fake_ps5 <address>, --es mode, --es tab
    private fun debugOptions(i: Intent?) {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        i?.getStringExtra("advertise")?.let { a -> (App.core as? app.vitranslator.phone.core.StubCore)?.advertise = a }
        i?.getStringExtra("fake_ps5")?.let { host ->
            app.vitranslator.phone.ps.Ps5.save(this, app.vitranslator.phone.ps.PsConsole(host, "fake PS5", ByteArray(6), "0123abcd".toByteArray() + ByteArray(8), ByteArray(16)))
            panel?.refresh()
        }
        i?.getStringExtra("bench_translate")?.let { app.vitranslator.phone.run.TranslateBench.run(this, it) }
        i?.getStringExtra("demo_text")?.let { app.vitranslator.phone.run.TranslateBench.demo(it) }
        i?.getStringExtra("read_pages")?.let { app.vitranslator.phone.run.TranslateBench.readPages(this, it) }
        if (i?.hasExtra("ps5_steps") == true) Ps5Link.showSteps = i.getBooleanExtra("ps5_steps", false)
        i?.getStringExtra("mode")?.let { if (it == "play") go("home") }
        i?.getStringExtra("tab")?.let { go(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (loaded) debugOptions(intent)
    }

    @Suppress("DEPRECATION")
    internal fun requestPhoneScreen() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, T("Allow VI Translator to display over other apps."), Toast.LENGTH_LONG).show()
            startActivityForResult(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                ASK_SCREEN_OVERLAY,
            )
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(manager.createScreenCaptureIntent(), ASK_PHONE_SCREEN)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            ASK_SCREEN_OVERLAY -> if (Settings.canDrawOverlays(this) && Prefs(this).console == "phone") requestPhoneScreen()
            ASK_PHONE_SCREEN -> if (resultCode == RESULT_OK && data != null && Prefs(this).console == "phone") {
                cfg.flush { saved ->
                    if (isFinishing || isDestroyed || Prefs(this).console != "phone") return@flush
                    if (!saved) {
                        Toast.makeText(this, T("Could not save the game profile."), Toast.LENGTH_LONG).show()
                        return@flush
                    }
                    try {
                        TranslateService.startPhoneScreen(this, data)
                    } catch (e: IllegalStateException) {
                        Toast.makeText(this, T("Open VI Translator and start Phone Screen again."), Toast.LENGTH_LONG).show()
                    } catch (e: SecurityException) {
                        Toast.makeText(this, T("Screen capture permission is needed."), Toast.LENGTH_LONG).show()
                    }
                }
            }
            else -> panel?.result(requestCode, resultCode, data)
        }
    }

    companion object {
        /** More's screens, with their names */
        val MORE_TITLES = mapOf("profile" to "Game profile", "areas" to "Read areas", "pages" to "Game pages", "snapshot" to "Snapshot")
        val MORE_SCREENS = MORE_TITLES.keys
        val SCREENS = setOf("home", "translator", "source", "show", "more") + MORE_SCREENS

        /** the camera permission, asked for when translating from a capture card starts */
        const val ASK_CAMERA = 3
        const val ASK_MIC = 4

        /** the camera's permission asked before a USB capture card's (Source › Allow USB access) */
        const val ASK_CAMERA_USB = 5
        private const val ASK_SCREEN_OVERLAY = 61
        private const val ASK_PHONE_SCREEN = 62
    }
}

/** What the panels get from the screen around them. */
interface Host {
    val k: Kit
    val cfg: Cfg
    val act: Activity

    /** to a screen: home, translator, source, show, more, or More's profile, areas, pages, snapshot */
    fun go(tab: String)

    /** draw the screen again */
    fun rerender()

    /** what is happening now, in a few words, and its colour */
    fun status(): Pair<String, Int>

    /** the light or dark look (the app starts again in it) */
    fun setDark(dark: Boolean)

    /** the Preview switch changed: the picture on Home follows it */
    fun previewChanged()

    fun io(block: () -> Unit)
    fun ui(block: () -> Unit)
    fun pickLanguage()
}

/** A screen's content: its view, drawn again on [refresh]. */
abstract class Panel(val h: Host) {
    val k get() = h.k
    val cfg get() = h.cfg
    val view: LinearLayout = LinearLayout(h.act).apply { orientation = LinearLayout.VERTICAL }

    /** the settings or the state changed: show them */
    open fun refresh() {}

    /** every second while on screen */
    open fun tick() {}

    /** the lines read and translated changed */
    open fun lines() {}

    open fun result(requestCode: Int, resultCode: Int, data: Intent?) {}
    open fun close() {}

    fun add(v: View) = view.addView(v)

    /** a locked built-in profile's note, with "Make a copy" (the desktop's .lock-note) */
    fun lockNote(): View? {
        if (!cfg.locked()) return null
        val p = cfg.activeProfile() ?: return null
        return k.row(
            k.icon(R.drawable.ic_lock, k.accentUi, 18),
            k.grow(k.text(T("“{name}” is built in and can't be changed.", "name" to p.optString("name")), k.base - 1f, k.text, k.bold)),
            k.button(T("Make a copy"), primary = true) {
                cfg.copyProfile(cfg.activeProfile()!!)
                h.rerender()
            },
            gap = 10,
        ).apply {
            background = k.round(k.accentSoft, 12, k.accentUi)
            setPadding(k.dp(12), k.dp(10), k.dp(10), k.dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) }
        }
    }

}
