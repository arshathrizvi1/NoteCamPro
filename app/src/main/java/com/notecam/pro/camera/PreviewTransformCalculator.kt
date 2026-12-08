package com.notecam.pro.camera

import kotlin.math.roundToInt

/**
 * Pure, zero-stretch viewfinder & EGL video encoder math matching iPhone Camera,
 * Android CameraX PreviewView, and Blackmagic Camera center-crop projection rules.
 */
object PreviewTransformCalculator {

    /**
     * Computes OpenGL UV center-crop scale factors (scaleX, scaleY in (0, 1]) so the camera
     * preview buffer is NEVER stretched or squished regardless of viewport dimensions or aspect mode.
     *
     * [bufferWidth] and [bufferHeight] are the Camera2 SurfaceTexture buffer dimensions (landscape).
     * [sensorOrientation] is CameraCharacteristics.SENSOR_ORIENTATION (typically 90 or 270).
     * [viewWidth] and [viewHeight] are the target portrait display dimensions.
     */
    fun computeCenterCropUvScale(
        bufferWidth: Int,
        bufferHeight: Int,
        sensorOrientation: Int,
        viewWidth: Int,
        viewHeight: Int
    ): Pair<Float, Float> {
        if (bufferWidth <= 0 || bufferHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return Pair(1f, 1f)
        }

        val rotated = ((sensorOrientation % 180) + 180) % 180 == 90
        val bufDisplayW = if (rotated) bufferHeight.toFloat() else bufferWidth.toFloat()
        val bufDisplayH = if (rotated) bufferWidth.toFloat() else bufferHeight.toFloat()

        val bufRatio = bufDisplayW / bufDisplayH
        val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()

        if (kotlin.math.abs(bufRatio - viewRatio) < 0.002f) {
            return Pair(1f, 1f)
        }

        return if (viewRatio > bufRatio) {
            // View is wider than camera buffer (e.g. 1:1 square view showing 4:3 buffer):
            // Keep full horizontal FOV, center-crop vertically with zero stretch.
            Pair(1f, (bufRatio / viewRatio).coerceIn(0.1f, 1f))
        } else {
            // View is taller than camera buffer:
            // Keep full vertical FOV, center-crop horizontally with zero stretch.
            Pair((viewRatio / bufRatio).coerceIn(0.1f, 1f), 1f)
        }
    }

    /**
     * Computes exact zero-stretch UV scale for our landscape MediaRecorder EGL encoder surface
     * ([videoWidth] x [videoHeight], e.g. 1920x1080).
     *
     * Because our EGL encoder shader rotates the upright portrait SurfaceTexture display space
     * 90° counter-clockwise into the landscape [videoWidth] x [videoHeight] frame, the portrait
     * aspect seen by the encoder is [videoHeight] x [videoWidth] (e.g. 1080x1920 = 9:16).
     * Even if a secondary lens delivers a 4:3 buffer, this center-crops cleanly with ZERO stretch!
     */
    fun computeEglEncoderUvScale(
        bufferWidth: Int,
        bufferHeight: Int,
        sensorOrientation: Int,
        videoWidth: Int,
        videoHeight: Int
    ): Pair<Float, Float> {
        val portraitTargetW = minOf(videoWidth, videoHeight)
        val portraitTargetH = maxOf(videoWidth, videoHeight)
        return computeCenterCropUvScale(
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            sensorOrientation = sensorOrientation,
            viewWidth = portraitTargetW,
            viewHeight = portraitTargetH
        )
    }

    /**
     * Computes exact MP4 MediaRecorder.setOrientationHint(degrees) for our EGL14 Cinema Video
     * encoder, which renders upright portrait display space rotated 90° counter-clockwise into
     * a hardware-universal landscape W x H encoder buffer (e.g. 1920x1080 or 3840x2160).
     *
     * Verified against Android OrientationEventListener (clockwise degrees from natural portrait):
     * - Portrait upright (0°)            -> hint 90°  (player rotates 90° CW -> upright Portrait)
     * - Landscape right-side-up (270°)   -> hint 0°   (already upright Landscape)
     * - Landscape left-side-up (90°)     -> hint 180° (player rotates 180° -> upright Landscape)
     * - Upside-down portrait (180°)      -> hint 270° (player rotates 270° CW -> upright Portrait)
     */
    fun computeEglVideoOrientationHint(deviceOrientationDegrees: Int): Int {
        val normalized = ((deviceOrientationDegrees % 360) + 360) % 360
        val roundedDevice = ((normalized + 45) / 90 * 90) % 360
        return (90 + roundedDevice) % 360
    }

    /**
     * Computes ideal portrait viewfinder dimensions inside [availWidth] x [availHeight]
     * matching real iPhone Camera framing:
     * - 4:3 (portrait 3:4): full width, exact 3:4 height (capped to availHeight)
     * - 1:1 (square): full width, exact 1:1 square
     * - 16:9 (portrait 9:16 / Video): full width, up to exact 9:16 height (never skinny pillarboxed!)
     */
    fun computeViewfinderSize(
        availWidth: Int,
        availHeight: Int,
        aspectRatio: AspectRatioOption,
        isVideoMode: Boolean
    ): Dims {
        if (availWidth <= 0 || availHeight <= 0) return Dims(availWidth, availHeight)

        val effectiveRatio = if (isVideoMode) AspectRatioOption.RATIO_16_9 else aspectRatio
        return when (effectiveRatio) {
            AspectRatioOption.RATIO_1_1 -> {
                val side = minOf(availWidth, availHeight)
                Dims(side, side)
            }
            AspectRatioOption.RATIO_4_3 -> {
                // Portrait 3:4 -> height = width * 4 / 3
                val idealH = (availWidth * 4.0 / 3.0).roundToInt()
                if (idealH <= availHeight) {
                    Dims(availWidth, idealH)
                } else {
                    val w = (availHeight * 3.0 / 4.0).roundToInt()
                    Dims(w, availHeight)
                }
            }
            AspectRatioOption.RATIO_16_9 -> {
                // Portrait 9:16 -> full width up to availHeight; GPU center-crop prevents any stretch!
                val idealH = (availWidth * 16.0 / 9.0).roundToInt()
                Dims(availWidth, minOf(availHeight, idealH))
            }
        }
    }
}
