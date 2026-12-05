package app.vitranslator.phone.screen

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.provider.Settings
import android.view.Display
import app.vitranslator.phone.ui.T
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.read.Levels
import app.vitranslator.phone.read.Reader
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Supplies RGBA frames to the same reader as the console and capture-card sources. */
internal class PhoneScreenCapture(
    private val context: Context,
    private val onStopped: () -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val onVisibility: (Boolean) -> Unit,
    private val onViewport: (Int, Int, ScreenViewport?) -> Unit,
    private val onSingleAppConfirmed: () -> Unit,
) : DisplayManager.DisplayListener {
    private val main = Handler(Looper.getMainLooper())
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val prefs = Prefs(context)
    private val tick = Runnable { captureStep(::sample) }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var images: ImageReader? = null
    private var reader: Reader? = null
    private var lastFrame: ScreenFrame? = null
    private var levels = Levels.display()
    private var contentSize: Point? = null
    private var contentVisible = true
    private var attached = false
    private var closed = false
    private var probeUntil = 0L
    private var probeSawFrame = false
    private var probeFinished = false
    private var viewport: ScreenViewport? = null
    private var candidate: ScreenViewport? = null
    private var candidateFrames = 0
    private var idleReads = 0

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!closed) onStopped()
        }

        // Android reports the selected task's content size, including subsequent changes.
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width <= 0 || height <= 0 || contentSize == Point(width, height)) return
            contentSize = Point(width, height)
            displayChanged()
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            contentVisible = isVisible
            if (closed) return
            if (!isVisible) {
                onVisibility(false)
            }
            if (reader != null) schedule(0)
        }
    }

    fun authorize(resultCode: Int, consent: Intent) {
        check(Build.VERSION.SDK_INT >= 34) {
            T("Phone Screen needs an Android version that can share a single app.")
        }
        check(Settings.canDrawOverlays(context)) { "Screen overlay permission is required" }
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        projection = checkNotNull(manager.getMediaProjection(resultCode, consent))
        projection?.registerCallback(callback, main)
        displays.registerDisplayListener(this, main)
    }

    fun start(reader: Reader) {
        reader.tracePhoneScreen = true
        this.reader = reader
        configureDisplay()
        schedule(0)
    }

    @Suppress("DEPRECATION")
    private fun configureDisplay() {
        val physical = checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        val size = contentSize ?: Point().also(physical::getRealSize)
        val density = android.util.DisplayMetrics().also(physical::getRealMetrics).densityDpi
        // Keep small HUD type legible in tall/wide task captures while bounding the RGBA allocation.
        val scale = minOf(1f, 2560f / maxOf(size.x, size.y), sqrt(2_700_000f / (size.x.toFloat() * size.y)))
        val width = (size.x * scale).roundToInt().coerceAtLeast(1)
        val height = (size.y * scale).roundToInt().coerceAtLeast(1)
        if (images?.width == width && images?.height == height) return

        lastFrame = null
        levels = Levels.display()
        viewport = null
        candidate = null
        candidateFrames = 0
        probeUntil = 0
        probeSawFrame = false
        onViewport(width, height, null)
        val old = images
        val replacement = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        replacement.setOnImageAvailableListener({ source ->
            if (!closed && attached && probeFinished && source === images && reader?.readyForFrame() == true) {
                schedule(0)
            }
        }, main)
        images = replacement
        try {
            val existing = display
            if (existing == null) {
                display = checkNotNull(projection?.createVirtualDisplay(
                    "VI Translator Phone Screen", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, replacement.surface, null, main,
                ))
                attached = true
            } else {
                existing.surface = null
                existing.resize(width, height, density)
                if (attached) existing.surface = replacement.surface
            }
        } finally {
            old?.close()
        }
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit
    override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY) displayChanged()
    }

    private fun displayChanged() {
        if (closed || reader == null) return
        captureStep {
            configureDisplay()
            schedule(0)
        }
    }

    private fun captureStep(step: () -> Unit) {
        if (closed) return
        try {
            step()
        } catch (e: Exception) {
            onFailure(e)
        }
    }

    private fun schedule(delay: Long) {
        main.removeCallbacks(tick)
        main.postDelayed(tick, delay)
    }

    private fun sample() {
        val source = images ?: return
        check(Settings.canDrawOverlays(context)) { "Screen overlay permission was revoked" }
        val allowed = contentVisible && power.isInteractive &&
            prefs.phoneScreenOrientation.accepts(source.width, source.height)
        if (attached != allowed) {
            display?.surface = if (allowed) source.surface else null
            attached = allowed
            if (!allowed) {
                lastFrame = null
                probeUntil = 0
                probeSawFrame = false
                reader?.noPicture()
            }
        }
        onVisibility(allowed)
        if (!allowed) {
            schedule(350)
            return
        }
        if (!probeFinished) {
            probe(source)
            schedule(if (probeFinished) 0 else SAMPLE_MS)
            return
        }
        if (reader?.readyForFrame() != true) {
            schedule(25)
            return
        }
        readFrame(source)
    }

    /** The consent result does not expose the selected sharing scope. Check whether the projection
     * sees our window before ever showing the viewer. App sharing excludes windows outside the task. */
    private fun probe(source: ImageReader) {
        val now = SystemClock.elapsedRealtime()
        if (probeUntil == 0L) probeUntil = now + 900
        source.acquireLatestImage()?.use { image ->
            val plane = image.planes.single()
            if (ScreenViewport.containsProbe(plane.buffer, plane.rowStride, image.width, image.height)) {
                error(T("Restart Phone Screen and select a single app instead of sharing the whole screen."))
            }
            probeSawFrame = true
            storeFrame(image)
        }
        if (now >= probeUntil && probeSawFrame) {
            onSingleAppConfirmed()
            probeFinished = true
        }
        check(now < probeUntil + 2000 || probeSawFrame) {
            T("Phone Screen did not receive a frame from the shared app.")
        }
    }

    private fun readFrame(source: ImageReader) {
        Trace.beginSection("Phone Screen capture and crop")
        val fresh = try {
            source.acquireLatestImage()?.use {
                storeFrame(it)
                true
            } ?: false
        } finally {
            Trace.endSection()
        }
        // Keep the first clean frame if a static task stops producing buffers during the probe.
        // The original core still controls settling, translation retries and expiration.
        lastFrame?.let { reader?.offer(it) }
        idleReads = if (fresh) 0 else (idleReads + 1).coerceAtMost(3)
        schedule(SAMPLE_MS + idleReads * 75)
    }

    private fun storeFrame(image: Image) {
        val plane = image.planes.single()
        check(plane.pixelStride == 4)
        val crop = image.cropRect
        val captured = ScreenViewport(crop.left, crop.top, crop.width(), crop.height())
        if (captured.width <= 0 || captured.height <= 0) return
        val detected = ScreenViewport.detect(
            plane.buffer, plane.rowStride, captured.width, captured.height, captured.left, captured.top,
        )
        if (detected != null) {
            if (candidate != detected) {
                candidate = detected
                candidateFrames = 0
            }
            candidateFrames = (candidateFrames + 1).coerceAtMost(3)
            if (viewport != detected && (viewport == null || candidateFrames == 3)) {
                viewport = detected
                Log.i("PhoneScreen", "Task ${image.width}x${image.height}, game ${detected.width}x${detected.height} at ${detected.left},${detected.top}")
                onViewport(image.width, image.height, detected)
            }
        }
        val active = viewport?.takeIf {
            it.left >= captured.left && it.top >= captured.top &&
                it.left + it.width <= crop.right && it.top + it.height <= crop.bottom
        } ?: captured
        lastFrame = ScreenFrame(plane.buffer, plane.rowStride, active.width, active.height, active.left, active.top, levels)
    }

    fun close() {
        closed = true
        main.removeCallbacksAndMessages(null)
        displays.unregisterDisplayListener(this)
        projection?.unregisterCallback(callback)
        display?.release()
        images?.close()
        lastFrame = null
        projection?.stop()
    }

    private companion object {
        const val SAMPLE_MS = 100L
    }
}
