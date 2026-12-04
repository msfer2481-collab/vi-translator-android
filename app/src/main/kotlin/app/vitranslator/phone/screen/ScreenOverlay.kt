package app.vitranslator.phone.screen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.input.InputManager
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Displays the same local core viewer as Play, in a touch-through window. */
@SuppressLint("SetJavaScriptEnabled")
internal class ScreenOverlay(context: Context, url: String) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val container = FrameLayout(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = View.INVISIBLE
    }
    private var loaded = false
    private var visible = false
    private var probing = true
    private var viewport: ScreenViewport? = null
    private var closed = false
    private var contentWidth = 1
    private var contentHeight = 1
    private val marker = View(context).apply { setBackgroundColor(Color.rgb(255, 0, 213)) }
    private val page = object : WebView(context) {
        override fun onDraw(canvas: android.graphics.Canvas) {
            android.os.Trace.beginSection("Phone Screen WebView draw")
            try {
                super.onDraw(canvas)
            } finally {
                android.os.Trace.endSection()
            }
        }
    }.apply {
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.textZoom = 100
        settings.minimumFontSize = 1
        settings.minimumLogicalFontSize = 1
        webViewClient = object : WebViewClient() {
            private var failed = false

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                failed = false
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                failed = true
                loaded = false
                updateVisibility()
                view.postDelayed({ if (!closed) view.loadUrl(url) }, 1000)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (closed || failed) return
                loaded = true
                updateVisibility()
            }
        }
    }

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
        page.loadUrl(url)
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
        closed = true
        try {
            windows.removeViewImmediate(container)
        } catch (_: IllegalArgumentException) {
            // The window may have already been removed after overlay permission was revoked.
        } finally {
            container.removeView(page)
            page.destroy()
        }
    }
}
