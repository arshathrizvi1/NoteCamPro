package com.notecam.pro.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.notecam.pro.camera.CinemaFrameGuide
import com.notecam.pro.camera.GridType
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Hardware-accelerated Broadcast & Pro Studio Viewfinder HUD (v6.0):
 * - Composition grids (Rule of Thirds, Golden Ratio, Crosshair)
 * - Cinematic Frame Guides & Aspect Masks (2.39:1 Scope, 1.85:1 Cinema, 9:16 Reels Safe, Action Safe)
 * - Live Electronic Level Horizon bar
 * - Animated Tap-to-Focus reticle + EV slider + AE/AF Lock badge
 * - Live RGB 3-Channel Parade + Luma Histogram
 * - Real-Time Audio dB VU Peak Meter (Video mode)
 * - Compact ARRI/Blackmagic False Color IRE Reference Legend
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

    var cinemaFrameGuide: CinemaFrameGuide = CinemaFrameGuide.NONE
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

    var showAudioMeter: Boolean = false
        set(value) {
            field = value
            if (!value) {
                audioLevelNorm = 0f
                audioPeakHoldNorm = 0f
                audioDb = -60f
            }
            invalidate()
        }

    var showFalseColorLegend: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var levelRollDegrees: Float = 0f

    // Live RGB + Luma Histogram bins (64 bins each)
    private var histogramBins: FloatArray = FloatArray(0)
    private var histRedBins: FloatArray = FloatArray(0)
    private var histGreenBins: FloatArray = FloatArray(0)
    private var histBlueBins: FloatArray = FloatArray(0)

    // Live Audio VU Meter state
    private var audioLevelNorm: Float = 0f // 0..1
    private var audioPeakHoldNorm: Float = 0f
    private var audioDb: Float = -60f
    private var audioIsLive: Boolean = false

    // Focus reticle state
    private var focusX: Float = -1f
    private var focusY: Float = -1f
    private var focusAlpha: Int = 0
    private var focusScale: Float = 1f
    private var focusLocked: Boolean = false
    private var focusEvFraction: Float = 0.5f
    private var showFocusEvBar: Boolean = false
    private var focusAnimator: ValueAnimator? = null
    private val hideFocusRunnable = Runnable {
        if (!focusLocked) fadeOutFocusReticle()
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
        color = Color.argb(165, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val guideBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 193, 7)
        strokeWidth = dp(1.3f)
        style = Paint.Style.STROKE
    }
    private val guideDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 255, 255, 255)
        strokeWidth = dp(1.1f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
    }
    private val guideTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 255, 213, 79)
        textSize = dp(9.5f)
        isFakeBoldText = true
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
        color = Color.argb(165, 10, 10, 14)
        style = Paint.Style.FILL
    }
    private val histBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 255, 255, 255)
        strokeWidth = dp(1f)
        style = Paint.Style.STROKE
    }
    private val histFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 255, 232, 165)
        style = Paint.Style.FILL
    }
    private val histRedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 244, 67, 54)
        style = Paint.Style.FILL
    }
    private val histGreenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 76, 175, 80)
        style = Paint.Style.FILL
    }
    private val histBluePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 33, 150, 243)
        style = Paint.Style.FILL
    }
    private val histLumaStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 255, 255, 255)
        strokeWidth = dp(1.1f)
        style = Paint.Style.STROKE
    }
    private val vuFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val vuTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(8.5f)
        isFakeBoldText = true
    }
    private val histPath = Path()
    private val histRect = RectF()
    private val flashPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    fun updateLevelAngle(rollDegrees: Float) {
        if (!showLevel) return
        levelRollDegrees = levelRollDegrees * 0.78f + rollDegrees * 0.22f
        invalidate()
    }

    fun updateHistogram(bins: FloatArray) {
        if (!showHistogram) return
        histogramBins = bins
        histRedBins = FloatArray(0)
        histGreenBins = FloatArray(0)
        histBlueBins = FloatArray(0)
        invalidate()
    }

    fun updateRgbHistogram(rBins: FloatArray, gBins: FloatArray, bBins: FloatArray, lumaBins: FloatArray) {
        if (!showHistogram) return
        histRedBins = rBins
        histGreenBins = gBins
        histBlueBins = bBins
        histogramBins = lumaBins
        invalidate()
    }

    fun updateAudioLevel(normLevel: Float, db: Float, isLiveRecording: Boolean) {
        audioIsLive = isLiveRecording
        val clamped = normLevel.coerceIn(0f, 1f)
        audioLevelNorm = if (clamped >= audioLevelNorm) clamped else audioLevelNorm * 0.65f + clamped * 0.35f
        audioPeakHoldNorm = if (clamped >= audioPeakHoldNorm) clamped else max(clamped, audioPeakHoldNorm - 0.025f)
        audioDb = db.coerceIn(-60f, 0f)
        if (showAudioMeter) invalidate()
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

        if (cinemaFrameGuide != CinemaFrameGuide.NONE) {
            drawCinemaFrameGuide(canvas, w, h)
        }

        if (showLevel) {
            drawElectronicLevel(canvas, w * 0.5f, (frameTop + frameBottom) * 0.5f)
        }

        if (showHistogram && histogramBins.isNotEmpty()) {
            drawHistogram(canvas, w)
        }

        if (showAudioMeter) {
            drawAudioVuMeter(canvas)
        }

        if (showFalseColorLegend) {
            drawFalseColorLegend(canvas, w, h)
        }

        if (focusAlpha > 0 && focusX >= 0f && focusY >= 0f) {
            drawFocusReticle(canvas)
        }

        if (shutterFlashAlpha > 0) {
            flashPaint.alpha = shutterFlashAlpha
            canvas.drawRect(0f, 0f, w, h, flashPaint)
        }
    }

    private fun drawCinemaFrameGuide(canvas: Canvas, w: Float, h: Float) {
        when (cinemaFrameGuide) {
            CinemaFrameGuide.NONE -> return
            CinemaFrameGuide.SCOPE_239, CinemaFrameGuide.FLAT_185 -> {
                val targetRatio = if (cinemaFrameGuide == CinemaFrameGuide.SCOPE_239) 2.39f else 1.85f
                // Compute landscape cinema crop box centered inside the viewfinder (handles portrait & landscape)
                val targetH = (w / targetRatio).coerceAtMost(h * 0.94f)
                val top = (h - targetH) * 0.5f
                val bottom = top + targetH
                canvas.drawRect(0f, 0f, w, top, maskPaint)
                canvas.drawRect(0f, bottom, w, h, maskPaint)
                canvas.drawLine(0f, top, w, top, guideBorderPaint)
                canvas.drawLine(0f, bottom, w, bottom, guideBorderPaint)
                canvas.drawText(cinemaFrameGuide.badge, dp(10f), top - dp(5f), guideTextPaint)
            }
            CinemaFrameGuide.SOCIAL_916 -> {
                // Reels / TikTok safe zone (top 14%, bottom 24%, right 16% UI overlay clearance)
                val left = w * 0.06f
                val right = w * 0.84f
                val top = h * 0.14f
                val bottom = h * 0.76f
                canvas.drawRect(left, top, right, bottom, guideDashPaint)
                canvas.drawText("9:16 REELS SAFE", left + dp(6f), top + dp(14f), guideTextPaint)
            }
            CinemaFrameGuide.ACTION_SAFE -> {
                val insetX = w * 0.05f
                val insetY = h * 0.05f
                canvas.drawRect(insetX, insetY, w - insetX, h - insetY, guideBorderPaint)
                val titleX = w * 0.10f
                val titleY = h * 0.10f
                canvas.drawRect(titleX, titleY, w - titleX, h - titleY, guideDashPaint)
                canvas.drawText("90% ACTION / TITLE SAFE", titleX + dp(6f), titleY + dp(13f), guideTextPaint)
            }
        }
    }

    private fun drawAudioVuMeter(canvas: Canvas) {
        val margin = dp(12f)
        val top = dp(52f)
        val cardW = dp(112f)
        val cardH = dp(28f)
        histRect.set(margin, top, margin + cardW, top + cardH)
        canvas.drawRoundRect(histRect, dp(7f), dp(7f), histBgPaint)
        canvas.drawRoundRect(histRect, dp(7f), dp(7f), histBorderPaint)

        val label = if (!audioIsLive) {
            "MIC READY"
        } else if (audioDb > -2f) {
            "CLIP!"
        } else {
            String.format(Locale.US, "%d dB", audioDb.roundToInt())
        }
        vuTextPaint.color = if (audioIsLive && audioDb > -3f) Color.parseColor("#FF5252") else Color.WHITE
        canvas.drawText(label, margin + dp(7f), top + dp(11f), vuTextPaint)

        // Segmented 16-bar broadcast LED VU meter
        val barLeft = margin + dp(7f)
        val barRight = margin + cardW - dp(7f)
        val barTop = top + dp(16f)
        val barBottom = top + dp(22f)
        val segments = 16
        val gap = dp(1.5f)
        val segW = (barRight - barLeft - gap * (segments - 1)) / segments
        val activeSegs = (audioLevelNorm * segments).roundToInt().coerceIn(0, segments)
        val peakSeg = (audioPeakHoldNorm * segments).roundToInt().coerceIn(0, segments) - 1

        for (i in 0 until segments) {
            val sx = barLeft + i * (segW + gap)
            val isLit = i < activeSegs || (audioIsLive && i == peakSeg && peakSeg >= 0)
            vuFillPaint.color = when {
                !isLit -> Color.argb(55, 255, 255, 255)
                i >= 13 -> Color.parseColor("#FF3D00") // Red Peak (-3..0 dB)
                i >= 10 -> Color.parseColor("#FFC107") // Amber (-12..-3 dB)
                else -> Color.parseColor("#00E676")    // Green Nominal
            }
            canvas.drawRoundRect(sx, barTop, sx + segW, barBottom, dp(1f), dp(1f), vuFillPaint)
        }
    }

    private fun drawFalseColorLegend(canvas: Canvas, w: Float, h: Float) {
        val barW = (w * 0.78f).coerceAtMost(dp(260f))
        val barH = dp(16f)
        val left = (w - barW) * 0.5f
        val top = h - barH - dp(8f)
        histRect.set(left - dp(4f), top - dp(3f), left + barW + dp(4f), top + barH + dp(3f))
        canvas.drawRoundRect(histRect, dp(6f), dp(6f), histBgPaint)

        val colors = intArrayOf(
            Color.rgb(132, 5, 217),   // 0-4% Purple
            Color.rgb(15, 71, 245),   // 10% Blue
            Color.rgb(5, 184, 224),   // 20% Cyan
            Color.rgb(36, 214, 76),   // 42% Green (Mid Gray)
            Color.rgb(255, 158, 189), // 58% Pink (Skin)
            Color.rgb(255, 235, 31),  // 82% Yellow
            Color.rgb(255, 117, 5),   // 92% Orange
            Color.rgb(255, 15, 15)    // 98% Red Clip
        )
        val labels = arrayOf("0", "10", "20", "42", "SKIN", "82", "92", "CLIP")
        val sw = barW / colors.size
        vuTextPaint.textAlign = Paint.Align.CENTER
        vuTextPaint.textSize = dp(7.5f)
        for (i in colors.indices) {
            val sx = left + i * sw
            vuFillPaint.color = colors[i]
            canvas.drawRect(sx, top, sx + sw - dp(1f), top + dp(7f), vuFillPaint)
            vuTextPaint.color = Color.WHITE
            canvas.drawText(labels[i], sx + sw * 0.5f, top + barH - dp(1f), vuTextPaint)
        }
        vuTextPaint.textAlign = Paint.Align.LEFT
        vuTextPaint.textSize = dp(8.5f)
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
        val nearestCardinal = (Math.round(levelRollDegrees / 90f) * 90f)
        val delta = (levelRollDegrees - nearestCardinal).coerceIn(-35f, 35f)
        val isLevel = abs(delta) <= 1.2f

        val halfLen = dp(34f)
        val gap = dp(7f)

        levelPaint.color = if (isLevel) Color.parseColor("#00E676") else Color.argb(140, 255, 255, 255)
        canvas.drawLine(cx - halfLen - dp(12f), cy, cx - halfLen - dp(4f), cy, levelBgPaint)
        canvas.drawLine(cx - halfLen - dp(12f), cy, cx - halfLen - dp(4f), cy, levelPaint)
        canvas.drawLine(cx + halfLen + dp(4f), cy, cx + halfLen + dp(12f), cy, levelBgPaint)
        canvas.drawLine(cx + halfLen + dp(4f), cy, cx + halfLen + dp(12f), cy, levelPaint)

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

        canvas.drawLine(l, t, l + corner, t, focusPaint)
        canvas.drawLine(l, t, l, t + corner, focusPaint)
        canvas.drawLine(r - corner, t, r, t, focusPaint)
        canvas.drawLine(r, t, r, t + corner, focusPaint)
        canvas.drawLine(l, b - corner, l, b, focusPaint)
        canvas.drawLine(l, b, l + corner, b, focusPaint)
        canvas.drawLine(r - corner, b, r, b, focusPaint)
        canvas.drawLine(r, b - corner, r, b, focusPaint)

        canvas.drawCircle(focusX, focusY, dp(2f), focusPaint)

        if (focusLocked) {
            focusTextPaint.color = color
            focusTextPaint.alpha = focusAlpha
            canvas.drawText("AE/AF LOCK", focusX, t - dp(8f), focusTextPaint)
        }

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
        val cardW = dp(124f)
        val cardH = dp(52f)
        val margin = dp(12f)
        val left = viewWidth - cardW - margin
        val top = dp(52f)
        histRect.set(left, top, left + cardW, top + cardH)

        canvas.drawRoundRect(histRect, dp(8f), dp(8f), histBgPaint)
        canvas.drawRoundRect(histRect, dp(8f), dp(8f), histBorderPaint)

        val pad = dp(5f)
        val innerL = left + pad
        val innerR = left + cardW - pad
        val innerB = top + cardH - pad
        val innerH = cardH - 2f * pad

        val hasRgb = histRedBins.size >= 2 && histGreenBins.size == histRedBins.size && histBlueBins.size == histRedBins.size
        if (hasRgb) {
            drawHistogramCurve(canvas, histRedBins, innerL, innerR, innerB, innerH, histRedPaint, fill = true)
            drawHistogramCurve(canvas, histGreenBins, innerL, innerR, innerB, innerH, histGreenPaint, fill = true)
            drawHistogramCurve(canvas, histBlueBins, innerL, innerR, innerB, innerH, histBluePaint, fill = true)
            drawHistogramCurve(canvas, histogramBins, innerL, innerR, innerB, innerH, histLumaStrokePaint, fill = false)
        } else {
            drawHistogramCurve(canvas, histogramBins, innerL, innerR, innerB, innerH, histFillPaint, fill = true)
        }
    }

    private fun drawHistogramCurve(
        canvas: Canvas,
        bins: FloatArray,
        innerL: Float,
        innerR: Float,
        innerB: Float,
        innerH: Float,
        paint: Paint,
        fill: Boolean
    ) {
        val n = bins.size
        if (n < 2) return
        histPath.reset()
        val stepX = (innerR - innerL) / (n - 1).toFloat()
        if (fill) {
            histPath.moveTo(innerL, innerB)
            for (i in 0 until n) {
                val x = innerL + i * stepX
                val y = innerB - bins[i].coerceIn(0f, 1f) * innerH
                histPath.lineTo(x, y)
            }
            histPath.lineTo(innerR, innerB)
            histPath.close()
        } else {
            for (i in 0 until n) {
                val x = innerL + i * stepX
                val y = innerB - bins[i].coerceIn(0f, 1f) * innerH
                if (i == 0) histPath.moveTo(x, y) else histPath.lineTo(x, y)
            }
        }
        canvas.drawPath(histPath, paint)
    }
}
