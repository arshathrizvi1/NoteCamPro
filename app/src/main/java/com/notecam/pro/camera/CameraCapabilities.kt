package com.notecam.pro.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.view.SurfaceHolder
import kotlin.math.roundToInt

enum class LensRole(val label: String, val zoomTag: String) {
    ULTRA_WIDE("Ultra-Wide", "0.6×"),
    MAIN("Main Wide", "1×"),
    TELE("Telephoto", "3×"),
    MACRO("Macro", "Macro"),
    FRONT("Front", "Selfie")
}

data class CameraLensInfo(
    val cameraId: String,
    val isFrontFacing: Boolean,
    val role: LensRole,
    val focalLengthMm: Float,
    val aperture: Float,
    val sensorOrientation: Int,
    val hardwareLevel: Int,
    val hardwareLevelName: String,
    val photoSizes: List<Dims>,
    val hiResPhotoSizes: List<Dims>,
    val ultraHiResPhotoSizes: List<Dims> = emptyList(),   // API 31+ 108MP / 200MP MAX_RESOLUTION JPEG sizes!
    val physicalSensorSize: Dims? = null,                 // Physical sensor pixel array (e.g. 12000x9000)
    val supportsUltraHighResSensor: Boolean = false,
    val previewSizes: List<Dims>,
    val videoSizes: List<Dims>,
    val fpsRanges: List<Pair<Int, Int>>,
    val supports4kVideo: Boolean,
    val supports60FpsVideo: Boolean,
    val supportsHardwareHdr: Boolean,
    val supportsHdr10Video: Boolean,
    val supportsRawDng: Boolean,
    val supportsOis: Boolean,
    val supportsEis: Boolean,
    val supportsPreviewStabilization: Boolean,
    val supportsManualSensor: Boolean,
    val supportsManualFocus: Boolean,
    val minFocusDistance: Float,
    val isoRange: Range<Int>?,
    val exposureTimeRangeNs: Range<Long>?,
    val evRange: Range<Int>,
    val evStep: Float,
    val supportsZoomRatio: Boolean,
    val minZoom: Float,
    val maxZoom: Float,
    val hasFlash: Boolean,
    val edgeModes: IntArray,
    val noiseReductionModes: IntArray,
    val aberrationModes: IntArray,
    val shadingModes: IntArray,
    val hotPixelModes: IntArray,
    val antibandingModes: IntArray = IntArray(0),
    val distortionCorrectionModes: IntArray = IntArray(0)
) {
    val maxPhotoSize: Dims
        get() = (ultraHiResPhotoSizes + hiResPhotoSizes + photoSizes).maxByOrNull { it.area }
            ?: Dims(1920, 1080)

    val maxStandardPhotoSize: Dims
        get() = (hiResPhotoSizes + photoSizes).maxByOrNull { it.area } ?: Dims(1920, 1080)

    val maxPhotoMegapixelsRounded: Int
        get() = maxPhotoSize.megapixels.roundToInt().coerceAtLeast(1)

    val maxVideoSize: Dims get() = videoSizes.maxByOrNull { it.area } ?: Dims(1920, 1080)
}

