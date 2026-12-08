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
            filterIntensity = 0.90f,
            sharpnessProfile = SharpnessProfile.NATURAL_SOFT
        )

        val newSkyChroma = chroma(pixels[4 * w + 16])
        val newSkinChroma = chroma(pixels[24 * w + 16])

        assertTrue("Expected iPhone Vivid to noticeably boost sky vibrancy ($origSkyChroma -> $newSkyChroma)", newSkyChroma > origSkyChroma + 10)
        val skyRatio = newSkyChroma.toDouble() / origSkyChroma.toDouble()
        val skinRatio = newSkinChroma.toDouble() / origSkinChroma.toDouble()
        assertTrue("Expected strong skin protection ratio ($skinRatio) < sky vibrancy ratio ($skyRatio)", skinRatio < skyRatio)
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
            filter = PhotoStyleFilter.IPHONE_NATURAL,
            filterIntensity = 0.80f,
            sharpnessProfile = SharpnessProfile.NATURAL_SOFT
        )

        assertEquals(AiSceneType.BACKLIT, analysis.scene)
        val liftedShadow = luma(pixels[26 * w + 16])
        val recoveredHigh = luma(pixels[4 * w + 16])
        assertTrue("Expected dark shadow lifted > 36, got $liftedShadow", liftedShadow > 36.0)
        assertTrue("Expected bright highlight kept creamy below hard clip (255), got $recoveredHigh", recoveredHigh < 248.0)
    }

    @Test
    fun antiHaloGuard_preventsBorderRingingOnHighContrastStepEdge() {
        val w = 48
        val h = 32
        // High-contrast dark-to-bright object border (like dark hair or roofline against bright sky)
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            if (x < w / 2) rgb(28, 28, 28) else rgb(225, 225, 225)
        }

        AiPhotoEngine.enhancePixelsInPlace(
            pixels = pixels,
            width = w,
            height = h,
            enableAi = true,
            aiStrength = AiEnhanceStrength.ULTRA,
            filter = PhotoStyleFilter.IPHONE_VIVID,
            filterIntensity = 1.0f,
            sharpnessProfile = SharpnessProfile.NATURAL_SOFT
        )

        val midY = h / 2
        val darkInterior = luma(pixels[midY * w + 6])
        val darkAtBorder = luma(pixels[midY * w + (w / 2 - 1)])
        val brightAtBorder = luma(pixels[midY * w + (w / 2)])
        val brightInterior = luma(pixels[midY * w + (w - 6)])

        // Zero white halo overshoot on bright side of border AND zero dark trench on dark side!
        assertTrue(
            "Bright border ($brightAtBorder) must NOT overshoot interior ($brightInterior) with white halo",
            brightAtBorder <= brightInterior + 3.0
        )
        assertTrue(
            "Dark border ($darkAtBorder) must NOT dip into black ringing trench below interior ($darkInterior)",
            darkAtBorder >= darkInterior - 3.0
        )
    }

    @Test
    fun activeHaloSuppression_dampsPreExistingIspBorderRinging() {
        val w = 24
        val h = 24
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            when {
                x < 12 -> rgb(30, 30, 30)
                x == 12 -> rgb(245, 245, 245) // Simulated harsh MediaTek ISP white border halo spike!
                else -> rgb(195, 195, 195)
            }
        }
        val origSpikeExcess = luma(pixels[12 * w + 12]) - luma(pixels[12 * w + 16])

        AiPhotoEngine.enhancePixelsInPlace(
            pixels = pixels,
            width = w,
            height = h,
            enableAi = false,
            aiStrength = AiEnhanceStrength.NATURAL,
            filter = PhotoStyleFilter.ORIGINAL,
            filterIntensity = 0f,
            sharpnessProfile = SharpnessProfile.NATURAL_SOFT
        )

        val dampedSpikeExcess = luma(pixels[12 * w + 12]) - luma(pixels[12 * w + 16])
        assertTrue(
            "Expected Natural Soft anti-halo damping to reduce ISP edge spike ($origSpikeExcess -> $dampedSpikeExcess)",
            dampedSpikeExcess < origSpikeExcess - 8.0
        )
    }

    @Test
    fun guidedIlluminationMap_preservesSharpEdgeWithoutWideBlurHalo() {
        val w = 64
        val h = 32
        val pixels = IntArray(w * h) { i ->
            if ((i % w) < w / 2) rgb(20, 20, 20) else rgb(235, 235, 235)
        }
        val map = AiPhotoEngine.buildGuidedIlluminationMap(pixels, w, h, w, h)
        val darkNearEdge = map[16 * w + (w / 2 - 2)]
        val brightNearEdge = map[16 * w + (w / 2 + 2)]
        assertTrue("Expected guided base dark side near edge to stay dark (< 0.25), got $darkNearEdge", darkNearEdge < 0.25f)
        assertTrue("Expected guided base bright side near edge to stay bright (> 0.75), got $brightNearEdge", brightNearEdge > 0.75f)
    }

    @Test
    fun filmicShoulder_preservesMidtonesAndRollsOffHighlightsSmoothly() {
        assertEquals(0.50f, AiPhotoEngine.applyFilmicShoulder(0.50f, 0.8f), 0.001f)
        assertEquals(0.75f, AiPhotoEngine.applyFilmicShoulder(0.75f, 0.8f), 0.001f)
        val rolled95 = AiPhotoEngine.applyFilmicShoulder(0.95f, 0.8f)
        val rolled100 = AiPhotoEngine.applyFilmicShoulder(1.0f, 0.8f)
        assertTrue("Expected soft highlight roll-off at 0.95 (< 0.95), got $rolled95", rolled95 < 0.95f && rolled95 > 0.82f)
        assertTrue("Expected monotonic shoulder ($rolled95 < $rolled100 < 0.98)", rolled100 > rolled95 && rolled100 < 0.98f)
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
