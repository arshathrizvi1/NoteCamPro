package com.notecam.pro.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.notecam.pro.camera.GridType
import kotlin.math.abs

/**
 * Hardware-accelerated viewfinder HUD drawing:
 * - Composition grids (Rule of Thirds, Golden Ratio, Crosshair)
 * - 1:1 Square framing mask
 * - Live Electronic Level Horizon bar
 * - Animated Tap-to-Focus reticle + EV slider + AE/AF Lock badge
 * - Compact Live Luminance Histogram
 * - Crisp shutter blink feedback
 */
class CameraOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    var gridType: GridType = GridType.THIRDS
        set(value) {
            field = value
            invalidate()
        }

    var showSquareMask: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var showLevel: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var showHistogram: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var levelRollDegrees: Float = 0f
    private var histogramBins: FloatArray = FloatArray(0)

    // Focus reticle state
    private var focusX: Float = -1f
    private var focusY: Float = -1f
    private var focusAlpha: Int = 0
    private var focusScale: Float = 1f
    private var focusLocked: Boolean = false
    private var focusEvFraction: Float = 0.5f // 0..1
    private var showFocusEvBar: Boolean = false
    private var focusAnimator: ValueAnimator? = null
    private val hideFocusRunnable = Runnable {
        if (!focusLocked) {
            fadeOutFocusReticle()
        }
    }

    // Shutter blink
    private var shutterFlashAlpha: Int = 0

    // Paints
    private val gridShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 0, 0, 0)
        strokeWidth = dp(2.2f)
        style = Paint.Style.STROKE
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 255, 255, 255)
        strokeWidth = dp(1.0f)
        style = Paint.Style.STROKE
    }
    private val maskPaint = Paint().apply {
        color = Color.argb(185, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFC107")
        strokeWidth = dp(2.2f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val focusTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFC107")
        textSize = dp(10.5f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(2.0f)
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val levelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 0, 0, 0)
        strokeWidth = dp(4.0f)
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val histBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 12, 12, 16)
        style = Paint.Style.FILL
    }
    private val histBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }
    private val histFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 255, 224, 130)
        style = Paint.Style.FILL
    }
    private val histPath = Path()
    private val histRect = RectF()
    private val flashPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    fun updateLevelAngle(rollDegrees: Float) {
        if (!showLevel) return
        // Gentle low-pass smoothing
        levelRollDegrees = levelRollDegrees * 0.78f + rollDegrees * 0.22f
        invalidate()
    }

    fun updateHistogram(bins: FloatArray) {
        if (!showHistogram) return
        histogramBins = bins
        invalidate()
    }

    fun showFocusReticle(x: Float, y: Float, locked: Boolean, evFraction: Float) {
        removeCallbacks(hideFocusRunnable)
        focusAnimator?.cancel()

        focusX = x
        focusY = y
        focusLocked = locked
        focusEvFraction = evFraction.coerceIn(0f, 1f)
        showFocusEvBar = true
        focusAlpha = 255

        focusAnimator = ValueAnimator.ofFloat(1.38f, 1.0f).apply {
            duration = 210L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                focusScale = it.animatedValue as Float
                invalidate()
            }
            start()
        }

        if (!locked) {
            postDelayed(hideFocusRunnable, 3400L)
        }
        invalidate()
    }

    fun updateFocusEv(evFraction: Float) {
        if (focusAlpha <= 0) return
        removeCallbacks(hideFocusRunnable)
        focusEvFraction = evFraction.coerceIn(0f, 1f)
        showFocusEvBar = true
        focusAlpha = 255
        if (!focusLocked) {
            postDelayed(hideFocusRunnable, 3000L)
        }
        invalidate()
    }

    fun isFocusReticleVisible(): Boolean = focusAlpha > 30 && focusX >= 0f && focusY >= 0f

    fun hideFocusReticleImmediately() {
        removeCallbacks(hideFocusRunnable)
        focusAnimator?.cancel()
        focusLocked = false
        focusAlpha = 0
        showFocusEvBar = false
        invalidate()
    }

    fun clearFocusLock() {
        focusLocked = false
        fadeOutFocusReticle()
    }

    private fun fadeOutFocusReticle() {
        focusAnimator?.cancel()
        focusAnimator = ValueAnimator.ofInt(focusAlpha, 0).apply {
            duration = 280L
            addUpdateListener {
                focusAlpha = it.animatedValue as Int
                invalidate()
            }
            start()
        }
    }

    fun triggerShutterBlink() {
        ValueAnimator.ofInt(190, 0).apply {
            duration = 130L
            addUpdateListener {
                shutterFlashAlpha = it.animatedValue as Int
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Active framing bounds (clipped to center square when 1:1 mode active)
        var frameTop = 0f
        var frameBottom = h
        if (showSquareMask && h > w) {
            val barH = (h - w) * 0.5f
            frameTop = barH
            frameBottom = h - barH
            canvas.drawRect(0f, 0f, w, frameTop, maskPaint)
            canvas.drawRect(0f, frameBottom, w, h, maskPaint)
        }

        drawGrid(canvas, 0f, frameTop, w, frameBottom)

        if (showLevel) {
            drawElectronicLevel(canvas, w * 0.5f, (frameTop + frameBottom) * 0.5f)
        }

        if (showHistogram && histogramBins.isNotEmpty()) {
            drawHistogram(canvas, w)
        }

        if (focusAlpha > 0 && focusX >= 0f && focusY >= 0f) {
            drawFocusReticle(canvas)
        }

        if (shutterFlashAlpha > 0) {
            flashPaint.alpha = shutterFlashAlpha
            canvas.drawRect(0f, 0f, w, h, flashPaint)
        }
    }

    private fun drawGrid(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        val w = right - left
        val h = bottom - top
        when (gridType) {
            GridType.NONE -> return
            GridType.THIRDS -> {
                val x1 = left + w / 3f
                val x2 = left + 2f * w / 3f
                val y1 = top + h / 3f
                val y2 = top + 2f * h / 3f
                drawShadowedLine(canvas, x1, top, x1, bottom)
                drawShadowedLine(canvas, x2, top, x2, bottom)
                drawShadowedLine(canvas, left, y1, right, y1)
                drawShadowedLine(canvas, left, y2, right, y2)
            }
            GridType.GOLDEN -> {
                val x1 = left + w * 0.382f
                val x2 = left + w * 0.618f
                val y1 = top + h * 0.382f
                val y2 = top + h * 0.618f
                drawShadowedLine(canvas, x1, top, x1, bottom)
                drawShadowedLine(canvas, x2, top, x2, bottom)
                drawShadowedLine(canvas, left, y1, right, y1)
                drawShadowedLine(canvas, left, y2, right, y2)
            }
            GridType.CROSSHAIR -> {
                val cx = (left + right) * 0.5f
                val cy = (top + bottom) * 0.5f
                val arm = dp(22f)
                drawShadowedLine(canvas, cx - arm, cy, cx + arm, cy)
                drawShadowedLine(canvas, cx, cy - arm, cx, cy + arm)
            }
        }
    }

    private fun drawShadowedLine(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        canvas.drawLine(x1, y1, x2, y2, gridShadowPaint)
        canvas.drawLine(x1, y1, x2, y2, gridPaint)
    }

    private fun drawElectronicLevel(canvas: Canvas, cx: Float, cy: Float) {
        // Compute shortest distance to nearest 90° cardinal axis (0, 90, -90, 180)
        val nearestCardinal = (Math.round(levelRollDegrees / 90f) * 90f)
        val delta = (levelRollDegrees - nearestCardinal).coerceIn(-35f, 35f)
        val isLevel = abs(delta) <= 1.2f

        val halfLen = dp(34f)
        val gap = dp(7f)

        // Fixed subtle reference ticks
        levelPaint.color = if (isLevel) Color.parseColor("#00E676") else Color.argb(140, 255, 255, 255)
        canvas.drawLine(cx - halfLen - dp(12f), cy, cx - halfLen - dp(4f), cy, levelBgPaint)
        canvas.drawLine(cx - halfLen - dp(12f), cy, cx - halfLen - dp(4f), cy, levelPaint)
        canvas.drawLine(cx + halfLen + dp(4f), cy, cx + halfLen + dp(12f), cy, levelBgPaint)
        canvas.drawLine(cx + halfLen + dp(4f), cy, cx + halfLen + dp(12f), cy, levelPaint)

        // Rotating live horizon bar
        canvas.save()
        canvas.rotate(-delta, cx, cy)
        levelPaint.color = if (isLevel) Color.parseColor("#00E676") else Color.argb(215, 255, 255, 255)
        canvas.drawLine(cx - halfLen, cy, cx - gap, cy, levelBgPaint)
        canvas.drawLine(cx - halfLen, cy, cx - gap, cy, levelPaint)
        canvas.drawLine(cx + gap, cy, cx + halfLen, cy, levelBgPaint)
        canvas.drawLine(cx + gap, cy, cx + halfLen, cy, levelPaint)
        canvas.restore()
    }

    private fun drawFocusReticle(canvas: Canvas) {
        val half = dp(34f) * focusScale
        val corner = dp(12f) * focusScale
        val color = if (focusLocked) Color.parseColor("#FF9100") else Color.parseColor("#FFC107")
        focusPaint.color = color
        focusPaint.alpha = focusAlpha

        val l = focusX - half
        val t = focusY - half
        val r = focusX + half
        val b = focusY + half

        // Sleek open corner brackets
        // Top-left
        canvas.drawLine(l, t, l + corner, t, focusPaint)
        canvas.drawLine(l, t, l, t + corner, focusPaint)
        // Top-right
        canvas.drawLine(r - corner, t, r, t, focusPaint)
        canvas.drawLine(r, t, r, t + corner, focusPaint)
        // Bottom-left
        canvas.drawLine(l, b - corner, l, b, focusPaint)
        canvas.drawLine(l, b, l + corner, b, focusPaint)
        // Bottom-right
        canvas.drawLine(r - corner, b, r, b, focusPaint)
        canvas.drawLine(r, b - corner, r, b, focusPaint)

        // Center micro-dot
        canvas.drawCircle(focusX, focusY, dp(2f), focusPaint)

        if (focusLocked) {
            focusTextPaint.color = color
            focusTextPaint.alpha = focusAlpha
            canvas.drawText("AE/AF LOCK", focusX, t - dp(8f), focusTextPaint)
        }

        // Integrated EV brightness bar beside reticle
        if (showFocusEvBar) {
            val barX = if (r + dp(20f) < width) r + dp(14f) else l - dp(14f)
            val barTop = focusY - dp(44f)
            val barBottom = focusY + dp(44f)
            val sunY = barBottom - (barBottom - barTop) * focusEvFraction

            focusPaint.strokeWidth = dp(1.5f)
            canvas.drawLine(barX, barTop, barX, (sunY - dp(8f)).coerceAtLeast(barTop), focusPaint)
            canvas.drawLine(barX, (sunY + dp(8f)).coerceAtMost(barBottom), barX, barBottom, focusPaint)
            canvas.drawCircle(barX, sunY, dp(5.5f), focusPaint)
            focusPaint.strokeWidth = dp(2.2f)
        }
    }

    private fun drawHistogram(canvas: Canvas, viewWidth: Float) {
        val cardW = dp(116f)
        val cardH = dp(48f)
        val margin = dp(12f)
        val left = viewWidth - cardW - margin
        val top = margin
        histRect.set(left, top, left + cardW, top + cardH)

        canvas.drawRoundRect(histRect, dp(8f), dp(8f), histBgPaint)
        canvas.drawRoundRect(histRect, dp(8f), dp(8f), histBorderPaint)

        val pad = dp(5f)
        val innerL = left + pad
        val innerR = left + cardW - pad
        val innerB = top + cardH - pad
        val innerH = cardH - 2f * pad
        val n = histogramBins.size
        if (n < 2) return

        histPath.reset()
        histPath.moveTo(innerL, innerB)
        val stepX = (innerR - innerL) / (n - 1).toFloat()
        for (i in 0 until n) {
            val x = innerL + i * stepX
            val y = innerB - histogramBins[i].coerceIn(0f, 1f) * innerH
            histPath.lineTo(x, y)
        }
        histPath.lineTo(innerR, innerB)
        histPath.close()
        canvas.drawPath(histPath, histFillPaint)
    }
}
