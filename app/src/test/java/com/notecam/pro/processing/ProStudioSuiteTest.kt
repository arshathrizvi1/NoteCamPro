package com.notecam.pro.processing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ProStudioSuiteTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun red(px: Int): Int = (px shr 16) and 0xFF
    private fun green(px: Int): Int = (px shr 8) and 0xFF
    private fun blue(px: Int): Int = px and 0xFF

    @Test
    fun cubeLutParser_identityAndChannelSwapAndPack2d() {
        val identityCube = """
            # Comment header
            TITLE "Unit Identity"
            DOMAIN_MIN 0.0 0.0 0.0
            DOMAIN_MAX 1.0 1.0 1.0
            LUT_3D_SIZE 2
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()

        val idLut = CubeLutEngine.parseCubeText(identityCube, id = "test_id", fallbackTitle = "Fallback")
        assertNotNull(idLut)
        idLut!!
        assertEquals("Unit Identity", idLut.title)
        assertEquals(2, idLut.size)

        val out = FloatArray(3)
        idLut.lookupRgb(0.25f, 0.60f, 0.85f, out)
        assertEquals(0.25f, out[0], 0.005f)
        assertEquals(0.60f, out[1], 0.005f)
        assertEquals(0.85f, out[2], 0.005f)

        val packed = idLut.packTo2dRgbBytes()
        // Dimensions: (size * size) x size x 3 = 4 * 2 * 3 = 24 bytes
        assertEquals(24, packed.size)
        // Corner (r=1, g=0, b=0) -> dstX = 0*2 + 1 = 1, y = 0 -> index 3 -> (255, 0, 0)
        assertEquals(255, packed[3].toInt() and 0xFF)
        assertEquals(0, packed[4].toInt() and 0xFF)
        assertEquals(0, packed[5].toInt() and 0xFF)

        // Red <-> Blue swap 2x2x2 LUT
        val swapCube = """
            TITLE "Swap RB"
            LUT_3D_SIZE 2
            0.0 0.0 0.0
            0.0 0.0 1.0
            0.0 1.0 0.0
            0.0 1.0 1.0
            1.0 0.0 0.0
            1.0 0.0 1.0
            1.0 1.0 0.0
            1.0 1.0 1.0
        """.trimIndent()
        val swapLut = CubeLutEngine.parseCubeText(swapCube, id = "test_swap", fallbackTitle = "Swap")
        assertNotNull(swapLut)
        swapLut!!.lookupRgb(0.80f, 0.30f, 0.10f, out)
        assertEquals(0.10f, out[0], 0.005f)
        assertEquals(0.30f, out[1], 0.005f)
        assertEquals(0.80f, out[2], 0.005f)
    }

    @Test
    fun cubeLutEngine_builtinLutsAndOversizedDownsample() {
        val builtins = CubeLutEngine.getBuiltinLuts()
        assertEquals(4, builtins.size)
        val ids = builtins.map { it.id }.toSet()
        assertTrue(ids.contains(CubeLutEngine.LUT_KODAK_2383))
        assertTrue(ids.contains(CubeLutEngine.LUT_FUJI_ETERNA))
        assertTrue(ids.contains(CubeLutEngine.LUT_BLOCKBUSTER))
        assertTrue(ids.contains(CubeLutEngine.LUT_NORDIC_MOOD))

        val out = FloatArray(3)
        for (lut in builtins) {
            assertEquals(17, lut.size)
            assertEquals(17 * 17 * 17 * 3, lut.data.size)
            lut.lookupRgb(0.5f, 0.5f, 0.5f, out)
            assertTrue(out[0] in 0f..1f && out[1] in 0f..1f && out[2] in 0f..1f)
        }

        // Oversized 35^3 cube should auto-downsample to 33^3 for GLES 2.0 2D texture safety
        val sb = StringBuilder("LUT_3D_SIZE 35\n")
        val n = 35
        val denom = (n - 1).toFloat()
        for (b in 0 until n) {
            for (g in 0 until n) {
                for (r in 0 until n) {
                    sb.append(r / denom).append(' ').append(g / denom).append(' ').append(b / denom).append('\n')
                }
            }
        }
        val resampled = CubeLutEngine.parseCubeText(sb.toString(), id = "big_cube", fallbackTitle = "Big")
        assertNotNull(resampled)
        assertEquals(33, resampled!!.size)
        resampled.lookupRgb(0.4f, 0.7f, 0.2f, out)
        assertEquals(0.4f, out[0], 0.01f)
        assertEquals(0.7f, out[1], 0.01f)
        assertEquals(0.2f, out[2], 0.01f)
    }

    @Test
    fun kelvinWhiteBalance_andProColorGradeState() {
        assertTrue(ProColorGrade.NEUTRAL.isNeutral)
        assertFalse(ProColorGrade(exposure = 0.25f).isNeutral)
        assertFalse(ProColorGrade(kelvinWb = 6500).isNeutral)

        val (r55, g55, b55) = KelvinWhiteBalance.kelvinToSceneGains(5500)
        assertEquals(1.0f, r55, 0.02f)
        assertEquals(1.0f, g55, 0.001f)
        assertEquals(1.0f, b55, 0.02f)

        // Low Kelvin (2800K tungsten) cools scene -> Blue gain > Red gain
        val (r28, g28, b28) = KelvinWhiteBalance.kelvinToSceneGains(2800)
        assertEquals(1.0f, g28, 0.001f)
        assertTrue("Expected 2800K to cool (b=$b28 > r=$r28)", b28 > r28)

        // High Kelvin (8000K shade) warms scene -> Red gain > Blue gain
        val (r80, g80, b80) = KelvinWhiteBalance.kelvinToSceneGains(8000)
        assertEquals(1.0f, g80, 0.001f)
        assertTrue("Expected 8000K to warm (r=$r80 > b=$b80)", r80 > b80)
    }

    @Test
    fun longExposureAccumulator_silkyWaterAveragesAndLightTrailsPreservesStreaks() {
        val w = 16
        val h = 16
        val silky = LongExposureAccumulator(LongExpStyle.SILKY_WATER)
        silky.addPixelFrame(IntArray(w * h) { argb(40, 60, 80) }, w, h)
        silky.addPixelFrame(IntArray(w * h) { argb(200, 140, 100) }, w, h)
        assertEquals(2, silky.frameCount)
        val silkyOut = silky.buildOutputPixels()
        assertNotNull(silkyOut)
        assertEquals(120, red(silkyOut!![0]))
        assertEquals(100, green(silkyOut[0]))
        assertEquals(90, blue(silkyOut[0]))

        val trails = LongExposureAccumulator(LongExpStyle.LIGHT_TRAILS)
        val darkBg = argb(15, 15, 20)
        val headlight = argb(255, 180, 40)

        val frame1 = IntArray(w * h) { darkBg }.apply { this[2 * w + 3] = headlight }
        val frame2 = IntArray(w * h) { darkBg }.apply { this[2 * w + 7] = headlight }
        val frame3 = IntArray(w * h) { darkBg }.apply { this[2 * w + 11] = headlight }
        trails.addPixelFrame(frame1, w, h)
        trails.addPixelFrame(frame2, w, h)
        trails.addPixelFrame(frame3, w, h)
        assertEquals(3, trails.frameCount)

        val trailsOut = trails.buildOutputPixels()!!
        // All 3 streak positions must retain bright glowing trail color
        assertTrue(red(trailsOut[2 * w + 3]) >= 140)
        assertTrue(red(trailsOut[2 * w + 7]) >= 180)
        assertEquals(255, red(trailsOut[2 * w + 11]))
        assertEquals(180, green(trailsOut[2 * w + 11]))
        // Background stays dark
        assertTrue(red(trailsOut[10 * w + 10]) <= 20)
    }

    @Test
    fun portraitBokeh_apertureMonotonicAndPreservesCenterWhileBlurringCorners() {
        val s14 = PortraitBokehProcessor.apertureToBlurStrength(1.4f)
        val s28 = PortraitBokehProcessor.apertureToBlurStrength(2.8f)
        val s80 = PortraitBokehProcessor.apertureToBlurStrength(8.0f)
        assertTrue("f/1.4 ($s14) must blur more than f/2.8 ($s28)", s14 > s28)
        assertTrue("f/2.8 ($s28) must blur more than f/8.0 ($s80)", s28 > s80)

        val w = 64
        val h = 64
        // High-contrast 2px checkerboard across entire frame
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val bright = ((x / 2) + (y / 2)) % 2 == 0
            if (bright) argb(230, 230, 230) else argb(30, 30, 30)
        }

        fun regionEdgeContrast(buf: IntArray, x0: Int, y0: Int, size: Int): Double {
            var sum = 0.0
            var count = 0
            for (y in y0 until y0 + size - 1) {
                for (x in x0 until x0 + size - 1) {
                    val c = red(buf[y * w + x])
                    val r = red(buf[y * w + (x + 1)])
                    val d = red(buf[(y + 1) * w + x])
                    sum += abs(c - r) + abs(c - d)
                    count++
                }
            }
            return sum / count
        }

        val centerBefore = regionEdgeContrast(pixels, 26, 22, 12)
        val cornerBefore = regionEdgeContrast(pixels, 2, 2, 12)

        PortraitBokehProcessor.applyPureKotlinPortraitBokehPixels(
            pixels = pixels,
            width = w,
            height = h,
            blurStrength = s14,
            focusNormX = 0.5f,
            focusNormY = 0.44f
        )

        val centerAfter = regionEdgeContrast(pixels, 26, 22, 12)
        val cornerAfter = regionEdgeContrast(pixels, 2, 2, 12)

        // Subject center stays crisp (>= 95% contrast preserved)
        assertTrue(
            "Expected sharp center subject ($centerAfter vs before $centerBefore)",
            centerAfter >= centerBefore * 0.95
        )
        // Outer corner background is heavily blurred (<= 35% of original high-frequency contrast)
        assertTrue(
            "Expected blurred corner bokeh ($cornerAfter vs before $cornerBefore)",
            cornerAfter <= cornerBefore * 0.35
        )
    }

    @Test
    fun watermarkRenderer_formatsExifSpecsLineCleanly() {
        val full = PhotoExifInfo(
            iso = 100,
            exposureTimeNs = 4_000_000L, // 1/250s
            aperture = 1.8f,
            focalLengthMm = 5.45f,
            modeTag = "PRO"
        )
        val line = WatermarkRenderer.formatExifSpecsLine(full)
        assertTrue(line.contains("24mm"))
        assertTrue(line.contains("f/1.8"))
        assertTrue(line.contains("1/250s"))
        assertTrue(line.contains("ISO 100"))

        val empty = WatermarkRenderer.formatExifSpecsLine(PhotoExifInfo())
        assertEquals("PHOTONIC PRO", empty)
    }

    @Test
    fun aiPhotoEngine_appliesProColorGradeKelvinAndCubeLut() {
        val w = 24
        val h = 24
        // Neutral mid-gray image -> +0.5 EV exposure + 7500K warm WB must brighten and warm R > B
        val grayPixels = IntArray(w * h) { argb(110, 110, 110) }
        AiPhotoEngine.enhancePixelsInPlace(
            pixels = grayPixels,
            width = w,
            height = h,
            enableAi = false,
            aiStrength = AiEnhanceStrength.BALANCED,
            filter = PhotoStyleFilter.ORIGINAL,
            filterIntensity = 0f,
            sharpnessProfile = SharpnessProfile.NATURAL_SOFT,
            smoothnessLevel = SmoothnessLevel.OFF,
            proColorGrade = ProColorGrade(exposure = 0.5f, kelvinWb = 7500)
        )
        val mid = grayPixels[(h / 2) * w + (w / 2)]
        assertTrue("Expected +0.5EV exposure lift (g=${green(mid)} > 125)", green(mid) > 125)
        assertTrue("Expected 7500K warm tint (r=${red(mid)} > b=${blue(mid)})", red(mid) > blue(mid) + 12)

        // Custom Red <-> Blue swap 3D LUT applied at 100% intensity turns warm red image into cool blue
        val swapCube = """
            LUT_3D_SIZE 2
            0.0 0.0 0.0
            0.0 0.0 1.0
            0.0 1.0 0.0
            0.0 1.0 1.0
            1.0 0.0 0.0
            1.0 0.0 1.0
            1.0 1.0 0.0
            1.0 1.0 1.0
        """.trimIndent()
        val swapLut = CubeLutEngine.parseCubeText(swapCube, id = "swap", fallbackTitle = "Swap")!!
        val redPixels = IntArray(w * h) { argb(210, 70, 40) }
        AiPhotoEngine.enhancePixelsInPlace(
            pixels = redPixels,
            width = w,
            height = h,
            enableAi = false,
            aiStrength = AiEnhanceStrength.BALANCED,
            filter = PhotoStyleFilter.ORIGINAL,
            filterIntensity = 0f,
            sharpnessProfile = SharpnessProfile.NATURAL_SOFT,
            smoothnessLevel = SmoothnessLevel.OFF,
            cubeLut = swapLut,
            lutIntensity = 1.0f
        )
        val swappedMid = redPixels[(h / 2) * w + (w / 2)]
        assertTrue(
            "Expected LUT to swap R->B (b=${blue(swappedMid)} > 180, r=${red(swappedMid)} < 70)",
            blue(swappedMid) > 180 && red(swappedMid) < 70
        )
    }
}
