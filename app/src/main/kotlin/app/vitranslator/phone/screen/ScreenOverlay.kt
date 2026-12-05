package app.vitranslator.phone.screen

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.input.InputManager
import android.os.Build
import android.view.Display
import android.hardware.display.DisplayManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import app.vitranslator.phone.ui.CoreTranslationViewer
import kotlin.math.roundToInt

/** Displays the same local core viewer as Play, in a touch-through window. */
internal class ScreenOverlay private constructor(context: Context, url: String) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val container = FrameLayout(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = View.INVISIBLE
    }
    private var loaded = false
    private var visible = false
    private var probing = true
    private var viewport: ScreenViewport? = null
    private var contentWidth = 1
    private var contentHeight = 1
    private val marker = View(context).apply { setBackgroundColor(Color.rgb(255, 0, 213)) }
    private val page = CoreTranslationViewer(context, traceDraw = true)

    private val params: WindowManager.LayoutParams

    init {
        container.addView(page, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.LEFT))
        container.addView(marker, FrameLayout.LayoutParams(32, 32, Gravity.CENTER))
        page.visibility = View.INVISIBLE
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPage() }
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Android 12+ drops touches through an untrusted overlay above this opacity.
            alpha = if (Build.VERSION.SDK_INT >= 31) {
                minOf(0.8f, context.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch)
            } else 0.8f
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            windows.addView(container, params)
        } catch (e: RuntimeException) {
            container.removeView(page)
            page.destroy()
            throw e
        }
        page.open(url) { ready ->
            loaded = ready
            updateVisibility()
        }
    }

    fun fit(width: Int, height: Int, viewport: ScreenViewport? = null) {
        this.viewport = viewport
        contentWidth = width
        contentHeight = height
        fitPage()
    }

    private fun fitPage() {
        if (container.width == 0 || container.height == 0) return
        val scale = minOf(container.width.toFloat() / contentWidth, container.height.toFloat() / contentHeight)
        val region = viewport ?: ScreenViewport(0, 0, contentWidth, contentHeight)
        val width = (region.width * scale).roundToInt().coerceAtLeast(1)
        val height = (region.height * scale).roundToInt().coerceAtLeast(1)
        val left = ((container.width - contentWidth * scale) / 2 + region.left * scale).roundToInt()
        val top = ((container.height - contentHeight * scale) / 2 + region.top * scale).roundToInt()
        val current = page.layoutParams as FrameLayout.LayoutParams
        if (current.width == width && current.height == height &&
            current.leftMargin == left && current.topMargin == top) return
        page.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = left
            topMargin = top
        }
    }

    fun setVisible(show: Boolean) {
        visible = show
        updateVisibility()
    }

    private fun updateVisibility() {
        val showPage = !probing && loaded && visible
        container.visibility = if (visible && (probing || loaded)) View.VISIBLE else View.INVISIBLE
        marker.visibility = if (probing) View.VISIBLE else View.GONE
        page.visibility = if (showPage) View.VISIBLE else View.INVISIBLE
    }

    /** Once app-only capture is confirmed, keep the viewer out of subsequent display captures too. */
    fun finishProbe() {
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_SECURE
        windows.updateViewLayout(container, params)
        probing = false
        updateVisibility()
    }

    fun close() {
        try {
            windows.removeViewImmediate(container)
        } catch (_: IllegalArgumentException) {
            // The window may have already been removed after overlay permission was revoked.
        } finally {
            container.removeView(page)
            page.destroy()
        }
    }
    companion object {
        fun create(context: Context, url: String): ScreenOverlay {
            val displays = context.getSystemService(DisplayManager::class.java)
            val displayContext = context.createDisplayContext(checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY)))
            val windowContext = if (Build.VERSION.SDK_INT >= 30) {
                displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            } else displayContext
            return ScreenOverlay(windowContext, url)
        }
    }

}
