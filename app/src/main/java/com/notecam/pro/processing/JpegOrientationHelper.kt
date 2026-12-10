package com.notecam.pro.processing

import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream

/**
 * Resolves exact clockwise rotation needed to make Camera2 JPEG pixels physically upright,
 * eliminating double-rotation bugs across Xiaomi MediaTek HALs (which physically rotate pixels
 * and write EXIF=NORMAL) and Qualcomm HALs (which keep landscape pixels and write EXIF=ROTATE_90).
 */
object JpegOrientationHelper {

    fun readExifOrientation(jpegBytes: ByteArray): Int {
        return try {
            ExifInterface(ByteArrayInputStream(jpegBytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_UNDEFINED
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_UNDEFINED
        }
    }

    /**
     * Pure JVM-testable resolver returning clockwise rotation degrees (0, 90, 180, or 270)
     * needed to bake [rawWidth]x[rawHeight] pixels into upright orientation.
     */
    fun resolveRotationDegrees(
        sourceExifOrientation: Int,
        rawWidth: Int,
        rawHeight: Int,
        requestedJpegOrientation: Int
    ): Int {
        return when (sourceExifOrientation) {
            ExifInterface.ORIENTATION_NORMAL -> {
                // HAL explicitly stamped NORMAL (1) — pixels are ALREADY physically upright!
                0
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> {
                // EXIF orientation missing/undefined (rare HAL): infer safely without double-rotating.
                val normalizedReq = ((requestedJpegOrientation % 360) + 360) % 360
                val wantsPortrait = normalizedReq == 90 || normalizedReq == 270
                if (wantsPortrait && rawHeight > rawWidth) {
                    // Pixels are already portrait -> HAL already rotated them!
                    0
                } else {
                    normalizedReq
                }
            }
        }
    }
}
