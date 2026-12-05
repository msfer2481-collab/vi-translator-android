package app.vitranslator.phone.run

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import app.vitranslator.phone.App
import app.vitranslator.phone.Lang
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.R
import app.vitranslator.phone.core.RustCore
import app.vitranslator.phone.screen.PhoneScreenCapture
import app.vitranslator.phone.screen.ScreenOverlay
import app.vitranslator.phone.read.BitmapFrame
import app.vitranslator.phone.read.Reader
import app.vitranslator.phone.ps.Ps5
import app.vitranslator.phone.ps.PsStream
import app.vitranslator.phone.ps.chiaki.Chiaki
import app.vitranslator.phone.ps.chiaki.VideoResolutionPreset
import app.vitranslator.phone.ui.MainActivity
import app.vitranslator.phone.ui.T
import app.vitranslator.phone.xbox.XboxAuth
import app.vitranslator.phone.xbox.XboxConsole
import app.vitranslator.phone.xbox.XboxStream
import app.vitranslator.core.XboxHomeAction
import app.vitranslator.core.XboxHomeWatch
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Translating: keeps the phone at it while its screen is off (PS5, Xbox) or on another app: the core's
 * TV page served on the home network, the reading of the game, and the PS5 or Xbox stream. A notification
 * says so, with Stop.
 */
