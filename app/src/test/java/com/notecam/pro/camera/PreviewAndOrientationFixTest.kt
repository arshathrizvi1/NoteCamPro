package com.notecam.pro.camera

import androidx.exifinterface.media.ExifInterface
import com.notecam.pro.processing.JpegOrientationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PreviewAndOrientationFixTest {

    @Test
    fun centerCropUvScale_exact4by3MatchHasZeroCropOrStretch() {
        // Landscape 1440x1080 rotated 90 deg -> portrait 1080x1440 inside 1080x1440 view
        val (sx, sy) = PreviewTransformCalculator.computeCenterCropUvScale(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 90,
            viewWidth = 1080,
            viewHeight = 1440
        )
        assertEquals(1.0f, sx, 0.005f)
        assertEquals(1.0f, sy, 0.005f)
    }

    @Test
    fun centerCropUvScale_1by1SquareViewOver4by3BufferCropsVerticallyWithZeroStretch() {
        // Landscape 1440x1080 rotated 90 deg (portrait aspect 0.75) inside 1080x1080 square view (aspect 1.0)
        val (sx, sy) = PreviewTransformCalculator.computeCenterCropUvScale(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 90,
            viewWidth = 1080,
            viewHeight = 1080
        )
        assertEquals(1.0f, sx, 0.005f)
        assertEquals(0.75f, sy, 0.005f)
    }

    @Test
    fun centerCropUvScale_tall16by9ViewOver4by3BufferCropsHorizontallyWithZeroStretch() {
        // Landscape 1440x1080 rotated 90 deg (portrait aspect 0.75) inside 1080x1920 view (aspect 0.5625)
        val (sx, sy) = PreviewTransformCalculator.computeCenterCropUvScale(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 90,
            viewWidth = 1080,
            viewHeight = 1920
        )
        assertEquals(0.75f, sx, 0.005f) // 0.5625 / 0.75 = 0.75
        assertEquals(1.0f, sy, 0.005f)
    }

    @Test
    fun viewfinderSize_matchesIphoneStyleFullWidthForAllRatios() {
        val availW = 1080
        val availH = 2040

        val size43 = PreviewTransformCalculator.computeViewfinderSize(availW, availH, AspectRatioOption.RATIO_4_3, false)
        assertEquals(Dims(1080, 1440), size43)

        val size11 = PreviewTransformCalculator.computeViewfinderSize(availW, availH, AspectRatioOption.RATIO_1_1, false)
        assertEquals(Dims(1080, 1080), size11)

        val size169 = PreviewTransformCalculator.computeViewfinderSize(availW, availH, AspectRatioOption.RATIO_16_9, false)
        assertEquals(Dims(1080, 1920), size169)

        // Even on a shorter available container, 16:9 stays full width (no skinny pillarbox) and GPU center-crops cleanly
        val short169 = PreviewTransformCalculator.computeViewfinderSize(1080, 1600, AspectRatioOption.RATIO_16_9, true)
        assertEquals(Dims(1080, 1600), short169)
        val (sx, sy) = PreviewTransformCalculator.computeCenterCropUvScale(1920, 1080, 90, short169.width, short169.height)
        assertTrue("Expected vertical center-crop (<1) with full width (1.0)", abs(sx - 1f) < 0.005f && sy < 0.90f)
    }

    @Test
    fun jpegOrientation_xiaomiMediaTekAlreadyRotatedPixelsDoesNotDoubleRotate() {
        // Xiaomi MediaTek HAL physically rotates JPEG pixels to 3000x4000 and stamps EXIF ORIENTATION_NORMAL (1)
        val rot = JpegOrientationHelper.resolveRotationDegrees(
            sourceExifOrientation = ExifInterface.ORIENTATION_NORMAL,
            rawWidth = 3000,
            rawHeight = 4000,
            requestedJpegOrientation = 90
        )
        assertEquals(0, rot)
    }

    @Test
    fun jpegOrientation_qualcommExifRotatedPixelsRotatesOnceToUpright() {
        // Qualcomm HAL keeps landscape 4000x3000 pixels and stamps EXIF ORIENTATION_ROTATE_90 (6)
        val rotBack = JpegOrientationHelper.resolveRotationDegrees(
            sourceExifOrientation = ExifInterface.ORIENTATION_ROTATE_90,
            rawWidth = 4000,
            rawHeight = 3000,
            requestedJpegOrientation = 90
        )
        assertEquals(90, rotBack)

        val rotFront = JpegOrientationHelper.resolveRotationDegrees(
            sourceExifOrientation = ExifInterface.ORIENTATION_ROTATE_270,
            rawWidth = 4000,
            rawHeight = 3000,
            requestedJpegOrientation = 270
        )
        assertEquals(270, rotFront)
    }

    @Test
    fun jpegOrientation_missingExifStillAvoidsDoubleRotatingAlreadyPortraitPixels() {
        val rotAlreadyPortrait = JpegOrientationHelper.resolveRotationDegrees(
            sourceExifOrientation = ExifInterface.ORIENTATION_UNDEFINED,
            rawWidth = 3000,
            rawHeight = 4000,
            requestedJpegOrientation = 90
        )
        assertEquals(0, rotAlreadyPortrait)

        val rotLandscapeNeeds90 = JpegOrientationHelper.resolveRotationDegrees(
            sourceExifOrientation = ExifInterface.ORIENTATION_UNDEFINED,
            rawWidth = 4000,
            rawHeight = 3000,
            requestedJpegOrientation = 90
        )
        assertEquals(90, rotLandscapeNeeds90)
    }

    @Test
    fun eglEncoderUvScale_zeroStretchFor16by9AndCenterCropFor4by3Lens() {
        // Exact 16:9 1080p stream into 1920x1080 encoder -> (1.0, 1.0) zero crop, zero stretch
        val (sx1080, sy1080) = PreviewTransformCalculator.computeEglEncoderUvScale(
            bufferWidth = 1920,
            bufferHeight = 1080,
            sensorOrientation = 90,
            videoWidth = 1920,
            videoHeight = 1080
        )
        assertEquals(1.0f, sx1080, 0.005f)
        assertEquals(1.0f, sy1080, 0.005f)

        // Even if a secondary lens only offers 4:3 (1440x1080) while recording 1920x1080,
        // GPU encoder center-crops cleanly (0.75, 1.0) with ZERO aspect-ratio stretch!
        val (sx43, sy43) = PreviewTransformCalculator.computeEglEncoderUvScale(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 90,
            videoWidth = 1920,
            videoHeight = 1080
        )
        assertEquals(0.75f, sx43, 0.005f)
        assertEquals(1.0f, sy43, 0.005f)
    }

    @Test
    fun eglVideoOrientationHint_exactUprightForAllFourDeviceOrientations() {
        assertEquals(90, PreviewTransformCalculator.computeEglVideoOrientationHint(0))     // Portrait upright
        assertEquals(0, PreviewTransformCalculator.computeEglVideoOrientationHint(270))    // Normal Landscape (CCW)
        assertEquals(180, PreviewTransformCalculator.computeEglVideoOrientationHint(90))   // Reverse Landscape (CW)
        assertEquals(270, PreviewTransformCalculator.computeEglVideoOrientationHint(180))  // Upside-down Portrait
        assertEquals(90, PreviewTransformCalculator.computeEglVideoOrientationHint(355))   // Near-0 jitter snaps to 90
    }
}
