package app.vitranslator.phone.screen

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowManager
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.R
import app.vitranslator.phone.read.MlKitRecognizer
import app.vitranslator.phone.run.Live
import app.vitranslator.phone.run.MlTranslate
import app.vitranslator.phone.run.TranslateService
import app.vitranslator.phone.ui.MainActivity
import app.vitranslator.phone.ui.T
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.roundToInt

internal class PhoneScreenService : Service(), DisplayManager.DisplayListener {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val prefs by lazy { Prefs(this) }
    private val tick = Runnable {
        try {
            sample()
        } catch (e: Exception) {
            fail(e)
        }
    }
    private val read = Runnable { readFrame() }
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopSelf()
        }
    }

    private var recognizer: MlKitRecognizer? = null // worker thread only
    private val translations = ScreenTranslations { source ->
        runCatching { MlTranslate.translate(ARABIC, source) }
            .onFailure { Log.w(TAG, "On-device translation failed", it) }.getOrNull()
    }

    private lateinit var overlayContext: Context
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var overlay: ScreenOverlay? = null
    private var bounds = Rect()
    private var density = 0
    private var rotation = -1
    private var pixels: ByteBuffer? = null
    private var previousFrame: Long? = null
    private var busy = false
    private var modelReady = false
    private var unchangedReads = 0
    private var attached = false
    private var generation = 0
    private var captureRequestedAt = 0L
    private var started = false
    private var failed = false
    private var lastNotice: String? = null
    @Volatile private var stopped = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        val consent = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(CONSENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra<Intent>(CONSENT)
        }
        if (consent == null || TranslateService.instance != null) {
            stopSelf()
            return START_NOT_STICKY
        }
        started = true
        running = true
        try {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, T("Phone Screen"), NotificationManager.IMPORTANCE_LOW),
            )
            val status = T("Starting screen capture…")
            val notification = notification(status)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            check(Settings.canDrawOverlays(this))
            Live.set(Live.State.STARTING, status)
            val display = checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
            val context = createDisplayContext(display)
            overlayContext = if (Build.VERSION.SDK_INT >= 30) {
                context.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            } else context
            overlay = ScreenOverlay(overlayContext)
            val manager = getSystemService(MediaProjectionManager::class.java)
            val capture = checkNotNull(manager.getMediaProjection(Activity.RESULT_OK, consent))
            projection = capture
            capture.registerCallback(callback, main)
            configureDisplay()
            displays.registerDisplayListener(this, main)
            Live.set(Live.State.READING, null)
            schedule(0)
        } catch (e: Exception) {
            fail(e)
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun configureDisplay() {
        val display = checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        val newBounds = if (Build.VERSION.SDK_INT >= 30) {
            overlayContext.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        } else {
            val size = Point().also(display::getRealSize)
            Rect(0, 0, size.x, size.y)
        }
        val metrics = android.util.DisplayMetrics().also(display::getRealMetrics)
        if (newBounds == bounds && display.rotation == rotation && metrics.densityDpi == density) return
        bounds = newBounds
        rotation = display.rotation
        density = metrics.densityDpi
        generation++
        main.removeCallbacks(read)
        captureRequestedAt = 0
        previousFrame = null
        unchangedReads = 0
        overlay?.show(emptyList())
        val scale = minOf(1f, 1440f / maxOf(bounds.width(), bounds.height()))
        val width = (bounds.width() * scale).roundToInt().coerceAtLeast(1)
        val height = (bounds.height() * scale).roundToInt().coerceAtLeast(1)
        val replacement = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val old = reader
        reader = replacement
        pixels = ByteBuffer.allocateDirect(width * height * 4)
        try {
            val existing = virtualDisplay
            if (existing == null) {
                virtualDisplay = checkNotNull(projection?.createVirtualDisplay(
                    "VI Translator Phone Screen", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, replacement.surface, null, main,
                ))
            } else {
                existing.surface = null
                existing.resize(width, height, density)
                existing.surface = replacement.surface
            }
            attached = true
        } finally {
            old?.close()
        }
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit

    override fun onDisplayChanged(displayId: Int) {
        if (displayId != Display.DEFAULT_DISPLAY || stopped) return
        try {
            configureDisplay()
            schedule(150)
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun schedule(delay: Long) {
        main.removeCallbacks(tick)
        main.postDelayed(tick, delay)
    }

    private fun sample() {
        val source = reader ?: return
        if (!Settings.canDrawOverlays(this)) {
            fail(IllegalStateException("Screen overlay permission was revoked"))
            return
        }
        val allowed = power.isInteractive && prefs.phoneScreenOrientation.accepts(bounds.width(), bounds.height())
        if (attached != allowed) {
            virtualDisplay?.surface = if (allowed) source.surface else null
            attached = allowed
            generation++
            previousFrame = null
            unchangedReads = 0
            overlay?.show(emptyList())
        }
        if (!allowed || busy) {
            schedule(SAMPLE_MS)
            return
        }
        if (!modelReady) {
            checkModel()
            return
        }
        val screen = overlay
        if (screen == null || screen.lines.isEmpty()) {
            readFrame()
            return
        }
        // Keep the window attached and draw it empty so the compositor can produce a clean frame.
        source.acquireLatestImage()?.close()
        val requestedAt = System.nanoTime()
        captureRequestedAt = requestedAt
        main.removeCallbacks(read)
        main.postDelayed(read, CLEAN_FRAME_FALLBACK_MS)
        screen.hideForCapture {
            if (!stopped && captureRequestedAt == requestedAt) {
                main.removeCallbacks(read)
                main.postDelayed(read, if (Build.VERSION.SDK_INT >= 29) CLEAN_FRAME_MS else LEGACY_CLEAN_FRAME_MS)
            }
        }
    }

    private fun checkModel() {
        busy = true
        worker.execute {
            val state = MlTranslate.state(ARABIC)
            val notice = when (state) {
                MlTranslate.State.READY -> T("Translating the phone screen into Arabic")
                MlTranslate.State.FAILED -> T("Arabic model download failed. Try downloading Arabic in Translator.")
                else -> {
                    MlTranslate.startDownload(ARABIC)
                    T("Downloading the Arabic translation model…")
                }
            }
            main.post {
                if (stopped) return@post
                busy = false
                modelReady = state == MlTranslate.State.READY
                showNotice(notice)
                schedule(if (modelReady) 0 else 2500)
            }
        }
    }

    private fun showNotice(notice: String) {
        if (notice == lastNotice) return
        notifications.notify(NOTIFICATION_ID, notification(notice))
        lastNotice = notice
        Live.set(Live.State.READING, notice)
    }

    private fun readFrame() {
        val source = reader ?: return
        val buffer = pixels ?: return
        val requestedAt = captureRequestedAt
        captureRequestedAt = 0
        var frame: Bitmap? = null
        var fingerprint: Long? = null
        try {
            source.acquireLatestImage()?.use { image ->
                // A recent timestamp in the system clock domain lets us reject queued pre-hide frames.
                if (requestedAt != 0L && image.timestamp in (requestedAt - 5_000_000_000L) until requestedAt) return@use
                val plane = image.planes.single()
                check(plane.pixelStride == 4)
                val checksum = copyScreenPixels(plane.buffer, buffer, image.width * 4, plane.rowStride, image.height)
                if (previousFrame == checksum) return@use
                fingerprint = checksum
                frame = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
                frame?.copyPixelsFromBuffer(buffer)
            }
        } catch (e: Exception) {
            frame?.recycle()
            fail(e)
            return
        }
        overlay?.reveal()
        val bitmap = frame
        if (bitmap == null) {
            unchangedReads = (unchangedReads + 1).coerceAtMost(3)
            schedule(SAMPLE_MS + unchangedReads * 250)
            return
        }
        unchangedReads = 0
        busy = true
        val current = generation
        worker.execute {
            var retry = false
            val result = try {
                val ocr = recognizer ?: MlKitRecognizer().also { recognizer = it }
                val words = ocr.recognizeBitmap(bitmap)
                if (words == null) retry = true
                var newLines = 0
                val allowTranslation = { newLines++ < 24 }
                screenLines(words.orEmpty(), bitmap.width, bitmap.height)
                    .mapNotNull { line ->
                        if (stopped) return@mapNotNull null
                        val translated = translations.get(line.text, allowTranslation)
                        if (translated == null) retry = true
                        translated?.let { line.copy(text = it) }
                    }
            } catch (e: Exception) {
                Log.w(TAG, "Screen frame processing failed", e)
                retry = true
                emptyList()
            } finally {
                bitmap.recycle()
            }
            main.post {
                if (stopped) return@post
                busy = false
                if (generation == current && power.isInteractive) {
                    previousFrame = if (retry) null else fingerprint
                    overlay?.show(result, bounds)
                }
                schedule(if (retry) 1500 else SAMPLE_MS)
            }
        }
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 0, Intent(this, PhoneScreenService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_source)
            .setContentTitle(T("Phone Screen"))
            .setContentText(message)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, T("Stop"), stop).build())
            .build()
    }

    private fun fail(error: Exception) {
        failed = true
        Log.w(TAG, "Phone Screen capture stopped", error)
        Live.set(Live.State.FAILED, T("Phone Screen capture stopped. Check screen and overlay permissions, then try again."))
        stopSelf()
    }

    override fun onDestroy() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        displays.unregisterDisplayListener(this)
        projection?.unregisterCallback(callback)
        virtualDisplay?.release()
        reader?.close()
        projection?.stop()
        overlay?.close()
        pixels = null
        worker.execute { recognizer?.close() }
        worker.shutdown()
        if (started) {
            running = false
            if (!failed) Live.set(Live.State.ENDED, null)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PhoneScreen"
        private const val CHANNEL = "phone-screen"
        private const val NOTIFICATION_ID = 412
        private const val CONSENT = "screen_consent"
        private const val STOP = "stop_phone_screen"
        private const val ARABIC = "ar"
        private const val SAMPLE_MS = 750L
        private const val CLEAN_FRAME_MS = 65L
        private const val LEGACY_CLEAN_FRAME_MS = 170L
        private const val CLEAN_FRAME_FALLBACK_MS = 400L

        var running = false
            private set

        fun start(context: Context, consent: Intent) {
            context.startForegroundService(Intent(context, PhoneScreenService::class.java).putExtra(CONSENT, consent))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PhoneScreenService::class.java))
        }
    }
}
