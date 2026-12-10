package com.notecam.pro.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolutionSelectorTest {

    private val redmiNote14PhotoSizes = listOf(
        Dims(4000, 3000), // 12MP 9-in-1 binned 4:3
        Dims(4000, 2250), // 9MP 16:9
        Dims(3264, 2448),
        Dims(1920, 1080),
        Dims(1440, 1080)
    )

    private val redmiNote14HiResSizes = listOf(
        Dims(12000, 9000) // 108MP full sensor
    )

    @Test
    fun photoSelection_defaultsToFast12MpBinnedWhenHiResOff() {
        val chosen = ResolutionSelector.choosePhotoSize(
            standardSizes = redmiNote14PhotoSizes,
            hiResSizes = redmiNote14HiResSizes,
            targetAspect = AspectRatioOption.RATIO_4_3,
            preferHiRes = false
        )
        assertEquals(Dims(4000, 3000), chosen)
    }

    @Test
    fun photoSelection_picks108MpWhenHiResEnabled() {
        val chosen = ResolutionSelector.choosePhotoSize(
            standardSizes = redmiNote14PhotoSizes,
            hiResSizes = redmiNote14HiResSizes,
            targetAspect = AspectRatioOption.RATIO_4_3,
            preferHiRes = true
        )
        assertEquals(Dims(12000, 9000), chosen)
    }

    @Test
    fun photoSelection_picks16by9Correctly() {
        val chosen = ResolutionSelector.choosePhotoSize(
            standardSizes = redmiNote14PhotoSizes,
            hiResSizes = redmiNote14HiResSizes,
            targetAspect = AspectRatioOption.RATIO_16_9,
            preferHiRes = false
        )
        assertEquals(Dims(4000, 2250), chosen)
    }

    @Test
    fun previewSelection_capsAt1080pToPreventMediaTekLag() {
        val previewSizes = listOf(
            Dims(3840, 2160),
            Dims(2560, 1920),
            Dims(1920, 1080),
            Dims(1440, 1080),
            Dims(1280, 720)
        )
        val preview43 = ResolutionSelector.choosePreviewSize(previewSizes, Dims(4000, 3000))
        assertEquals(Dims(1440, 1080), preview43)

        val preview169 = ResolutionSelector.choosePreviewSize(previewSizes, Dims(3840, 2160))
        assertEquals(Dims(1920, 1080), preview169)

        val preview720 = ResolutionSelector.choosePreviewSize(previewSizes, Dims(1280, 720))
        assertEquals(Dims(1280, 720), preview720)
    }

    @Test
    fun videoSelection_fallsBackGracefullyOn1080pCappedChipset() {
        val helioG99VideoSizes = listOf(
            Dims(1920, 1080),
            Dims(1280, 720),
            Dims(854, 480)
        )
        val (resolved, exactMatch) = ResolutionSelector.chooseVideoSize(
            helioG99VideoSizes,
            VideoResolutionOption.UHD_4K
        )
        assertEquals(Dims(1920, 1080), resolved)
        assertFalse(exactMatch)
    }

    @Test
    fun videoSelection_unlocksTrue4kWhenHalExposesIt() {
        val proVideoSizes = listOf(
            Dims(3840, 2160),
            Dims(2560, 1440),
            Dims(1920, 1080),
            Dims(1280, 720)
        )
        val (resolved, exactMatch) = ResolutionSelector.chooseVideoSize(
            proVideoSizes,
            VideoResolutionOption.UHD_4K
        )
        assertEquals(Dims(3840, 2160), resolved)
        assertTrue(exactMatch)
    }

    @Test
    fun fpsSelection_prefersFixed60WhenAvailableAndFallsBackToFixed30() {
        val g99Ranges = listOf(Pair(15, 30), Pair(30, 30), Pair(30, 60), Pair(60, 60))
        assertEquals(Pair(60, 60), ResolutionSelector.chooseVideoFpsRange(g99Ranges, 60))

        val d7025Ranges = listOf(Pair(15, 30), Pair(30, 30))
        assertEquals(Pair(30, 30), ResolutionSelector.chooseVideoFpsRange(d7025Ranges, 60))
    }

    @Test
    fun jpegOrientation_handlesBackAndFrontPortraitLandscape() {
        // Standard back sensor orientation = 90
        assertEquals(90, ResolutionSelector.computeJpegOrientation(90, 0, isFrontFacing = false))
        assertEquals(180, ResolutionSelector.computeJpegOrientation(90, 90, isFrontFacing = false))
        // Standard front sensor orientation = 270
        assertEquals(270, ResolutionSelector.computeJpegOrientation(270, 0, isFrontFacing = true))
        assertEquals(180, ResolutionSelector.computeJpegOrientation(270, 90, isFrontFacing = true))
    }

    @Test
    fun photoSelectionWithMode_unlocks108MpUltraHiResWithMaxResPixelModeWhenHalExposesIt() {
        val standardHiRes50Mp = listOf(Dims(8160, 6144)) // 50MP standard HAL map
        val ultraHiRes108Mp = listOf(Dims(12000, 9000))  // 108MP API 31+ MAX_RESOLUTION map

        val hiResSelection = ResolutionSelector.choosePhotoSizeWithMode(
            standardSizes = redmiNote14PhotoSizes,
            hiResSizes = standardHiRes50Mp,
            ultraHiResSizes = ultraHiRes108Mp,
            targetAspect = AspectRatioOption.RATIO_4_3,
            preferHiRes = true
        )
        assertEquals(Dims(12000, 9000), hiResSelection.size)
        assertTrue(hiResSelection.requiresMaxResPixelMode)

        val fastSelection = ResolutionSelector.choosePhotoSizeWithMode(
            standardSizes = redmiNote14PhotoSizes,
            hiResSizes = standardHiRes50Mp,
            ultraHiResSizes = ultraHiRes108Mp,
            targetAspect = AspectRatioOption.RATIO_4_3,
            preferHiRes = false
        )
        assertEquals(Dims(4000, 3000), fastSelection.size)
        assertFalse(fastSelection.requiresMaxResPixelMode)
    }

    @Test
    fun photoSelectionWithMode_fallsBackTo50MpStandardHiResWhenUltraHiResEmpty() {
        val standardHiRes50Mp = listOf(Dims(8160, 6144))
        val selection = ResolutionSelector.choosePhotoSizeWithMode(
            standardSizes = redmiNote14PhotoSizes,
            hiResSizes = standardHiRes50Mp,
            ultraHiResSizes = emptyList(),
            targetAspect = AspectRatioOption.RATIO_4_3,
            preferHiRes = true
        )
        assertEquals(Dims(8160, 6144), selection.size)
        assertFalse(selection.requiresMaxResPixelMode)
    }
}
