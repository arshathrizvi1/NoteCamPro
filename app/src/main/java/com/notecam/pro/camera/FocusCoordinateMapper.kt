package com.notecam.pro.camera

import kotlin.math.roundToInt

data class SensorRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * Pure coordinate transformer that maps a touch point on the portrait viewfinder
 * into the active Camera2 sensor MeteringRectangle, handling sensor rotation,
 * front-camera mirroring, and active zoom crop region.
 */
object FocusCoordinateMapper {

    fun mapTapToSensorRegion(
        touchX: Float,
        touchY: Float,
        viewWidth: Int,
        viewHeight: Int,
        sensorOrientation: Int,
        isFrontFacing: Boolean,
        cropRegion: SensorRect,
        regionFraction: Float = 0.14f
    ): SensorRect {
        if (viewWidth <= 0 || viewHeight <= 0 || cropRegion.width <= 0 || cropRegion.height <= 0) {
            return cropRegion
        }

        // Normalized [0, 1] coordinates in view space (portrait)
        var nx = (touchX / viewWidth.toFloat()).coerceIn(0f, 1f)
        val ny = (touchY / viewHeight.toFloat()).coerceIn(0f, 1f)

        // Front preview is horizontally mirrored relative to sensor
        if (isFrontFacing) {
            nx = 1f - nx
        }

        // Map portrait view space -> sensor space according to sensor orientation
        val (sx, sy) = when ((sensorOrientation % 360 + 360) % 360) {
            90 -> Pair(ny, 1f - nx)
            180 -> Pair(1f - nx, 1f - ny)
            270 -> Pair(1f - ny, nx)
            else -> Pair(nx, ny)
        }

        val centerX = cropRegion.left + (sx * cropRegion.width).roundToInt()
        val centerY = cropRegion.top + (sy * cropRegion.height).roundToInt()

        val halfW = (cropRegion.width * regionFraction * 0.5f).roundToInt().coerceAtLeast(32)
        val halfH = (cropRegion.height * regionFraction * 0.5f).roundToInt().coerceAtLeast(32)

        val left = (centerX - halfW).coerceIn(cropRegion.left, (cropRegion.right - 2).coerceAtLeast(cropRegion.left))
        val top = (centerY - halfH).coerceIn(cropRegion.top, (cropRegion.bottom - 2).coerceAtLeast(cropRegion.top))
        val right = (centerX + halfW).coerceIn((left + 2).coerceAtMost(cropRegion.right), cropRegion.right)
        val bottom = (centerY + halfH).coerceIn((top + 2).coerceAtMost(cropRegion.bottom), cropRegion.bottom)

        return SensorRect(left, top, right, bottom)
    }

    /**
     * Computes legacy SCALER_CROP_REGION for zoom ratios when CONTROL_ZOOM_RATIO is unavailable.
     */
    fun computeZoomCropRegion(activeArray: SensorRect, zoomRatio: Float): SensorRect {
        val safeZoom = zoomRatio.coerceAtLeast(1.0f)
        val cropW = (activeArray.width / safeZoom).roundToInt().coerceIn(2, activeArray.width)
        val cropH = (activeArray.height / safeZoom).roundToInt().coerceIn(2, activeArray.height)
        val left = activeArray.left + (activeArray.width - cropW) / 2
        val top = activeArray.top + (activeArray.height - cropH) / 2
        return SensorRect(left, top, left + cropW, top + cropH)
    }
}