class TranslateService : Service(), PsStream.Listener, XboxStream.Listener {
    enum class Source { PS5, XBOX, CARD, PHONE_SCREEN }

    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var wifiLowLatency: WifiManager.WifiLock? = null
    private var stream: PsStream? = null
    private var xbox: XboxStream? = null
    /** the Xbox's stream paused while the console shows Home (so games keep HDR and Atmos on the TV) */
    private var homeWatch: XboxHomeWatch? = null
    private var homeThread: Thread? = null
    private var card: app.vitranslator.phone.card.CardStream? = null
    private var cardAudio: app.vitranslator.phone.card.CardAudio? = null
    private var source: Source? = null
    private var phoneScreen: PhoneScreenCapture? = null
    private var phoneOverlay: ScreenOverlay? = null
    internal val capturingPhoneScreen: Boolean get() = source == Source.PHONE_SCREEN
    /** the Remote Play stream's options (the core's Streaming settings), read as translating starts */
    @Volatile
    private var streamOptions = app.vitranslator.phone.read.StreamOptions()

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var projected: ImageReader? = null
    private var projectThread: HandlerThread? = null

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(Lang.wrap(base))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PHONE_SCREEN -> {
                if (source != null) return START_NOT_STICKY
                try {
                    foreground(projecting = true, phone = true)
                    val data = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<Intent>(EXTRA_DATA)
                    }
                    val capture = PhoneScreenCapture(
                        this,
                        onStopped = {
                            Live.set(Live.State.ENDED, null)
                            stopSelf()
                        },
                        onFailure = ::phoneScreenFailed,
                        onVisibility = { phoneOverlay?.setVisible(it) },
                        onViewport = { width, height, viewport -> phoneOverlay?.fit(width, height, viewport) },
                        onSingleAppConfirmed = { phoneOverlay?.finishProbe() },
                    )
                    phoneScreen = capture
                    capture.authorize(Activity.RESULT_OK, checkNotNull(data))
                    begin(Source.PHONE_SCREEN)
                } catch (e: Exception) {
                    phoneScreenFailed(e)
                }
                return START_NOT_STICKY
            }
            ACTION_PROJECT -> {
                if (source == Source.PHONE_SCREEN) return START_NOT_STICKY
                foreground(true)
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                @Suppress("DEPRECATION")
                val rect = intent.getParcelableExtra<Rect>(EXTRA_RECT)
                if (data != null && rect != null) startProjection(code, data, rect)
                return START_NOT_STICKY
            }
        }
        val s = Source.valueOf(intent?.getStringExtra(EXTRA_SOURCE) ?: Source.PS5.name)
        if (s == Source.PHONE_SCREEN || source == Source.PHONE_SCREEN) return START_NOT_STICKY
        foreground(false, camera = s == Source.CARD)
        if (source == null) begin(s)
        return START_NOT_STICKY
    }

    internal fun phoneGameReaderStatus(status: String) {
        main.post {
            if (instance === this && capturingPhoneScreen) {
                foreground(projecting = true, phone = true, phoneStatus = status)
            }
        }
    }

    private fun foreground(projecting: Boolean, camera: Boolean = source == Source.CARD, phone: Boolean = false, phoneStatus: String? = null) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.notify_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TranslateService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            // (the app's pink behind the icon in the notification list)
            .setColor(0xFFE0367F.toInt())
            .setContentTitle(getString(R.string.app_name))
            .setContentText(if (phone) phoneStatus?.let { T(it) } ?: T("Phone Screen") else getString(R.string.notify_text))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            var type = if (!phone && Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            if (projecting) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            // (the capture card is a camera: reading it with the screen off needs this type)
            if (camera && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            // (and its sound, read as a microphone: only with the permission, else Android refuses the type)
            if (camera && Build.VERSION.SDK_INT >= 30 && Prefs(this).cardSound && app.vitranslator.phone.card.CardAudio.allowed(this)) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION, n, type)
        } else {
            startForeground(NOTIFICATION, n)
        }
    }

    private fun begin(s: Source) {
        source = s
        Live.set(Live.State.STARTING, null)
        val pm = getSystemService(PowerManager::class.java)
        if (s != Source.PHONE_SCREEN) {
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vit:translate").apply { acquire(6 * 60 * 60 * 1000L) }
            // Wi-Fi without power saving, also with the screen off. Android's low-latency lock (10+) only
            // works while the app is in front with the screen on: on its own, the screen off put Wi-Fi back
            // in power save, and a 1080p+ stream then came in bursts, late (Huawei P30, Android 10). The
            // high-performance lock keeps it awake in the background (Android 13 and older; from 14 the
            // system ignores it and keeps a foreground service's Wi-Fi up itself); low latency on top
            // while the app is in front.
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "vit:translate").apply { acquire() }
            if (Build.VERSION.SDK_INT >= 29) wifiLowLatency = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "vit:translate-ll").apply { acquire() }
        }

        val prefs = Prefs(this)
        coreSetup.execute {
            if (instance !== this) return@execute
            val core = App.core
            try {
                if (s == Source.PHONE_SCREEN && core !is RustCore) {
                    error(T("Phone Screen requires a build with the native translation core."))
                }
                // the language and the game: the settings' (the desktop's target_lang, and the game of the profile in use)
                val c = org.json.JSONObject(core.configJson())
                val profile = (0 until (c.optJSONArray("builtins")?.length() ?: 0)).map { c.getJSONArray("builtins").getJSONObject(it) } +
                    (0 until (c.optJSONArray("profiles")?.length() ?: 0)).map { c.getJSONArray("profiles").getJSONObject(it) }
                val game = profile.firstOrNull { it.optString("id") == c.optString("profile") }?.optString("game")?.ifEmpty { null } ?: "gta6"
                core.prepare(game, c.optString("target_lang").ifEmpty { "ar" })
                streamOptions = app.vitranslator.phone.read.StreamOptions.from(c, prefs.streamLowLatency, app.vitranslator.phone.read.XboxAuto.height(this))
                if (instance !== this) return@execute
                core.startServer()
            } catch (e: Exception) {
                Log.e(TAG, "core", e)
                main.post {
                    if (instance !== this) return@post
                    Live.set(Live.State.FAILED, e.message)
                    stopSelf()
                }
                return@execute
            }
            main.post {
                if (instance !== this || source != s) return@post
                val reader = Reader(core)
                reader.power = pm
                reader.options = streamOptions
                App.reader = reader
                when (s) {
                    Source.PHONE_SCREEN -> try {
                        val url = checkNotNull(core.localViewerUrl()) { T("The translation overlay could not be opened.") }
                        phoneOverlay = ScreenOverlay.create(this, url)
                        checkNotNull(phoneScreen).start(reader)
                        (core as? RustCore)?.gameReaderStatus?.let(::phoneGameReaderStatus)
                        Live.set(Live.State.READING, null)
                    } catch (e: Exception) {
                        phoneScreenFailed(e)
                    }
                    Source.PS5 -> startPs(prefs)
                    Source.CARD -> startCard(prefs)
                    // (Microsoft's web player gives the frames itself, XboxActivity; else the app's own stream)
                    Source.XBOX -> if (prefs.xboxWebPlayer) Live.set(Live.State.READING, null) else startXbox(prefs)
                }
            }
        }
    }

    private fun phoneScreenFailed(e: Exception) {
        Log.w(TAG, "Phone Screen capture stopped", e)
        Live.set(Live.State.FAILED, e.message ?: T("Phone Screen capture stopped."))
        stopSelf()
    }

    private fun startPs(prefs: Prefs) {
        val console = Ps5.saved(this)
        val reader = App.reader
        if (!Chiaki.available || console == null || reader == null) {
            Live.set(Live.State.FAILED, getString(if (!Chiaki.available) R.string.ps_not_in_build else R.string.ps_not_registered))
            stopSelf()
            return
        }
        val res = if (streamOptions.psResolution == 720) VideoResolutionPreset.RES_720P else VideoResolutionPreset.RES_1080P
        stream = PsStream(console, reader, this, File(cacheDir, "chiaki.log").path).also {
            it.start(res, streamOptions)
            App.streamStats = it.stats
        }
    }

    private fun startCard(prefs: Prefs) {
        val reader = App.reader ?: return
        Live.set(Live.State.CONNECTING, null)
        card = app.vitranslator.phone.card.CardStream(this, reader) { state, detail ->
            main.post {
                Live.cardMode = if (state == app.vitranslator.phone.card.CardStream.State.STREAMING) card?.size else null
                when (state) {
                    app.vitranslator.phone.card.CardStream.State.STREAMING -> Live.set(Live.State.READING, null)
                    // (unplugged, waited for: the service stays)
                    app.vitranslator.phone.card.CardStream.State.WAITING -> Live.set(Live.State.CONNECTING, detail)
                    else -> {
                        Live.set(if (state == app.vitranslator.phone.card.CardStream.State.FAILED) Live.State.FAILED else Live.State.ENDED, detail)
                        stopSelf()
                    }
                }
            }
        }.also { it.start(prefs.card4k, prefs.cardDriver) }
        if (prefs.cardSound) cardAudio = app.vitranslator.phone.card.CardAudio(this).also { it.start() }
    }

    private fun startXbox(prefs: Prefs) {
        val console = XboxConsole.saved(this)
        val reader = App.reader
        if (!XboxAuth.signedIn(this) || console == null || reader == null) {
            Live.set(Live.State.FAILED, T("Sign in to Microsoft and choose your Xbox in Source first."))
            stopSelf()
            return
        }
        xbox = xboxStream(console, streamOptions.xboxResolution, reader)
        watchHome(console, streamOptions.xboxResolution, reader)
    }

    /**
     * A game that starts or comes back from the Xbox's Home while Remote Play is connected plays
     * without HDR and Dolby Atmos, on the TV too. So the console is asked which app is in front: on
     * Home the stream ends (the translation stays on, paused), and it starts again a few seconds after
     * a game is back (the shared core's XboxHomeWatch decides).
     */
    private fun watchHome(console: app.vitranslator.phone.xbox.XboxConsole, resolution: Int, reader: app.vitranslator.phone.read.Reader) {
        val w = try {
            XboxHomeWatch(XboxAuth.account(this), console.serverId)
        } catch (e: Exception) {
            Log.w(TAG, "home watch", e)
            Live.xboxCheck = "can't ask: ${e.message ?: e}"
            return
        }
        homeWatch = w
        homeThread = Thread({
            var focus: String? = null
            while (homeWatch === w) {
                val c = w.check()
                if (homeWatch !== w) break
                Live.xboxCheck = c.result
                if (c.focus != focus) {
                    focus = c.focus
                    Log.i(TAG, "Xbox in front: $focus")
                }
                when (c.action) {
                    XboxHomeAction.PAUSE -> main.post {
                        if (homeWatch !== w) return@post
                        xbox?.stop()
                        xbox = null
                        App.streamStats = null
                        Live.setXboxHome(true)
                    }
                    XboxHomeAction.RESUME -> main.post {
                        if (homeWatch !== w || xbox != null) return@post
                        Live.setXboxHome(false)
                        xbox = xboxStream(console, resolution, reader)
                    }
                    XboxHomeAction.KEEP -> Unit
                }
                try {
                    Thread.sleep(c.nextMs.toLong())
                } catch (e: InterruptedException) {
                    break
                }
            }
            w.close()
        }, "xbox-home").apply { isDaemon = true; start() }
    }

    private fun stopWatchingHome() {
        homeWatch = null
        homeThread?.interrupt()
        homeThread = null
        Live.xboxCheck = null
        Live.setXboxHome(false)
    }

    /** The app's own Xbox stream, started, with the stream's options; its numbers for the stream line. */
    private fun xboxStream(console: XboxConsole, resolution: Int, reader: app.vitranslator.phone.read.Reader): XboxStream =
        XboxStream(this, console, resolution, streamOptions, reader, this).also {
            it.start()
            App.streamStats = it.stats
        }

    override fun onState(state: XboxStream.State, detail: String?) {
        main.post {
            when (state) {
                XboxStream.State.CONNECTING -> Live.set(Live.State.CONNECTING, null)
                XboxStream.State.STREAMING -> Live.set(Live.State.READING, null)
                XboxStream.State.ENDED, XboxStream.State.FAILED -> {
                    Live.set(if (state == XboxStream.State.FAILED) Live.State.FAILED else Live.State.ENDED, detail)
                    stopSelf()
                }
            }
        }
    }

    override fun onState(state: PsStream.State, detail: String?) {
        main.post {
            when (state) {
                PsStream.State.CONNECTING -> Live.set(Live.State.CONNECTING, null)
                PsStream.State.STREAMING -> Live.set(Live.State.READING, null)
                PsStream.State.ENDED, PsStream.State.FAILED -> {
                    Live.set(if (state == PsStream.State.FAILED) Live.State.FAILED else Live.State.ENDED, detail)
                    stopSelf()
                }
            }
        }
    }

    override fun onLoginPin(incorrect: Boolean) {
        main.post { Live.askPin(incorrect) }
    }

    override fun onCantDisplay(cantDisplay: Boolean) {
        main.post { Live.setCantDisplay(cantDisplay) }
    }

    /** The passcode the user typed, for the PS5. */
    fun pin(p: String) {
        stream?.setLoginPin(p)
    }

    // ---- Xbox, when PixelCopy sees no video: this app's screen, by MediaProjection

    private fun startProjection(code: Int, data: Intent, rect: Rect) {
        stopProjection()
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: return
        projection = mp
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val t = HandlerThread("projection").apply { start() }
        projectThread = t
        val handler = Handler(t.looper)
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { stopProjection() }
            }
        }, handler)
        val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        var bmp: android.graphics.Bitmap? = null
        ir.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val reader = App.reader ?: return@setOnImageAvailableListener
                val plane = img.planes[0]
                val rowPx = plane.rowStride / plane.pixelStride
                val b = bmp?.takeIf { it.width == rowPx && it.height == img.height }
                    ?: android.graphics.Bitmap.createBitmap(rowPx, img.height, android.graphics.Bitmap.Config.ARGB_8888).also { bmp = it }
                b.copyPixelsFromBuffer(plane.buffer)
                val r2 = Rect(rect).apply { intersect(0, 0, img.width, img.height) }
                if (!r2.isEmpty) {
                    val player = android.graphics.Bitmap.createBitmap(b, r2.left, r2.top, r2.width(), r2.height())
                    reader.offer(BitmapFrame(player))
                    player.recycle()
                }
            } finally {
                img.close()
            }
        }, handler)
        projected = ir
        display = mp.createVirtualDisplay("vit-xbox", w, h, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.surface, null, handler)
        projecting = true
    }

    private fun stopProjection() {
        projecting = false
        display?.release()
        display = null
        projected?.close()
        projected = null
        projection?.stop()
        projection = null
        projectThread?.quitSafely()
        projectThread = null
    }

    override fun onDestroy() {
        instance = null
        phoneScreen?.close()
        phoneScreen = null
        phoneOverlay?.close()
        phoneOverlay = null
        stopProjection()
        stream?.stop()
        stream = null
        stopWatchingHome()
        xbox?.stop()
        xbox = null
        card?.stop()
        card = null
        Live.cardMode = null
        cardAudio?.stop()
        cardAudio = null
        source = null
        App.reader?.close()
        App.reader = null
        App.streamStats = null
        wake?.takeIf { it.isHeld }?.release()
        wifi?.takeIf { it.isHeld }?.release()
        wifiLowLatency?.takeIf { it.isHeld }?.release()
        if (Live.state != Live.State.FAILED && Live.state != Live.State.ENDED) Live.set(Live.State.IDLE, null)
        super.onDestroy()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "TranslateService"
        private const val CHANNEL = "translating"
        private const val NOTIFICATION = 1
        private const val ACTION_STOP = "app.vitranslator.phone.STOP"
        private val coreSetup = Executors.newSingleThreadExecutor()
        private const val ACTION_PHONE_SCREEN = "app.vitranslator.phone.PHONE_SCREEN"
        private const val ACTION_PROJECT = "app.vitranslator.phone.PROJECT"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        private const val EXTRA_RECT = "rect"

        @Volatile
        var instance: TranslateService? = null
            private set

        /** MediaProjection gives the Xbox frames (not PixelCopy). */
        @Volatile
        var projecting = false
            private set

        fun start(c: Context, source: Source) {
            c.startForegroundService(Intent(c, TranslateService::class.java).putExtra(EXTRA_SOURCE, source.name))
        }

        fun startPhoneScreen(c: Context, consent: Intent) {
            c.startForegroundService(
                Intent(c, TranslateService::class.java).setAction(ACTION_PHONE_SCREEN).putExtra(EXTRA_DATA, consent),
            )
        }

        fun project(c: Context, code: Int, data: Intent, rect: Rect) {
            c.startForegroundService(
                Intent(c, TranslateService::class.java).setAction(ACTION_PROJECT)
                    .putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data).putExtra(EXTRA_RECT, rect),
            )
        }

        fun stop(c: Context) {
            c.stopService(Intent(c, TranslateService::class.java))
        }
    }
}

