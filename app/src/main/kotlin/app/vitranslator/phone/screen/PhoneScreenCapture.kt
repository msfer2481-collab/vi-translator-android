package app.vitranslator.phone.screen

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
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
    private val read = Runnable { captureStep(::readFrame) }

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
    private var requestedAt = 0L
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
                cancelRead()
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
        overlay = ScreenOverlay(windowContext, viewerUrl)
        this.reader = reader
        configureDisplay()
        schedule(0)
    }

    @Suppress("DEPRECATION")
    private fun configureDisplay() {
        val physical = checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        val size = contentSize ?: Point().also(physical::getRealSize)
        val density = android.util.DisplayMetrics().also(physical::getRealMetrics).densityDpi
        overlay?.fit(size.x, size.y)
        val scale = minOf(1f, 1920f / maxOf(size.x, size.y))
        val width = (size.x * scale).roundToInt().coerceAtLeast(1)
        val height = (size.y * scale).roundToInt().coerceAtLeast(1)
        if (images?.width == width && images?.height == height) return

        cancelRead()
        lastFrame = null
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

    private fun cancelRead() {
        requestedAt = 0
        main.removeCallbacks(read)
        overlay?.reveal()
    }

    private fun sample() {
        val source = images ?: return
        check(Settings.canDrawOverlays(context)) { "Screen overlay permission was revoked" }
        val allowed = contentVisible && power.isInteractive &&
            prefs.phoneScreenOrientation.accepts(source.width, source.height)
        if (attached != allowed) {
            cancelRead()
            display?.surface = if (allowed) source.surface else null
            attached = allowed
            if (!allowed) {
                lastFrame = null
                reader?.noPicture()
            }
        }
        val page = overlay
        page?.setVisible(allowed)
        if (!allowed || reader?.readyForFrame() != true) {
            schedule(if (allowed) SAMPLE_MS else 350)
            return
        }
        if (requestedAt != 0L) return
        if (page == null || !page.isVisible) {
            readFrame()
            return
        }

        source.acquireLatestImage()?.close()
        val stamp = System.nanoTime()
        requestedAt = stamp
        main.postDelayed(read, CLEAN_FRAME_FALLBACK_MS)
        page.hideForCapture {
            main.post {
                if (!closed && requestedAt == stamp) {
                    main.removeCallbacks(read)
                    main.postDelayed(read, if (Build.VERSION.SDK_INT >= 29) 65 else 170)
                }
            }
        }
    }

    private fun readFrame() {
        val stamp = requestedAt
        requestedAt = 0
        var fresh = false
        try {
            images?.acquireLatestImage()?.use { image ->
                if (stamp != 0L && image.timestamp in (stamp - 5_000_000_000L) until stamp) return@use
                val plane = image.planes.single()
                check(plane.pixelStride == 4)
                lastFrame = ScreenFrame(plane.buffer, plane.rowStride, image.width, image.height)
                fresh = true
            }
            // A static task may stop producing buffers. Let the core settle its reads and retry
            // translations using the last clean frame, just as it does for identical stream frames.
            if (attached) lastFrame?.let { reader?.offer(it) }
        } finally {
            overlay?.reveal()
        }
        idleReads = if (fresh) 0 else (idleReads + 1).coerceAtMost(3)
        schedule(SAMPLE_MS + idleReads * 75)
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
        const val CLEAN_FRAME_FALLBACK_MS = 400L
    }
}