data class DeviceCameraProfile(
    val backLenses: List<CameraLensInfo>,
    val frontLens: CameraLensInfo?,
    val primaryBackLens: CameraLensInfo?
) {
    fun buildDiagnosticsSummary(openCvLoaded: Boolean = false): String = buildString {
        appendLine("NoteCam Pro v6.0 Complete Studio Suite")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Chipset/Board: ${Build.HARDWARE} / ${Build.BOARD}")
        appendLine("OpenCV C++ NEON Engine: ${if (openCvLoaded) "ACTIVE (Silky + Portrait Bokeh + AlignMTB + Mertens HDR)" else "Kotlin Fallback"}")
        appendLine("EGL14 Cinema & Time-Lapse Pipeline: ACTIVE (Zero-Stretch + 3D .cube LUTs + False Color + 22 Styles)")
        appendLine()
        val allLenses = backLenses + listOfNotNull(frontLens)
        if (allLenses.isEmpty()) {
            appendLine("No Camera2 lenses discovered.")
            return@buildString
        }
        allLenses.forEach { lens ->
            appendLine("━━ ${lens.role.label} (ID: ${lens.cameraId}) ━━")
            appendLine("• Camera2 Level: ${lens.hardwareLevelName}")
            appendLine("• Optics: ${"%.2f".format(lens.focalLengthMm)}mm  f/${"%.1f".format(lens.aperture)}")
            lens.physicalSensorSize?.let { ps ->
                appendLine("• Physical Sensor Array: $ps (${"%.1f".format(ps.megapixels)} MP)")
            }
            appendLine("• Max HAL Photo Output: ${lens.maxPhotoSize} (${"%.1f".format(lens.maxPhotoSize.megapixels)} MP)")
            if (lens.ultraHiResPhotoSizes.isNotEmpty()) {
                val uMax = lens.ultraHiResPhotoSizes.maxBy { it.area }
                appendLine("• Ultra-HiRes API 31+ (MAX_RES): $uMax (${"%.1f".format(uMax.megapixels)} MP) UNLOCKED")
            } else {
                appendLine("• Ultra-HiRes API 31+ (MAX_RES): Not exposed by vendor HAL")
            }
            appendLine("• Max Video: ${lens.maxVideoSize}  |  4K: ${yesNo(lens.supports4kVideo)}  |  60fps: ${yesNo(lens.supports60FpsVideo)}")
            appendLine("• Anti-Halo ISP Control (EDGE_OFF): ${yesNo(lens.edgeModes.contains(CameraMetadata.EDGE_MODE_OFF))}")
            appendLine("• HDR: Multi-Scale Mertens HDR+: Yes  |  10-bit HLG Video: ${yesNo(lens.supportsHdr10Video)}")
            appendLine("• Stabilization: OIS ${yesNo(lens.supportsOis)}  |  EIS ${yesNo(lens.supportsEis)}")
            appendLine("• Pro Features: Manual ISO/Shutter ${yesNo(lens.supportsManualSensor)}  |  Manual Focus ${yesNo(lens.supportsManualFocus)}  |  RAW DNG ${yesNo(lens.supportsRawDng)}")
            appendLine("• Zoom Range: ${"%.1f".format(lens.minZoom)}× – ${"%.1f".format(lens.maxZoom)}×")
            appendLine()
        }
        val main = primaryBackLens
        if (main != null) {
            if (main.maxPhotoSize.megapixels < 90.0) {
                appendLine("108MP Hardware Note: On some Xiaomi HyperOS / MediaTek ROMs, Xiaomi's Camera HAL restricts third-party Camera2 apps to ${main.maxPhotoMegapixelsRounded}MP (${main.maxPhotoSize}) even on a 108MP sensor (reserving the private 108MP vendor mode for Xiaomi's stock app). NoteCam Pro automatically unlocks the FULL ${main.maxPhotoMegapixelsRounded}MP native stream with ZERO downsampling when Hi-Res mode is enabled, and uses 3-Frame OpenCV Silky stacking in 12MP AI mode.")
            }
            if (!main.supports4kVideo) {
                appendLine("Video Note: Chipset/Camera2 HAL caps video at ${main.maxVideoSize}. NoteCam Pro unlocks high-bitrate HEVC + EGL14 zero-stretch Cinema grading + live silky smoothing.")
            }
        }
    }

    private fun yesNo(v: Boolean): String = if (v) "Supported" else "Not exposed by HAL"
}

/**
 * Safely enumerates Camera2 lenses AND Android 12+ (API 31+) Ultra-High-Resolution 108MP/200MP
 * sensor modes on Xiaomi HyperOS / HyperOS 2 & MediaTek devices.
 */
object CameraCapabilityInspector {

