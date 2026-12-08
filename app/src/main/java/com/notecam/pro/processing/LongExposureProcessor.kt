package com.notecam.pro.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

enum class LongExpStyle(val label: String, val shortBadge: String) {
    SILKY_WATER("Silky Water", "SILKY"),
    LIGHT_TRAILS("Light Trails", "TRAILS")
}

enum class LongExpDuration(val label: String, val seconds: Int) {
    SEC_2("2s", 2),
    SEC_4("4s", 4),
    SEC_8("8s", 8),
    SEC_15("15s", 15)
}

/**
 * Memory-Bounded Streaming Computational Long-Exposure Accumulator (v6.0):
 * Accumulates incoming camera frames into a single running RGB buffer (O(1) RAM regardless
 * of whether 6 frames or 60 frames are captured!):
 * - SILKY_WATER: Temporal mean averaging creates velvety waterfalls, drifting clouds & smooth crowds.
 * - LIGHT_TRAILS: Maximum-luminance lighten blending paints glowing car headlights, neon streaks & stars.
 */
class LongExposureAccumulator(private val style: LongExpStyle) {

    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var frameCount: Int = 0
        private set

    // Running accumulation buffers (int32 sum for SILKY_WATER, int32 ARGB for LIGHT_TRAILS)
    private var sumR: IntArray? = null
    private var sumG: IntArray? = null
    private var sumB: IntArray? = null
    private var maxPixels: IntArray? = null

    fun addPixelFrame(pixels: IntArray, w: Int, h: Int) {
        if (w <= 0 || h <= 0 || pixels.size < w * h) return
        if (frameCount == 0) {
            width = w
            height = h
            val count = w * h
            when (style) {
                LongExpStyle.SILKY_WATER -> {
                    val sr = IntArray(count)
                    val sg = IntArray(count)
                    val sb = IntArray(count)
                    for (i in 0 until count) {
                        val px = pixels[i]
                        sr[i] = (px shr 16) and 0xFF
                        sg[i] = (px shr 8) and 0xFF
                        sb[i] = px and 0xFF
                    }
                    sumR = sr; sumG = sg; sumB = sb
                }
                LongExpStyle.LIGHT_TRAILS -> {
                    maxPixels = pixels.copyOf(count)
                }
            }
            frameCount = 1
            return
        }

        if (w != width || h != height) return
        val count = w * h
        when (style) {
            LongExpStyle.SILKY_WATER -> {
                val sr = sumR ?: return
                val sg = sumG ?: return
                val sb = sumB ?: return
                for (i in 0 until count) {
                    val px = pixels[i]
                    sr[i] += (px shr 16) and 0xFF
                    sg[i] += (px shr 8) and 0xFF
                    sb[i] += px and 0xFF
                }
            }
            LongExpStyle.LIGHT_TRAILS -> {
                val mp = maxPixels ?: return
                for (i in 0 until count) {
                    val cur = mp[i]
                    val cr = (cur shr 16) and 0xFF
                    val cg = (cur shr 8) and 0xFF
                    val cb = cur and 0xFF
                    val curL = cr * 77 + cg * 150 + cb * 29

                    val inc = pixels[i]
                    val nr = (inc shr 16) and 0xFF
                    val ng = (inc shr 8) and 0xFF
                    val nb = inc and 0xFF
                    val newL = nr * 77 + ng * 150 + nb * 29

                    if (newL > curL) {
                        // Smooth lighten-max preserves vibrant colored neon/taillight streaks without color shift
                        mp[i] = (0xFF shl 24) or (max(cr, nr) shl 16) or (max(cg, ng) shl 8) or max(cb, nb)
                    } else if (frameCount <= 4) {
                        // Gentle shadow denoise during first 4 frames so night sky stays velvety black
                        val blendR = (cr * 3 + nr) shr 2
                        val blendG = (cg * 3 + ng) shr 2
                        val blendB = (cb * 3 + nb) shr 2
                        mp[i] = (0xFF shl 24) or (blendR shl 16) or (blendG shl 8) or blendB
                    }
                }
            }
        }
        frameCount++
    }

    fun addJpegFrame(jpegBytes: ByteArray): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return false

        // Keep Long Exposure working resolution crisp (~2048px long edge) for rapid 5fps accumulation & zero OOM
        var sample = 1
        var longEdge = max(rawW, rawH)
        while (longEdge > 2300) {
            sample *= 2
            longEdge /= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return false
        try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            addPixelFrame(pixels, w, h)
            return true
        } finally {
            bmp.recycle()
        }
    }

    fun buildOutputPixels(): IntArray? {
        if (frameCount <= 0 || width <= 0 || height <= 0) return null
        val count = width * height
        return when (style) {
            LongExpStyle.SILKY_WATER -> {
                val sr = sumR ?: return null
                val sg = sumG ?: return null
                val sb = sumB ?: return null
                val inv = 1f / frameCount.toFloat()
                IntArray(count) { i ->
                    val r = (sr[i] * inv).roundToInt().coerceIn(0, 255)
                    val g = (sg[i] * inv).roundToInt().coerceIn(0, 255)
                    val b = (sb[i] * inv).roundToInt().coerceIn(0, 255)
                    (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            LongExpStyle.LIGHT_TRAILS -> maxPixels?.copyOf()
        }
    }

    fun buildOutputJpeg(jpegQuality: Int = 98): ByteArray? {
        val outPixels = buildOutputPixels() ?: return null
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bmp.setPixels(outPixels, 0, width, 0, 0, width, height)
            val baos = ByteArrayOutputStream(outPixels.size / 4)
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(85, 100), baos)
            baos.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    fun reset() {
        width = 0
        height = 0
        frameCount = 0
        sumR = null
        sumG = null
        sumB = null
        maxPixels = null
    }
}
