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
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import android.widget.Toast
import app.vitranslator.phone.ui.T
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.read.Reader
import kotlin.math.roundToInt

/** Supplies RGBA frames to the same reader as the console and capture-card sources. */
internal class PhoneScreenCapture(
    private val context: Context,
    private val onStopped: () -> Unit,
    private val onFailure: (Exception) -> Unit,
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
    private var overlay: ScreenOverlay? = null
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
                overlay?.setVisible(false)
            }
            if (reader != null) schedule(0)
        }
    }

    fun authorize(resultCode: Int, consent: Intent) {
        check(Settings.canDrawOverlays(context)) { "Screen overlay permission is required" }
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        projection = checkNotNull(manager.getMediaProjection(resultCode, consent))
        projection?.registerCallback(callback, main)
        displays.registerDisplayListener(this, main)
    }

    fun start(reader: Reader, viewerUrl: String) {
        val displayContext = context.createDisplayContext(checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY)))
        val windowContext = if (Build.VERSION.SDK_INT >= 30) {
            displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else displayContext
        if (Build.VERSION.SDK_INT >= 34) {
            overlay = ScreenOverlay(windowContext, viewerUrl)
        } else {
            disableOverlay()
        }
        this.reader = reader
        configureDisplay()
        schedule(0)
    }

    @Suppress("DEPRECATION")
    private fun configureDisplay() {
        val physical = checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        val size = contentSize ?: Point().also(physical::getRealSize)
        val density = android.util.DisplayMetrics().also(physical::getRealMetrics).densityDpi
        val scale = minOf(1f, 1920f / maxOf(size.x, size.y))
        val width = (size.x * scale).roundToInt().coerceAtLeast(1)
        val height = (size.y * scale).roundToInt().coerceAtLeast(1)
        if (images?.width == width && images?.height == height) return

        lastFrame = null
        viewport = null
        candidate = null
        candidateFrames = 0
        probeUntil = 0
        probeSawFrame = false
        overlay?.fit(width, height)
        val old = images
        val replacement = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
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
        overlay?.setVisible(allowed)
        if (!allowed) {
            schedule(350)
            return
        }
        if (!probeFinished && overlay != null) {
            probe(source)
            schedule(SAMPLE_MS)
            return
        }
        if (reader?.readyForFrame() != true) {
            schedule(SAMPLE_MS)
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
                lastFrame = null
                disableOverlay()
                return
            }
            probeSawFrame = true
            storeFrame(image)
        }
        if (now >= probeUntil && probeSawFrame) {
            overlay?.finishProbe()
            probeFinished = true
        }
        if (now >= probeUntil + 2000 && !probeSawFrame) disableOverlay()
    }

    private fun disableOverlay() {
        overlay?.close()
        overlay = null
        probeFinished = true
        Toast.makeText(context, T("For translation over the game, restart Phone Screen and share a single app. The Play and TV viewers are still available."), Toast.LENGTH_LONG).show()
    }

    private fun readFrame(source: ImageReader) {
        val fresh = source.acquireLatestImage()?.use {
            storeFrame(it)
            true
        } ?: false
        // Keep the first clean frame if a static task stops producing buffers during the probe.
        // The original core still controls settling, translation retries and expiration.
        lastFrame?.let { reader?.offer(it) }
        idleReads = if (fresh) 0 else (idleReads + 1).coerceAtMost(3)
        schedule(SAMPLE_MS + idleReads * 75)
    }

    private fun storeFrame(image: Image) {
        val plane = image.planes.single()
        check(plane.pixelStride == 4)
        val detected = ScreenViewport.detect(plane.buffer, plane.rowStride, image.width, image.height)
        if (detected != null) {
            if (candidate != detected) {
                candidate = detected
                candidateFrames = 0
            }
            candidateFrames = (candidateFrames + 1).coerceAtMost(3)
            if (viewport != detected && (viewport == null || candidateFrames == 3)) {
                viewport = detected
                overlay?.fit(image.width, image.height, detected)
            }
        }
        val active = viewport ?: ScreenViewport(0, 0, image.width, image.height)
        lastFrame = ScreenFrame(plane.buffer, plane.rowStride, active.width, active.height, active.left, active.top)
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
        overlay?.close()
    }

    private companion object {
        const val SAMPLE_MS = 100L
    }
}
