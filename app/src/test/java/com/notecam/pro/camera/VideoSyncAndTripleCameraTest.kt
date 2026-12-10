package com.notecam.pro.camera

import android.hardware.camera2.CameraMetadata
import android.util.Range
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VideoSyncAndTripleCameraTest {

    @Test
    fun videoTimestampNormalizer_eliminates30HourDeepSleepOffsetAndProducesExact15sDuration() {
        val thirtyHoursNs = 30L * 3600L * 1_000_000_000L
        var monoClock = 2L * 3600L * 1_000_000_000L // Device awake 2h, asleep 30h -> boottime = 32h
        val normalizer = VideoTimestampNormalizer(monoClockNs = { monoClock })

        val frameStepNs = 33_333_333L // 30fps
        var firstPts = 0L
        var lastPts = 0L

        // Simulate 450 frames = 15.0 seconds of video with CLOCK_BOOTTIME camera timestamps (+30h ahead!)
        for (i in 0..450) {
            val rawCameraBoottimeTs = monoClock + thirtyHoursNs
            val pts = normalizer.nextNormalVideoPtsNs(rawCameraBoottimeTs)
            if (i == 0) firstPts = pts
            // Must stay tightly locked to CLOCK_MONOTONIC (never 30 hours ahead!)
            assertTrue("PTS drifted from CLOCK_MONOTONIC by ${abs(pts - monoClock)}ns", abs(pts - monoClock) < 5_000_000L)
            if (i > 0) assertTrue("PTS must strictly increase", pts > lastPts)
            lastPts = pts
            monoClock += frameStepNs
        }

        val durationSec = (lastPts - firstPts) / 1_000_000_000.0
        assertEquals(15.0, durationSec, 0.05)
    }

    @Test
    fun videoTimestampNormalizer_handlesZeroTimestampsAndMidRecordingClockJumpAndPause() {
        var monoClock = 5_000_000_000L
        val normalizer = VideoTimestampNormalizer(monoClockNs = { monoClock })

        // Broken HAL emitting 0L timestamps
        val p0 = normalizer.nextNormalVideoPtsNs(0L)
        assertEquals(5_000_000_000L, p0)

        monoClock += 33_333_333L
        val p1 = normalizer.nextNormalVideoPtsNs(100_000_000_000L)
        assertEquals(monoClock, p1)

        // Sudden +10 hour HAL glitch jump mid-recording -> guardrail re-anchors cleanly!
        monoClock += 33_333_333L
        val glitchTs = 100_000_000_000L + 10L * 3600L * 1_000_000_000L
        val p2 = normalizer.nextNormalVideoPtsNs(glitchTs)
        assertEquals(monoClock, p2)

        // Pause for 4 seconds, then resume -> smoothly re-anchors to live CLOCK_MONOTONIC
        monoClock += 4_000_000_000L
        normalizer.onResumedFromPause()
        val p3 = normalizer.nextNormalVideoPtsNs(glitchTs + 4_000_000_000L)
        assertEquals(monoClock, p3)
        assertTrue(p3 > p2)
    }

    @Test
    fun videoTimestampNormalizer_timeLapseAnchorsAtMonotonicClockNotZero() {
        val baseMono = 9_500_000_000L
        val normalizer = VideoTimestampNormalizer(monoClockNs = { baseMono })

        val f0 = normalizer.nextTimeLapsePtsNs(targetOutputFps = 30)
        val f1 = normalizer.nextTimeLapsePtsNs(targetOutputFps = 30)
        val f30 = (2..30).map { normalizer.nextTimeLapsePtsNs(targetOutputFps = 30) }.last()

        // Must anchor at live CLOCK_MONOTONIC (never 0ns which Android 12-15 GraphicBufferSource rejects!)
        assertEquals(baseMono, f0)
        assertEquals(baseMono + 33_333_333L, f1)
        assertEquals(baseMono + 30L * 33_333_333L, f30)
    }

    @Test
    fun autoMaxVideoSelector_picksExactVerifiedMaxAcrossRedmiNote14Lineup() {
        // Redmi Note 14 4G (Helio G99-Ultra): 1080p@60fps verified max
        val note14_4gProfiles = listOf(
            VerifiedVideoProfile(Dims(1920, 1080), maxFps = 60, supportsHevc = true),
            VerifiedVideoProfile(Dims(1280, 720), maxFps = 30, supportsHevc = true)
        )
        val (s4g, fps4g, exact4g) = ResolutionSelector.chooseVerifiedVideoConfig(
            verifiedProfiles = note14_4gProfiles,
            fallbackVideoSizes = emptyList(),
            availableFpsRanges = listOf(Pair(15, 30), Pair(30, 30), Pair(60, 60)),
            requestedResolution = VideoResolutionOption.AUTO_MAX,
            requestedFps = VideoFpsOption.FPS_AUTO
        )
        assertEquals(Dims(1920, 1080), s4g)
        assertEquals(60, fps4g)
        assertTrue(exact4g)

        // Redmi Note 14 5G (Dimensity 7025-Ultra): 1080p@30fps verified max
        val note14_5gProfiles = listOf(
            VerifiedVideoProfile(Dims(1920, 1080), maxFps = 30, supportsHevc = true),
            VerifiedVideoProfile(Dims(1280, 720), maxFps = 30, supportsHevc = true)
        )
        val (s5g, fps5g, _) = ResolutionSelector.chooseVerifiedVideoConfig(
            verifiedProfiles = note14_5gProfiles,
            fallbackVideoSizes = emptyList(),
            availableFpsRanges = listOf(Pair(15, 30), Pair(30, 30)),
            requestedResolution = VideoResolutionOption.AUTO_MAX,
            requestedFps = VideoFpsOption.FPS_AUTO
        )
        assertEquals(Dims(1920, 1080), s5g)
        assertEquals(30, fps5g)

        // Redmi Note 14 Pro+ 5G: 4K@30fps + 1080p@60fps verified -> Auto Max chooses 4K@30fps
        val note14ProPlusProfiles = listOf(
            VerifiedVideoProfile(Dims(3840, 2160), maxFps = 30, supportsHevc = true),
            VerifiedVideoProfile(Dims(1920, 1080), maxFps = 60, supportsHevc = true)
        )
        val (sPro, fpsPro, _) = ResolutionSelector.chooseVerifiedVideoConfig(
            verifiedProfiles = note14ProPlusProfiles,
            fallbackVideoSizes = emptyList(),
            availableFpsRanges = listOf(Pair(30, 30), Pair(60, 60)),
            requestedResolution = VideoResolutionOption.AUTO_MAX,
            requestedFps = VideoFpsOption.FPS_AUTO
        )
        assertEquals(Dims(3840, 2160), sPro)
        assertEquals(30, fpsPro)
    }

    private fun stubBackLens(
        id: String,
        focalMm: Float,
        aperture: Float,
        photoSize: Dims,
        hasFlash: Boolean = false,
        isAux: Boolean = false,
        isDepthOnly: Boolean = false,
        minFocus: Float = 0f
    ): CameraLensInfo = CameraLensInfo(
        cameraId = id,
        isFrontFacing = false,
        role = LensRole.MAIN,
        focalLengthMm = focalMm,
        aperture = aperture,
        sensorOrientation = 90,
        hardwareLevel = CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL,
        hardwareLevelName = "FULL",
        photoSizes = listOf(photoSize),
        hiResPhotoSizes = emptyList(),
        previewSizes = listOf(Dims(1440, 1080)),
        videoSizes = listOf(Dims(1920, 1080)),
        fpsRanges = listOf(Pair(30, 30)),
        supports4kVideo = false,
        supports60FpsVideo = false,
        supportsHardwareHdr = false,
        supportsHdr10Video = false,
        supportsRawDng = false,
        supportsOis = false,
        supportsEis = false,
        supportsPreviewStabilization = false,
        supportsManualSensor = false,
        supportsManualFocus = minFocus > 0f,
        minFocusDistance = minFocus,
        isoRange = null,
        exposureTimeRangeNs = null,
        evRange = Range(-6, 6),
        evStep = 1f / 3f,
        supportsZoomRatio = true,
        minZoom = 1.0f,
        maxZoom = 10.0f,
        hasFlash = hasFlash,
        edgeModes = IntArray(0),
        noiseReductionModes = IntArray(0),
        aberrationModes = IntArray(0),
        shadingModes = IntArray(0),
        hotPixelModes = IntArray(0),
        isDepthOnly = isDepthOnly,
        isAuxiliaryDiscovered = isAux
    )

    @Test
    fun tripleCameraClassifier_classifiesRedmiNote14_4G_MainMacroDepthAndDedupsAlias() {
        val raw = listOf(
            stubBackLens("0", focalMm = 5.45f, aperture = 1.7f, photoSize = Dims(12000, 9000), hasFlash = true),
            // Xiaomi virtual alias of Main camera
            stubBackLens("20", focalMm = 5.45f, aperture = 1.7f, photoSize = Dims(12000, 9000), hasFlash = true, isAux = true),
            // 2MP Dedicated Macro lens
            stubBackLens("2", focalMm = 1.75f, aperture = 2.4f, photoSize = Dims(1600, 1200), isAux = true, minFocus = 25.0f),
            // 2MP Dedicated Depth sensor
            stubBackLens("3", focalMm = 1.75f, aperture = 2.4f, photoSize = Dims(1600, 1200), isAux = true, minFocus = 0f)
        )

        val classified = CameraCapabilityInspector.classifyBackLenses(raw)
        assertEquals(3, classified.size)
        assertEquals(LensRole.MAIN, classified[0].role)
        assertEquals("0", classified[0].cameraId)
        assertEquals(LensRole.MACRO, classified[1].role)
        assertEquals("2", classified[1].cameraId)
        assertEquals(LensRole.DEPTH, classified[2].role)
        assertEquals("3", classified[2].cameraId)
        assertTrue(classified[2].isDepthOnly)
    }

    @Test
    fun tripleCameraClassifier_classifiesRedmiNote14_5G_UltraWideMainMacro() {
        val raw = listOf(
            stubBackLens("0", focalMm = 5.45f, aperture = 1.7f, photoSize = Dims(12000, 9000), hasFlash = true),
            stubBackLens("21", focalMm = 1.65f, aperture = 2.2f, photoSize = Dims(3264, 2448), isAux = true), // 8MP Ultra-Wide
            stubBackLens("22", focalMm = 1.75f, aperture = 2.4f, photoSize = Dims(1600, 1200), isAux = true)  // 2MP Macro
        )

        val classified = CameraCapabilityInspector.classifyBackLenses(raw)
        assertEquals(3, classified.size)
        assertEquals(LensRole.ULTRA_WIDE, classified[0].role)
        assertEquals(LensRole.MAIN, classified[1].role)
        assertEquals(LensRole.MACRO, classified[2].role)
    }
}