    fun inspect(context: Context): DeviceCameraProfile {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val discoveredBack = mutableListOf<CameraLensInfo>()
        val discoveredFront = mutableListOf<CameraLensInfo>()

        val ids = try {
            manager.cameraIdList
        } catch (_: Exception) {
            emptyArray()
        }

        for (id in ids) {
            try {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue

                val photoSizes = (map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray())
                    .map { Dims(it.width, it.height) }
                    .filter { it.width >= 640 && it.height >= 480 }
                if (photoSizes.isEmpty()) continue

                val hiResSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    (map.getHighResolutionOutputSizes(ImageFormat.JPEG) ?: emptyArray())
                        .map { Dims(it.width, it.height) }
                } else {
                    emptyList()
                }

                // Android 12+ (API 31+): Query Ultra-High-Resolution Sensor API (108MP / 200MP!)
                val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                var supportsUltraHiRes = false
                val ultraHiResList = mutableListOf<Dims>()
                var physicalSensorDims: Dims? = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    ?.let { Dims(it.width, it.height) }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    supportsUltraHiRes = capabilities.contains(
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR
                    )
                    val maxSensorArr = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)
                    if (maxSensorArr != null) {
                        val maxDims = Dims(maxSensorArr.width, maxSensorArr.height)
                        if (physicalSensorDims == null || maxDims.area > physicalSensorDims.area) {
                            physicalSensorDims = maxDims
                        }
                    }
                    val maxResMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    if (maxResMap != null) {
                        (maxResMap.getOutputSizes(ImageFormat.JPEG) ?: emptyArray())
                            .mapTo(ultraHiResList) { Dims(it.width, it.height) }
                        (maxResMap.getHighResolutionOutputSizes(ImageFormat.JPEG) ?: emptyArray())
                            .mapTo(ultraHiResList) { Dims(it.width, it.height) }
                    }
                }
                val ultraHiResSizes = ultraHiResList.distinct().filter { it.width >= 640 && it.height >= 480 }

                val previewSizes = (
                    map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                        ?: map.getOutputSizes(SurfaceHolder::class.java)
                        ?: emptyArray()
                    ).map { Dims(it.width, it.height) }

                val videoSizes = (map.getOutputSizes(MediaRecorder::class.java) ?: emptyArray())
                    .map { Dims(it.width, it.height) }
                    .filter { it.width >= 640 && it.height >= 360 }

                val fpsRanges = (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray())
                    .map { Pair(it.lower, it.upper) }

                val focalLength = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.firstOrNull() ?: 4.5f
                val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                    ?.firstOrNull() ?: 1.8f
                val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED

                val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
                val supportsRaw = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                    rawSizes != null && rawSizes.isNotEmpty()
                val supportsManualSensor =
                    capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

