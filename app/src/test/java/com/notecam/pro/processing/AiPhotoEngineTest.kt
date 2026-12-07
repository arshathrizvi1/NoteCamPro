package com.notecam.pro.processing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AiPhotoEngineTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun chroma(px: Int): Int {
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        return maxOf(r, g, b) - minOf(r, g, b)
    }

    private fun luma(px: Int): Double {
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        return 0.299 * r + 0.587 * g + 0.114 * b
    }

    @Test
    fun iphoneVivid_boostsSkyAndColorVibranceWhileKeepingSkinNatural() {
        val w = 32
        val h = 32
        val pixels = IntArray(w * h)
        // Top half: muted blue sky (120, 150, 190); Bottom half: natural human skin (200, 155, 130)
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] = if (y < h / 2) rgb(120, 150, 190) else rgb(200, 155, 130)
            }
        }
        val origSkyChroma = chroma(pixels[4 * w + 16])
        val origSkinChroma = chroma(pixels[24 * w + 16])

        AiPhotoEngine.enhancePixelsInPlace(
            pixels = pixels,
            width = w,
            height = h,
            enableAi = true,
            aiStrength = AiEnhanceStrength.BALANCED,
            filter = PhotoStyleFilter.IPHONE_VIVID,
            filterIntensity = 0.90f
        )

        val newSkyChroma = chroma(pixels[4 * w + 16])
        val newSkinChroma = chroma(pixels[24 * w + 16])

        assertTrue("Expected iPhone Vivid to noticeably boost sky vibrancy ($origSkyChroma -> $newSkyChroma)", newSkyChroma > origSkyChroma + 18)
        // Skin tone should not be over-saturated proportionally as strongly as sky
        val skyRatio = newSkyChroma.toDouble() / origSkyChroma.toDouble()
        val skinRatio = newSkinChroma.toDouble() / origSkinChroma.toDouble()
        assertTrue("Expected skin protection ratio ($skinRatio) < sky vibrancy ratio ($skyRatio)", skinRatio < skyRatio)
    }

    @Test
    fun aiSmartHdr_liftsBacklitShadowsWithoutBlowingOutSkyHighlights() {
        val w = 32
        val h = 32
        val pixels = IntArray(w * h)
        // Upper half: bright sky (240, 244, 250); Lower half: backlit dark foreground (30, 32, 36)
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] = if (y < h / 2) rgb(240, 244, 250) else rgb(30, 32, 36)
            }
        }

        val analysis = AiPhotoEngine.enhancePixelsInPlace(
            pixels = pixels,
            width = w,
            height = h,
            enableAi = true,
            aiStrength = AiEnhanceStrength.BALANCED,
            filter = PhotoStyleFilter.ORIGINAL,
            filterIntensity = 0f
        )

        assertEquals(AiSceneType.BACKLIT, analysis.scene)
        val liftedShadow = luma(pixels[26 * w + 16])
        val recoveredHigh = luma(pixels[4 * w + 16])
        assertTrue("Expected dark shadow lifted > 36, got $liftedShadow", liftedShadow > 36.0)
        assertTrue("Expected bright highlight kept below hard clip (255), got $recoveredHigh", recoveredHigh < 252.0)
    }

    @Test
    fun aiSuperDetail_increasesEdgeContrastOnTexturedDetail() {
        val w = 24
        val h = 24
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            // Crisp vertical step edge in middle: 100 on left, 145 on right
            if (x < w / 2) rgb(100, 100, 100) else rgb(145, 145, 145)
        }
        val origEdgeDiff = luma(pixels[12 * w + 12]) - luma(pixels[12 * w + 11])

        AiPhotoEngine.enhancePixelsInPlace(
            pixels = pixels,
            width = w,
            height = h,
            enableAi = true,
            aiStrength = AiEnhanceStrength.ULTRA,
            filter = PhotoStyleFilter.ORIGINAL,
            filterIntensity = 0f
        )

        val sharpenedEdgeDiff = luma(pixels[12 * w + 12]) - luma(pixels[12 * w + 11])
        assertTrue(
            "Expected AI super-detail to sharpen edge step ($origEdgeDiff -> $sharpenedEdgeDiff)",
            sharpenedEdgeDiff > origEdgeDiff + 6.0
        )
    }

    @Test
    fun noirFilter_outputsTrueHighContrastMonochrome() {
        val w = 16
        val h = 16
        val pixels = IntArray(w * h) { rgb(180, 90, 60) }

        AiPhotoEngine.enhancePixelsInPlace(
            pixels = pixels,
            width = w,
            height = h,
            enableAi = false,
            aiStrength = AiEnhanceStrength.BALANCED,
            filter = PhotoStyleFilter.NOIR_BW,
            filterIntensity = 1.0f
        )

        val px = pixels[8 * w + 8]
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        assertTrue("Expected monochrome R==G==B, got ($r,$g,$b)", abs(r - g) <= 1 && abs(g - b) <= 1)
    }

    @Test
    fun sceneAnalyzer_detectsLowLightAndLandscapeCorrectly() {
        val darkPixels = IntArray(32 * 32) { rgb(22, 24, 28) }
        assertEquals(AiSceneType.LOW_LIGHT, AiPhotoEngine.analyzeScene(darkPixels, 32, 32).scene)

        val skyPixels = IntArray(32 * 32) { i ->
            val y = i / 32
            if (y < 16) rgb(95, 155, 225) else rgb(75, 120, 65)
        }
        assertEquals(AiSceneType.LANDSCAPE, AiPhotoEngine.analyzeScene(skyPixels, 32, 32).scene)
    }
}
