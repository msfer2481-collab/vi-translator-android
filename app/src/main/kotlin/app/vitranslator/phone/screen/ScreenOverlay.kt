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
    private var captureHidden = false
    private var closed = false
    private var contentWidth = 1
    private var contentHeight = 1
    private val page = WebView(context).apply {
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

    init {
        container.addView(page, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPage() }
        val params = WindowManager.LayoutParams(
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

    val isVisible: Boolean get() = loaded && visible

    fun fit(width: Int, height: Int) {
        contentWidth = width
        contentHeight = height
        fitPage()
    }

    private fun fitPage() {
        if (container.width == 0 || container.height == 0) return
        val scale = minOf(container.width.toFloat() / contentWidth, container.height.toFloat() / contentHeight)
        val width = (contentWidth * scale).roundToInt().coerceAtLeast(1)
        val height = (contentHeight * scale).roundToInt().coerceAtLeast(1)
        val params = page.layoutParams
        if (params.width == width && params.height == height) return
        page.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
    }

    fun setVisible(show: Boolean) {
        visible = show
        updateVisibility()
    }

    private fun updateVisibility() {
        container.visibility = if (isVisible) View.VISIBLE else View.INVISIBLE
        page.alpha = if (captureHidden) 0f else 1f
    }

    fun hideForCapture(onFrame: Runnable) {
        if (Build.VERSION.SDK_INT >= 29 && container.isHardwareAccelerated) {
            container.viewTreeObserver.registerFrameCommitCallback(onFrame)
        } else {
            container.postOnAnimation { container.postOnAnimation(onFrame) }
        }
        captureHidden = true
        updateVisibility()
        container.invalidate()
    }

    fun reveal() {
        captureHidden = false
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
