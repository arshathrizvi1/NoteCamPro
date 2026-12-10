package com.notecam.pro.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Multi-Frame Robust Night Mode Stacker.
 *
 * Stacks 2–4 rapid burst frames using outlier-rejected temporal averaging:
 * - Stationary pixels average together to slash MediaTek high-ISO sensor noise.
 * - Moving pixels diverge from the reference frame and are rejected smoothly to prevent ghosting.
 * - Applies gentle shadow lift (gamma recovery) and noise-gated sharpening.
 */
object NightStackProcessor {

    private const val STRIP_HEIGHT = 512

    fun stackJpegBurst(
        frames: List<ByteArray>,
        jpegQuality: Int = 98,
        shadowLiftStrength: Float = 0.22f
    ): ByteArray {
        if (frames.isEmpty()) return ByteArray(0)
        if (frames.size == 1) return frames.first()

        // Prefer native OpenCV C++ AlignMTB handheld registration + motion-aware temporal denoise!
        OpenCvPhotoEngine.alignAndStackBurst(
            frames = frames,
            shadowLiftStrength = shadowLiftStrength,
            jpegQuality = jpegQuality
        )?.let { return it }

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val refBytes = frames.first()
        BitmapFactory.decodeByteArray(refBytes, 0, refBytes.size, boundsOpts)
        val width = boundsOpts.outWidth
        val height = boundsOpts.outHeight
        if (width <= 0 || height <= 0) return refBytes

        val decoders = frames.mapNotNull { createRegionDecoder(it) }
            .filter { it.width == width && it.height == height }

        if (decoders.size < 2) {
            decoders.forEach { it.recycle() }
            return refBytes
        }

        val outputBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val stripBuffers = Array(decoders.size) { IntArray(width * STRIP_HEIGHT) }
        val outBuf = IntArray(width * STRIP_HEIGHT)

        try {
            var y = 0
            while (y < height) {
                val stripH = min(STRIP_HEIGHT, height - y)
                val rect = Rect(0, y, width, y + stripH)
                val activeCount = decoders.size
                val decodedBitmaps = arrayOfNulls<Bitmap>(activeCount)

                var valid = 0
                for (f in 0 until activeCount) {
                    val bmp = decoders[f].decodeRegion(rect, decodeOpts)
                    if (bmp != null) {
                        bmp.getPixels(stripBuffers[valid], 0, width, 0, 0, width, stripH)
                        decodedBitmaps[f] = bmp
                        valid++
                    }
                }

                if (valid >= 2) {
                    val activeArrays = Array(valid) { stripBuffers[it] }
                    stackStripPixels(activeArrays, width, stripH, outBuf, shadowLiftStrength)
                    outputBitmap.setPixels(outBuf, 0, width, 0, y, width, stripH)
                } else if (valid == 1) {
                    outputBitmap.setPixels(stripBuffers[0], 0, width, 0, y, width, stripH)
                }

                decodedBitmaps.forEach { it?.recycle() }
                y += stripH
            }

            val baos = ByteArrayOutputStream(refBytes.size)
            outputBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(85, 100), baos)
            return baos.toByteArray()
        } finally {
            decoders.forEach { it.recycle() }
            outputBitmap.recycle()
        }
    }

    /**
     * Pure pixel-level robust multi-frame noise reduction + low-light shadow lift (JVM unit-testable).
     */
    fun stackStripPixels(
        frames: Array<IntArray>,
        width: Int,
        height: Int,
        out: IntArray,
        shadowLiftStrength: Float = 0.22f
    ) {
        val frameCount = frames.size
        if (frameCount == 0) return
        val count = width * height
        if (frameCount == 1) {
            System.arraycopy(frames[0], 0, out, 0, count)
            return
        }

        val inv255 = 1f / 255f
        // Robustness threshold: pixels differing > ~26/255 from temporal median are rejected as motion outliers
        val invTwoSigmaSq = 1f / (2f * 26f * 26f)

        val rVals = IntArray(frameCount)
        val gVals = IntArray(frameCount)
        val bVals = IntArray(frameCount)

        for (i in 0 until count) {
            for (f in 0 until frameCount) {
                val px = frames[f][i]
                rVals[f] = (px shr 16) and 0xFF
                gVals[f] = (px shr 8) and 0xFF
                bVals[f] = px and 0xFF
            }

            // Fast zero-allocation median anchor eliminates reference-frame noise bias
            val medR = medianOf(rVals, frameCount)
            val medG = medianOf(gVals, frameCount)
            val medB = medianOf(bVals, frameCount)

            var accR = 0f
            var accG = 0f
            var accB = 0f
            var accW = 0f

            for (f in 0 until frameCount) {
                val px = frames[f][i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF

                val dr = r - medR
                val dg = g - medG
                val db = b - medB
                val distSq = (dr * dr + dg * dg + db * db) / 3f

                val w = exp(-distSq * invTwoSigmaSq)
                accR += r * w
                accG += g * w
                accB += b * w
                accW += w
            }

            val safeW = if (accW > 1e-5f) accW else 1f
            var rNorm = (if (accW > 1e-5f) accR / safeW else medR) * inv255
            var gNorm = (if (accW > 1e-5f) accG / safeW else medG) * inv255
            var bNorm = (if (accW > 1e-5f) accB / safeW else medB) * inv255

            // Adaptive low-light shadow lift without blowing out streetlamps/highlights
            if (shadowLiftStrength > 0f) {
                val luma = 0.299f * rNorm + 0.587f * gNorm + 0.114f * bNorm
                if (luma > 0.004f && luma < 0.72f) {
                    val liftedLuma = luma.pow(1f - shadowLiftStrength)
                    val gain = (liftedLuma / luma).coerceIn(1f, 1.85f)
                    // Smooth taper near 0.72 so highlights never clip
                    val blend = ((0.72f - luma) / 0.72f).coerceIn(0f, 1f)
                    val finalGain = 1f + (gain - 1f) * blend
                    rNorm = (rNorm * finalGain).coerceIn(0f, 1f)
                    gNorm = (gNorm * finalGain).coerceIn(0f, 1f)
                    bNorm = (bNorm * finalGain).coerceIn(0f, 1f)
                }
            }

            val rr = (rNorm * 255f).roundToInt().coerceIn(0, 255)
            val gg = (gNorm * 255f).roundToInt().coerceIn(0, 255)
            val bb = (bNorm * 255f).roundToInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
        }
    }

    private fun medianOf(arr: IntArray, n: Int): Float {
        // Insertion sort in-place for tiny n (2..6) with zero allocation
        for (i in 1 until n) {
            val key = arr[i]
            var j = i - 1
            while (j >= 0 && arr[j] > key) {
                arr[j + 1] = arr[j]
                j--
            }
            arr[j + 1] = key
        }
        return if (n % 2 == 1) {
            arr[n / 2].toFloat()
        } else {
            (arr[n / 2 - 1] + arr[n / 2]) * 0.5f
        }
    }

    private fun createRegionDecoder(bytes: ByteArray): BitmapRegionDecoder? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            }
        } catch (_: Exception) {
            null
        }
    }
}
