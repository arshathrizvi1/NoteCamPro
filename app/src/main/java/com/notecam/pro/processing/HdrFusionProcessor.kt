package com.notecam.pro.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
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
 * Multi-frame Exposure Fusion HDR+ processor inspired by Mertens Exposure Fusion,
 * with anti-ghosting protection, filmic tone mapping, and luminance micro-contrast polish.
 *
 * Uses strip-based decoding via BitmapRegionDecoder so even 12MP–108MP captures merge cleanly
 * with bounded RAM usage on mid-range MediaTek devices like Redmi Note 14.
 */
object HdrFusionProcessor {

    private const val STRIP_HEIGHT = 512

    /**
     * Merges three bracketed JPEG captures ([underBytes] = -EV, [midBytes] = 0EV, [overBytes] = +EV)
     * into a single high-dynamic-range JPEG byte array.
     */
    fun fuseJpegBrackets(
        underBytes: ByteArray,
        midBytes: ByteArray,
        overBytes: ByteArray,
        jpegQuality: Int = 98
    ): ByteArray {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(midBytes, 0, midBytes.size, boundsOpts)
        val width = boundsOpts.outWidth
        val height = boundsOpts.outHeight
        if (width <= 0 || height <= 0) return midBytes

        // Cap working dimensions safely at 4096px long edge if sensor returned ultra-high-res 108MP
        val sampleSize = computeSampleSize(width, height, maxLongEdge = 4200)
        if (sampleSize > 1) {
            return fuseDownsampled(underBytes, midBytes, overBytes, sampleSize, jpegQuality)
        }

        val underDecoder = createRegionDecoder(underBytes)
        val midDecoder = createRegionDecoder(midBytes)
        val overDecoder = createRegionDecoder(overBytes)

        if (underDecoder == null || midDecoder == null || overDecoder == null) {
            underDecoder?.recycle()
            midDecoder?.recycle()
            overDecoder?.recycle()
            return midBytes
        }

        // Verify matching dimensions; fallback gracefully if HAL changed size mid-burst
        if (underDecoder.width != width || underDecoder.height != height ||
            overDecoder.width != width || overDecoder.height != height
        ) {
            underDecoder.recycle()
            midDecoder.recycle()
            overDecoder.recycle()
            return midBytes
        }

        val outputBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val maxPixels = width * STRIP_HEIGHT
        val underBuf = IntArray(maxPixels)
        val midBuf = IntArray(maxPixels)
        val overBuf = IntArray(maxPixels)
        val outBuf = IntArray(maxPixels)

        try {
            var y = 0
            while (y < height) {
                val stripH = min(STRIP_HEIGHT, height - y)
                val rect = Rect(0, y, width, y + stripH)

                val uBmp = underDecoder.decodeRegion(rect, decodeOpts)
                val mBmp = midDecoder.decodeRegion(rect, decodeOpts)
                val oBmp = overDecoder.decodeRegion(rect, decodeOpts)

                if (uBmp != null && mBmp != null && oBmp != null) {
                    uBmp.getPixels(underBuf, 0, width, 0, 0, width, stripH)
                    mBmp.getPixels(midBuf, 0, width, 0, 0, width, stripH)
                    oBmp.getPixels(overBuf, 0, width, 0, 0, width, stripH)

                    fuseStripPixels(underBuf, midBuf, overBuf, width, stripH, outBuf)
                    outputBitmap.setPixels(outBuf, 0, width, 0, y, width, stripH)
                }

                uBmp?.recycle()
                mBmp?.recycle()
                oBmp?.recycle()
                y += stripH
            }

            val baos = ByteArrayOutputStream(midBytes.size)
            outputBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(85, 100), baos)
            return baos.toByteArray()
        } finally {
            underDecoder.recycle()
            midDecoder.recycle()
            overDecoder.recycle()
            outputBitmap.recycle()
        }
    }

    private fun fuseDownsampled(
        underBytes: ByteArray,
        midBytes: ByteArray,
        overBytes: ByteArray,
        sampleSize: Int,
        jpegQuality: Int
    ): ByteArray {
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val uBmp = BitmapFactory.decodeByteArray(underBytes, 0, underBytes.size, opts) ?: return midBytes
        val mBmp = BitmapFactory.decodeByteArray(midBytes, 0, midBytes.size, opts)
        val oBmp = BitmapFactory.decodeByteArray(overBytes, 0, overBytes.size, opts)
        if (mBmp == null || oBmp == null || uBmp.width != mBmp.width || uBmp.height != mBmp.height ||
            oBmp.width != mBmp.width || oBmp.height != mBmp.height
        ) {
            uBmp.recycle()
            mBmp?.recycle()
            oBmp?.recycle()
            return midBytes
        }

        val w = mBmp.width
        val h = mBmp.height
        val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val underBuf = IntArray(w * min(STRIP_HEIGHT, h))
        val midBuf = IntArray(w * min(STRIP_HEIGHT, h))
        val overBuf = IntArray(w * min(STRIP_HEIGHT, h))
        val outBuf = IntArray(w * min(STRIP_HEIGHT, h))

        try {
            var y = 0
            while (y < h) {
                val stripH = min(STRIP_HEIGHT, h - y)
                uBmp.getPixels(underBuf, 0, w, 0, y, w, stripH)
                mBmp.getPixels(midBuf, 0, w, 0, y, w, stripH)
                oBmp.getPixels(overBuf, 0, w, 0, y, w, stripH)
                fuseStripPixels(underBuf, midBuf, overBuf, w, stripH, outBuf)
                outBmp.setPixels(outBuf, 0, w, 0, y, w, stripH)
                y += stripH
            }
            val baos = ByteArrayOutputStream(midBytes.size)
            outBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(85, 100), baos)
            return baos.toByteArray()
        } finally {
            uBmp.recycle()
            mBmp.recycle()
            oBmp.recycle()
            outBmp.recycle()
        }
    }

    /**
     * Pure pixel-level Exposure Fusion kernel (JVM unit-testable).
     *
     * Combines under-exposed, normal, and over-exposed ARGB strips using:
     * 1. Well-exposedness Gaussian weighting around mid-tone (recovers bright highlights from [under]
     *    and deep shadows from [over]).
     * 2. Saturation boost weighting to favor vivid, non-clipped color channels.
     * 3. Anti-ghosting consistency gate comparing luminance against [mid] so moving subjects stay crisp.
     * 4. Filmic S-curve local contrast + subtle luminance micro-sharpening.
     */
    fun fuseStripPixels(
        under: IntArray,
        mid: IntArray,
        over: IntArray,
        width: Int,
        height: Int,
        out: IntArray
    ) {
        val count = width * height
        val lumaBuf = FloatArray(count)
        val rBuf = FloatArray(count)
        val gBuf = FloatArray(count)
        val bBuf = FloatArray(count)

        val inv255 = 1f / 255f
        // Precomputed Gaussian divisor: 2 * sigma^2 with sigma = 0.23
        val invTwoSigmaSq = 1f / (2f * 0.23f * 0.23f)

        for (i in 0 until count) {
            val uPx = under[i]
            val mPx = mid[i]
            val oPx = over[i]

            val ur = ((uPx shr 16) and 0xFF) * inv255
            val ug = ((uPx shr 8) and 0xFF) * inv255
            val ub = (uPx and 0xFF) * inv255

            val mr = ((mPx shr 16) and 0xFF) * inv255
            val mg = ((mPx shr 8) and 0xFF) * inv255
            val mb = (mPx and 0xFF) * inv255

            val or = ((oPx shr 16) and 0xFF) * inv255
            val og = ((oPx shr 8) and 0xFF) * inv255
            val ob = (oPx and 0xFF) * inv255

            val uLuma = 0.299f * ur + 0.587f * ug + 0.114f * ub
            val mLuma = 0.299f * mr + 0.587f * mg + 0.114f * mb
            val oLuma = 0.299f * or + 0.587f * og + 0.114f * ob

            // Well-exposedness weights (peak at 0.5, penalizes near-0 crushed blacks and near-1 blown whites)
            var wu = wellExposedness(ur, ug, ub, invTwoSigmaSq) * (0.35f + saturation(ur, ug, ub))
            val wm = wellExposedness(mr, mg, mb, invTwoSigmaSq) * (0.45f + saturation(mr, mg, mb))
            var wo = wellExposedness(or, og, ob, invTwoSigmaSq) * (0.35f + saturation(or, og, ob))

            // Highlight boost for under-exposed frame when mid frame approaches clipping
            if (mLuma > 0.78f) {
                val highlightBoost = 1f + ((mLuma - 0.78f) / 0.22f) * 3.5f
                wu *= highlightBoost
            }
            // Shadow lift boost for over-exposed frame when mid frame is very dark
            if (mLuma < 0.22f) {
                val shadowBoost = 1f + ((0.22f - mLuma) / 0.22f) * 3.0f
                wo *= shadowBoost
            }

            // Anti-ghosting consistency gate:
            // Normally uLuma <= mLuma + small margin, and oLuma >= mLuma - small margin.
            // If an object moved, luminance order breaks dramatically -> suppress ghost contribution.
            val uViolation = (uLuma - mLuma - 0.12f).coerceAtLeast(0f)
            if (uViolation > 0f) {
                wu *= exp(-uViolation * uViolation * 28f)
            }
            val oViolation = (mLuma - oLuma - 0.12f).coerceAtLeast(0f)
            if (oViolation > 0f) {
                wo *= exp(-oViolation * oViolation * 28f)
            }
            // Also guard against huge unexpected bright jump in over frame when mid isn't dark
            if (mLuma > 0.25f && (oLuma - mLuma) > 0.55f) {
                val excess = (oLuma - mLuma - 0.55f)
                wo *= exp(-excess * excess * 18f)
            }

            val sumW = wu + wm + wo + 1e-6f
            var r = (ur * wu + mr * wm + or * wo) / sumW
            var g = (ug * wu + mg * wm + og * wo) / sumW
            var b = (ub * wu + mb * wm + ob * wo) / sumW

            // Subtle filmic S-curve for rich contrast & natural highlight roll-off
            r = filmicCurve(r)
            g = filmicCurve(g)
            b = filmicCurve(b)

            // Gentle vibrance boost (lifts muted mid-saturation colors without clipping skin/reds)
            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val sat = maxC - minC
            val vibrance = 1f + 0.14f * (1f - sat)
            r = (luma + (r - luma) * vibrance).coerceIn(0f, 1f)
            g = (luma + (g - luma) * vibrance).coerceIn(0f, 1f)
            b = (luma + (b - luma) * vibrance).coerceIn(0f, 1f)

            rBuf[i] = r
            gBuf[i] = g
            bBuf[i] = b
            lumaBuf[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }

        // Fast luminance micro-contrast sharpening (3x3 unsharp mask with noise gate)
        val sharpAmount = 0.28f
        val noiseThreshold = 0.015f
        for (y in 0 until height) {
            val row = y * width
            val prevRow = max(0, y - 1) * width
            val nextRow = min(height - 1, y + 1) * width
            for (x in 0 until width) {
                val idx = row + x
                val left = max(0, x - 1)
                val right = min(width - 1, x + 1)

                val centerL = lumaBuf[idx]
                val blurL = (
                    lumaBuf[prevRow + x] +
                        lumaBuf[nextRow + x] +
                        lumaBuf[row + left] +
                        lumaBuf[row + right]
                    ) * 0.25f

                val detail = centerL - blurL
                val delta = if (abs(detail) > noiseThreshold) {
                    (detail * sharpAmount).coerceIn(-0.08f, 0.08f)
                } else {
                    0f
                }

                val rr = ((rBuf[idx] + delta).coerceIn(0f, 1f) * 255f).roundToInt()
                val gg = ((gBuf[idx] + delta).coerceIn(0f, 1f) * 255f).roundToInt()
                val bb = ((bBuf[idx] + delta).coerceIn(0f, 1f) * 255f).roundToInt()
                out[idx] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
    }

    private fun wellExposedness(r: Float, g: Float, b: Float, invTwoSigmaSq: Float): Float {
        val dr = r - 0.5f
        val dg = g - 0.5f
        val db = b - 0.5f
        val sumSq = dr * dr + dg * dg + db * db
        return exp(-sumSq * invTwoSigmaSq)
    }

    private fun saturation(r: Float, g: Float, b: Float): Float {
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        return maxC - minC
    }

    /**
     * Gentle S-curve that preserves shadow detail, adds crisp midtone pop,
     * and smoothly rolls off bright highlights.
     */
    private fun filmicCurve(x: Float): Float {
        val clamped = x.coerceIn(0f, 1f)
        val smooth = clamped * clamped * (3f - 2f * clamped)
        return (clamped * 0.80f + smooth * 0.20f).coerceIn(0f, 1f)
    }

    private fun computeSampleSize(width: Int, height: Int, maxLongEdge: Int): Int {
        var sample = 1
        var longEdge = max(width, height)
        while (longEdge > maxLongEdge) {
            sample *= 2
            longEdge /= 2
        }
        return sample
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
