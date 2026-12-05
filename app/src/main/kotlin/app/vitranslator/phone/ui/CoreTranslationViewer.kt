package app.vitranslator.phone.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Trace
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/** The core's transparent game overlay, hosted either over a decoder view or in a window. */
@SuppressLint("SetJavaScriptEnabled")
internal class CoreTranslationViewer(context: Context, private val traceDraw: Boolean = false) : WebView(context) {
    private var closed = false
    private var retry: Runnable? = null

    init {
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.textZoom = 100
        settings.minimumFontSize = 1
        settings.minimumLogicalFontSize = 1
        isClickable = false
        isFocusable = false
    }

    fun open(url: String, pageReady: (Boolean) -> Unit = {
        if (!it) visibility = View.INVISIBLE
        else if (visibility == View.INVISIBLE) visibility = View.VISIBLE
    }) {
        retry?.let(::removeCallbacks)
        retry = Runnable { if (!closed) loadUrl(url) }
        webViewClient = object : WebViewClient() {
            private var failed = false

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                failed = false
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (closed || !request.isForMainFrame) return
                failed = true
                pageReady(false)
                retry?.let { removeCallbacks(it); postDelayed(it, 1000) }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!closed && !failed) pageReady(true)
            }
        }
        loadUrl(url)
    }

    override fun onDraw(canvas: Canvas) {
        if (traceDraw) Trace.beginSection("Phone Screen WebView draw")
        try {
            super.onDraw(canvas)
        } finally {
            if (traceDraw) Trace.endSection()
        }
    }

    override fun destroy() {
        closed = true
        retry?.let(::removeCallbacks)
        super.destroy()
    }
}