                val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)
                val supportsHwHdr = sceneModes.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR)

                val supportsHdr10Video = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                    val supported = profiles?.supportedProfiles ?: emptySet()
                    supported.contains(DynamicRangeProfiles.HLG10) || supported.contains(DynamicRangeProfiles.HDR10)
                } else {
                    false
                }

                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
                val supportsOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

                val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
                val supportsEis = eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                val supportsPreviewStab = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
                } else {
                    false
                }

                val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
                val supportsManualFocus = minFocus > 0f && afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)

                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val rawEvRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-6, 6)
                val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 3f)
                val maxSteps2Ev = (2.0f / evStep.coerceAtLeast(0.05f)).roundToInt().coerceAtLeast(2)
                val evRange = Range(
                    rawEvRange.lower.coerceAtLeast(-maxSteps2Ev),
                    rawEvRange.upper.coerceAtMost(maxSteps2Ev)
                )

                val zoomRatioRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                } else {
                    null
                }
                val supportsZoomRatio = zoomRatioRange != null
                val (minZoom, maxZoom) = if (zoomRatioRange != null) {
                    Pair(
                        zoomRatioRange.lower.coerceAtLeast(0.5f),
                        zoomRatioRange.upper.coerceAtLeast(1.0f).coerceAtMost(10.0f)
                    )
                } else {
                    val maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
                    Pair(1.0f, maxDigital.coerceAtLeast(1.0f).coerceAtMost(10.0f))
                }

                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val supports4k = videoSizes.any { it.width >= 3840 && it.height >= 2160 }
                val supports60Fps = fpsRanges.any { it.second >= 60 }

                val info = CameraLensInfo(
                    cameraId = id,
                    isFrontFacing = facing == CameraCharacteristics.LENS_FACING_FRONT,
                    role = if (facing == CameraCharacteristics.LENS_FACING_FRONT) LensRole.FRONT else LensRole.MAIN,
                    focalLengthMm = focalLength,
                    aperture = aperture,
                    sensorOrientation = sensorOrientation,
                    hardwareLevel = hwLevel,
                    hardwareLevelName = hardwareLevelToString(hwLevel),
                    photoSizes = photoSizes,
                    hiResPhotoSizes = hiResSizes,
                    ultraHiResPhotoSizes = ultraHiResSizes,
                    physicalSensorSize = physicalSensorDims,
                    supportsUltraHighResSensor = supportsUltraHiRes && ultraHiResSizes.isNotEmpty(),
                    previewSizes = previewSizes,
                    videoSizes = videoSizes,
                    fpsRanges = fpsRanges,
                    supports4kVideo = supports4k,
                    supports60FpsVideo = supports60Fps,
                    supportsHardwareHdr = supportsHwHdr,
                    supportsHdr10Video = supportsHdr10Video,
                    supportsRawDng = supportsRaw,
                    supportsOis = supportsOis,
                    supportsEis = supportsEis,
                    supportsPreviewStabilization = supportsPreviewStab,
                    supportsManualSensor = supportsManualSensor && isoRange != null && expRange != null,
                    supportsManualFocus = supportsManualFocus,
                    minFocusDistance = minFocus,
                    isoRange = isoRange,
                    exposureTimeRangeNs = expRange,
                    evRange = evRange,
                    evStep = evStep,
                    supportsZoomRatio = supportsZoomRatio,
                    minZoom = minZoom,
                    maxZoom = maxZoom,
                    hasFlash = hasFlash,
                    edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0),
                    noiseReductionModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0),
                    aberrationModes = chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: IntArray(0),
                    shadingModes = chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: IntArray(0),
                    hotPixelModes = chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0),
                    antibandingModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: IntArray(0),
                    distortionCorrectionModes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)
                    } else {
                        IntArray(0)
                    }
                )

                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    discoveredBack.add(info)
                } else if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    discoveredFront.add(info)
                }
            } catch (_: Exception) {
                // Skip inaccessible physical IDs safely on HyperOS
            }
        }

        val primaryBack = discoveredBack.maxWithOrNull(
            compareBy<CameraLensInfo> { it.hasFlash }
                .thenBy { it.maxPhotoSize.area }
                .thenBy { it.hardwareLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 || it.hardwareLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL }
        )

        val classifiedBack = if (primaryBack != null) {
            discoveredBack.map { lens ->
                when {
                    lens.cameraId == primaryBack.cameraId -> lens.copy(role = LensRole.MAIN)
                    lens.focalLengthMm < primaryBack.focalLengthMm * 0.78f && lens.maxPhotoSize.megapixels >= 4.0 ->
                        lens.copy(role = LensRole.ULTRA_WIDE)
                    lens.maxPhotoSize.megapixels <= 3.5 ->
                        lens.copy(role = LensRole.MACRO)
                    lens.focalLengthMm > primaryBack.focalLengthMm * 1.45f ->
                        lens.copy(role = LensRole.TELE)
                    else -> lens
                }
            }
                .groupBy { it.role }
                .mapNotNull { (_, group) -> group.maxByOrNull { it.maxPhotoSize.area } }
                .sortedBy {
                    when (it.role) {
                        LensRole.ULTRA_WIDE -> 0
                        LensRole.MAIN -> 1
                        LensRole.TELE -> 2
                        LensRole.MACRO -> 3
                        LensRole.FRONT -> 4
                    }
                }
        } else {
            emptyList()
        }

        val primaryFront = discoveredFront.maxByOrNull { it.maxPhotoSize.area }
        val resolvedPrimaryBack = classifiedBack.firstOrNull { it.role == LensRole.MAIN } ?: classifiedBack.firstOrNull()

        return DeviceCameraProfile(
            backLenses = classifiedBack,
            frontLens = primaryFront,
            primaryBackLens = resolvedPrimaryBack
        )
    }

    private fun hardwareLevelToString(level: Int): String = when (level) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3 (Full Pro + RAW)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL (Pro Controls)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "LEGACY"
    }

    fun formatShutterSpeed(exposureNs: Long): String {
        val seconds = exposureNs / 1_000_000_000.0
        return if (seconds >= 0.4) {
            "${"%.1f".format(seconds)}s"
        } else {
            val denom = (1.0 / seconds).roundToInt().coerceAtLeast(1)
            "1/${denom}s"
        }
    }
}
