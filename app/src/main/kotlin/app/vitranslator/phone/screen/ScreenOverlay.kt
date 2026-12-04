package app.vitranslator.phone.screen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.view.Gravity
import android.view.View
import android.view.WindowManager

internal class ScreenOverlay(context: Context) : View(context) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val origin = IntArray(2)
    private val textPaint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(3f, 0f, 1f, Color.BLACK)
    }
    private val background = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xe6141414.toInt()
    }
    private var size = Rect()
    private var suppressDrawing = false
    var lines: List<ScreenLine> = emptyList()
        private set

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = INVISIBLE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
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
        windows.addView(this, params)
    }

    fun show(results: List<ScreenLine>, display: Rect = size) {
        lines = results
        size = display
        reveal()
    }

    fun hideForCapture(onFrame: () -> Unit) {
        suppressDrawing = true
        if (Build.VERSION.SDK_INT >= 29 && isHardwareAccelerated) {
            viewTreeObserver.registerFrameCommitCallback(onFrame)
        } else {
            postOnAnimation { postOnAnimation(onFrame) }
        }
        invalidate()
    }

    fun reveal() {
        suppressDrawing = false
        visibility = if (lines.isEmpty()) INVISIBLE else VISIBLE
        invalidate()
    }

    fun close() {
        windows.removeViewImmediate(this)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (suppressDrawing) return
        getLocationOnScreen(origin)
        for (line in lines) {
            val bounds = line.bounds.atDisplay(size.width(), size.height(), origin[0] - size.left, origin[1] - size.top)
            val left = bounds.left.coerceIn(0f, width.toFloat())
            val top = bounds.top.coerceIn(0f, height.toFloat())
            val boxWidth = (bounds.right.coerceAtMost(width.toFloat()) - left).toInt()
            val boxHeight = bounds.bottom.coerceAtMost(height.toFloat()) - top
            if (boxWidth < 2 || boxHeight < 2) continue
            textPaint.textSize = boxHeight * 0.85f
            val measured = Layout.getDesiredWidth(line.text, textPaint)
            if (measured > boxWidth) textPaint.textSize *= boxWidth / measured
            val layout = StaticLayout.Builder.obtain(line.text, 0, line.text.length, textPaint, boxWidth)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setMaxLines(1)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
                .build()
            canvas.save()
            canvas.translate(left, top)
            canvas.clipRect(0f, 0f, boxWidth.toFloat(), boxHeight)
            canvas.drawRect(0f, 0f, boxWidth.toFloat(), boxHeight, background)
            canvas.translate(0f, (boxHeight - layout.height) / 2)
            layout.draw(canvas)
            canvas.restore()
        }
    }
}
