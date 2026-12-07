package com.notecam.pro.processing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class HdrAndNightProcessorTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun luma(px: Int): Double {
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        return 0.299 * r + 0.587 * g + 0.114 * b
    }

    @Test
    fun hdrFusion_recoversBlownHighlightsFromUnderExposedBracket() {
        val w = 8
        val h = 8
        val n = w * h
        // Sky is blown out white (255) in mid & over, but rich blue (90, 145, 220) in under-exposed frame
        val under = IntArray(n) { rgb(90, 145, 220) }
        val mid = IntArray(n) { rgb(252, 252, 255) }
        val over = IntArray(n) { rgb(255, 255, 255) }
        val out = IntArray(n)

        HdrFusionProcessor.fuseStripPixels(under, mid, over, w, h, out)

        val center = out[(h / 2) * w + (w / 2)]
        val r = (center shr 16) and 0xFF
        val b = center and 0xFF
        assertTrue("Expected recovered highlight not clipped white (r=$r)", r < 210)
        assertTrue("Expected sky blue preserved over red (b=$b, r=$r)", b > r + 40)
    }

    @Test
    fun hdrFusion_recoversCrushedShadowsFromOverExposedBracket() {
        val w = 8
        val h = 8
        val n = w * h
        // Deep shadow is near black (8) in under & mid, visible warm detail (115, 100, 85) in over-exposed frame
        val under = IntArray(n) { rgb(2, 2, 2) }
        val mid = IntArray(n) { rgb(10, 10, 10) }
        val over = IntArray(n) { rgb(115, 100, 85) }
        val out = IntArray(n)

        HdrFusionProcessor.fuseStripPixels(under, mid, over, w, h, out)

        val centerLuma = luma(out[(h / 2) * w + (w / 2)])
        assertTrue("Expected shadow lifted well above crushed mid frame (luma=$centerLuma)", centerLuma > 55.0)
    }

    @Test
    fun hdrFusion_suppressesMovingGhostOutlier() {
        val w = 8
        val h = 8
        val n = w * h
        // Scene midtone is neutral gray (120), but in the over-exposed frame a dark moving object (15) appeared
        val under = IntArray(n) { rgb(65, 65, 65) }
        val mid = IntArray(n) { rgb(125, 125, 125) }
        val over = IntArray(n) { rgb(15, 15, 15) } // Violates over >= mid -> ghost!
        val out = IntArray(n)

        HdrFusionProcessor.fuseStripPixels(under, mid, over, w, h, out)

        val centerLuma = luma(out[(h / 2) * w + (w / 2)])
        assertTrue("Expected ghost dark outlier suppressed (luma=$centerLuma)", centerLuma > 85.0)
    }

    @Test
    fun nightStack_reducesSensorNoiseAcross4FramesAndRejectsMotionGhost() {
        val w = 16
        val h = 16
        val n = w * h
        // True dark surface is (40, 40, 40); add zero-mean noise +/- 16 across 4 frames
        val f0 = IntArray(n) { i -> val d = if (i % 2 == 0) 14 else -14; rgb(40 + d, 40 + d, 40 + d) }
        val f1 = IntArray(n) { i -> val d = if (i % 2 == 0) -14 else 14; rgb(40 + d, 40 + d, 40 + d) }
        val f2 = IntArray(n) { i -> val d = if (i % 2 == 0) 10 else -10; rgb(40 + d, 40 + d, 40 + d) }
        val f3 = IntArray(n) { i -> val d = if (i % 2 == 0) -10 else 10; rgb(40 + d, 40 + d, 40 + d) }
        // Inject bright moving car headlight ghost in frame 3 at pixel 0
        f3[0] = rgb(250, 250, 250)

        val out = IntArray(n)
        NightStackProcessor.stackStripPixels(arrayOf(f0, f1, f2, f3), w, h, out, shadowLiftStrength = 0f)

        // Neighboring pixels (1 and 2) had +/-14 noise in f0; after stacking they should converge tightly near 40
        val p1 = out[1] and 0xFF
        val p2 = out[2] and 0xFF
        assertTrue("Expected denoised difference < 6, got |p1-p2|=${abs(p1 - p2)}", abs(p1 - p2) < 6)
        assertTrue("Expected converged value near 40, got p1=$p1", abs(p1 - 40) <= 5)

        // Moving outlier at pixel 0 should NOT pull the pixel up to 90+ (simple mean would be ~95)
        val ghostPx = out[0] and 0xFF
        assertTrue("Expected motion outlier rejected, got $ghostPx", ghostPx < 65)
    }
}
