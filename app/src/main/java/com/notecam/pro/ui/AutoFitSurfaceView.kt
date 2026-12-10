package com.notecam.pro.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * Aspect-ratio-locked SurfaceView for zero-lag, distortion-free Camera2 viewfinder preview.
 */
class AutoFitSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var ratioWidth = 0
    private var ratioHeight = 0

    /**
     * Sets the desired display aspect ratio in view orientation (portrait: width <= height).
     */
    fun setAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (ratioWidth == width && ratioHeight == height) return
        ratioWidth = width
        ratioHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availWidth = MeasureSpec.getSize(widthMeasureSpec)
        val availHeight = MeasureSpec.getSize(heightMeasureSpec)
        if (ratioWidth == 0 || ratioHeight == 0 || availWidth == 0 || availHeight == 0) {
            setMeasuredDimension(availWidth, availHeight)
            return
        }

        // Fit inside available bounds without cropping or stretching
        val targetWidth: Int
        val targetHeight: Int
        if (availWidth.toLong() * ratioHeight <= availHeight.toLong() * ratioWidth) {
            targetWidth = availWidth
            targetHeight = (availWidth.toFloat() * ratioHeight / ratioWidth).roundToInt()
        } else {
            targetHeight = availHeight
            targetWidth = (availHeight.toFloat() * ratioWidth / ratioHeight).roundToInt()
        }
        setMeasuredDimension(targetWidth, targetHeight)
    }
}