/** What translating is doing, for the screens (main thread). */
object Live {
    enum class State { IDLE, STARTING, CONNECTING, READING, ENDED, FAILED }

    interface Watcher {
        fun changed()
        fun askPin(incorrect: Boolean) {}
    }

    var state = State.IDLE
        private set
    var detail: String? = null
        private set
    /** the PS5 says it can't stream what it shows now (a screen or game that blocks Remote Play) */
    var cantDisplay = false
        private set
    /** the Xbox's stream paused while the console shows Home (so the game keeps HDR and Atmos) */
    var xboxHome = false
        private set
    /** the last Home check, for the stream line: the Xbox's app in front, "none", or the error */
    @Volatile var xboxCheck: String? = null
    /** the capture card's picture while it streams, for the stream line ("MJPEG 1920x1080@30", "1920x1080" as a camera) */
    @Volatile var cardMode: String? = null
    private val watchers = CopyOnWriteArrayList<Watcher>()

    fun set(s: State, d: String?) {
        state = s
        detail = d
        // (the PS5 may say so while connecting, before READING: kept until the stream ends)
        if (s != State.CONNECTING && s != State.READING) cantDisplay = false
        watchers.forEach { it.changed() }
    }

    fun askPin(incorrect: Boolean) {
        watchers.forEach { it.askPin(incorrect) }
    }

    fun setXboxHome(home: Boolean) {
        if (xboxHome == home) return
        xboxHome = home
        watchers.forEach { it.changed() }
    }

    fun setCantDisplay(cant: Boolean) {
        cantDisplay = cant
        watchers.forEach { it.changed() }
    }

    fun watch(w: Watcher) {
        watchers.addIfAbsent(w)
    }

    fun unwatch(w: Watcher) {
        watchers.remove(w)
    }
}
