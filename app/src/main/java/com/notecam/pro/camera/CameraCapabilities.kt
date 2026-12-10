package com.notecam.pro.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.CamcorderProfile
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import android.view.SurfaceHolder
import kotlin.math.abs
import kotlin.math.roundToInt

enum class LensRole(val label: String, val zoomTag: String, val purpose: String) {
    ULTRA_WIDE("Ultra-Wide", "0.6×", "Wide 120° landscapes, architecture & group shots"),
    MAIN("Main Wide", "1×", "Primary 108MP/50MP sensor + 2×/3× lossless in-sensor zoom"),
    TELE("Telephoto", "3×", "Optical zoom portraits & distant detail"),
    MACRO("Macro", "Macro", "4cm extreme close-up photography (flowers, insects, textures)"),
    DEPTH("Depth Sensor", "Depth", "Hardware bokeh & Portrait background separation assist"),
    FRONT("Front Selfie", "Selfie", "High-res front portrait & video lens")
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
    val ultraHiResPhotoSizes: List<Dims> = emptyList(),   // API 31+ 108MP / 200MP MAX_RESOLUTION JPEG sizes
    val physicalSensorSize: Dims? = null,                 // Physical sensor pixel array (e.g. 12000x9000)
    val supportsUltraHighResSensor: Boolean = false,
    val previewSizes: List<Dims>,
    val videoSizes: List<Dims>,
    val verifiedVideoProfiles: List<VerifiedVideoProfile> = emptyList(),
    val fpsRanges: List<Pair<Int, Int>>,
    val supports4kVideo: Boolean,
    val supports2kVideo: Boolean = false,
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
    val distortionCorrectionModes: IntArray = IntArray(0),
    val isDepthOnly: Boolean = false,
    val isMonochromeSensor: Boolean = false,
    val isAuxiliaryDiscovered: Boolean = false
) {
    val maxPhotoSize: Dims
        get() = (ultraHiResPhotoSizes + hiResPhotoSizes + photoSizes).maxByOrNull { it.area }
            ?: Dims(1920, 1080)

    val maxStandardPhotoSize: Dims
        get() = (hiResPhotoSizes + photoSizes).maxByOrNull { it.area } ?: Dims(1920, 1080)

    val maxPhotoMegapixelsRounded: Int
        get() = maxPhotoSize.megapixels.roundToInt().coerceAtLeast(1)

    val maxVideoSize: Dims
        get() = verifiedVideoProfiles.maxByOrNull { it.size.area }?.size
            ?: videoSizes.maxByOrNull { it.area }
            ?: Dims(1920, 1080)

    val autoMaxVideoProfile: VerifiedVideoProfile
        get() = verifiedVideoProfiles.maxByOrNull { it.size.area }
            ?: VerifiedVideoProfile(
                size = ResolutionSelector.chooseVideoSize(videoSizes, VideoResolutionOption.AUTO_MAX).first,
                maxFps = if (supports60FpsVideo) 60 else 30,
                supportsHevc = true
            )
}

data class DeviceCameraProfile(
    val backLenses: List<CameraLensInfo>,
    val frontLens: CameraLensInfo?,
    val primaryBackLens: CameraLensInfo?,
    val hasHardwareDepthSensor: Boolean = false
) {
    /**
     * Actionable photographic back lenses (excludes Depth-only non-imaging sensors so the user
     * never accidentally switches to a black depth-only camera stream).
     */
    val switchableBackLenses: List<CameraLensInfo>
        get() = backLenses.filter { !it.isDepthOnly && it.role != LensRole.DEPTH }

    /**
     * Concise triple-camera hardware summary shown inside Settings & Hardware Inspector.
     */
    fun buildRearCameraSummaryLine(): String {
        if (backLenses.isEmpty()) return "No rear cameras detected"
        return backLenses.joinToString("  ·  ") { lens ->
            val mp = lens.maxPhotoMegapixelsRounded
            when (lens.role) {
                LensRole.MAIN -> "${mp}MP Main"
                LensRole.ULTRA_WIDE -> "${mp}MP Ultra-Wide"
                LensRole.MACRO -> "${mp}MP Macro"
                LensRole.DEPTH -> "${mp}MP Depth"
                LensRole.TELE -> "${mp}MP Tele"
                LensRole.FRONT -> "${mp}MP Front"
            }
        }
    }

    fun buildDiagnosticsSummary(openCvLoaded: Boolean = false): String = buildString {
        appendLine("NoteCam Pro v7.0 — Flagship Triple-Camera Studio")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Chipset/Board: ${Build.HARDWARE} / ${Build.BOARD}")
        appendLine("Rear Camera Array: ${buildRearCameraSummaryLine()}")
        appendLine("OpenCV C++ NEON Engine: ${if (openCvLoaded) "ACTIVE (Silky + Portrait Bokeh + AlignMTB + Mertens HDR)" else "Kotlin Fallback"}")
        appendLine("EGL14 Cinema Video: ACTIVE (CLOCK_MONOTONIC PTS Sync + Auto-Max Resolution + 3D LUTs)")
        appendLine()
        val allLenses = backLenses + listOfNotNull(frontLens)
        if (allLenses.isEmpty()) {
            appendLine("No Camera2 lenses discovered.")
            return@buildString
        }
        allLenses.forEach { lens ->
            val auxNote = if (lens.isAuxiliaryDiscovered) " [Aux]" else ""
            appendLine("━━ ${lens.role.label} (ID: ${lens.cameraId})$auxNote ━━")
            appendLine("• Role: ${lens.role.purpose}")
            appendLine("• Camera2 Level: ${lens.hardwareLevelName}")
            appendLine("• Optics: ${"%.2f".format(lens.focalLengthMm)}mm  f/${"%.1f".format(lens.aperture)}")
            lens.physicalSensorSize?.let { ps ->
                appendLine("• Physical Sensor Array: $ps (${"%.1f".format(ps.megapixels)} MP)")
            }
            appendLine("• Max HAL Photo Output: ${lens.maxPhotoSize} (${"%.1f".format(lens.maxPhotoSize.megapixels)} MP)")
            if (lens.ultraHiResPhotoSizes.isNotEmpty()) {
                val uMax = lens.ultraHiResPhotoSizes.maxBy { it.area }
                appendLine("• Ultra-HiRes API 31+ (MAX_RES): $uMax (${"%.1f".format(uMax.megapixels)} MP) UNLOCKED")
            }
            if (!lens.isDepthOnly && lens.role != LensRole.DEPTH) {
                val best = lens.autoMaxVideoProfile
                val profilesStr = lens.verifiedVideoProfiles.joinToString(", ") {
                    val tag = if (it.size.height >= 2160) "4K" else "${it.size.height}p"
                    "${tag}@${it.maxFps}"
                }.ifEmpty { "${best.size.height}p@${best.maxFps}" }
                appendLine("• Auto-Detected Max Video: ${best.size} @ ${best.maxFps}fps")
                appendLine("• Hardware-Verified Video Modes: $profilesStr")
                appendLine("• Anti-Halo ISP (EDGE_OFF): ${yesNo(lens.edgeModes.contains(CameraMetadata.EDGE_MODE_OFF))}")
                appendLine("• Stabilization: OIS ${yesNo(lens.supportsOis)}  |  EIS ${yesNo(lens.supportsEis)}")
                appendLine("• Pro Controls: Manual ISO/Shutter ${yesNo(lens.supportsManualSensor)}  |  MF ${yesNo(lens.supportsManualFocus)}  |  RAW ${yesNo(lens.supportsRawDng)}")
                appendLine("• Zoom Range: ${"%.1f".format(lens.minZoom)}× – ${"%.1f".format(lens.maxZoom)}×")
            } else {
                appendLine("• Status: Dedicated Hardware Depth Assist (used for Portrait separation)")
            }
            appendLine()
        }
        val main = primaryBackLens
        if (main != null) {
            appendLine("Redmi Note 14 Rear Triple-Camera Guide:")
            appendLine("• Note 14 4G (Helio G99-Ultra): 108MP Main (1×/2×/3× In-Sensor) + 2MP Macro (4cm close-up) + 2MP Depth (Portrait bokeh assist). Max verified video: up to 1080p 60fps.")
            appendLine("• Note 14 5G (Dimensity 7025-Ultra): 108MP Main OIS (1×/2×/3×) + 8MP Ultra-Wide (0.6×) + 2MP Macro (4cm). Max verified video: 1080p 30fps.")
            appendLine("• Note 14 Pro / Pro+ 5G: 200MP Main OIS + 8MP Ultra-Wide (0.6×) + 2MP Macro. Max verified video: 4K 30fps / 1080p 60fps.")
            if (backLenses.size < 3) {
                appendLine("• HyperOS Aux Note: Xiaomi's vendor HAL exposes ${backLenses.size} back Camera2 ID(s) to third-party apps on this ROM; NoteCam Pro automatically provides Super Macro Assist (close-focus 2×) and AI Portrait Depth on the Main 108MP sensor so every rear camera role works seamlessly.")
            }
        }
    }

    private fun yesNo(v: Boolean): String = if (v) "Supported" else "Not exposed by HAL"
}

/**
 * Safely enumerates ALL Camera2 lenses (standard IDs, Android 9+ physical multi-camera IDs,
 * and Xiaomi HyperOS auxiliary IDs for Ultra-Wide / Macro / Depth) AND verifies true hardware
 * video recording resolutions & frame rates against BOTH Camera2 HAL and MediaCodec encoders!
 */
object CameraCapabilityInspector {

    private data class EncoderHardwareLimits(
        val avcCaps: List<MediaCodecInfo.VideoCapabilities>,
        val hevcCaps: List<MediaCodecInfo.VideoCapabilities>
    ) {
        fun isAvcSupported(w: Int, h: Int): Boolean =
            avcCaps.isEmpty() || avcCaps.any { safeIsSizeSupported(it, w, h) }

        fun isAvcRateSupported(w: Int, h: Int, fps: Double): Boolean =
            avcCaps.isEmpty() || avcCaps.any { safeAreSizeAndRateSupported(it, w, h, fps) }

        fun isHevcSupported(w: Int, h: Int): Boolean =
            hevcCaps.any { safeIsSizeSupported(it, w, h) }

        private fun safeIsSizeSupported(vc: MediaCodecInfo.VideoCapabilities, w: Int, h: Int): Boolean = try {
            vc.isSizeSupported(w, h)
        } catch (_: Exception) {
            false
        }

        private fun safeAreSizeAndRateSupported(vc: MediaCodecInfo.VideoCapabilities, w: Int, h: Int, fps: Double): Boolean = try {
            vc.areSizeAndRateSupported(w, h, fps)
        } catch (_: Exception) {
            false
        }
    }

    fun inspect(context: Context): DeviceCameraProfile {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val discoveredBack = mutableListOf<CameraLensInfo>()
        val discoveredFront = mutableListOf<CameraLensInfo>()
        val encoderLimits = queryHardwareVideoEncoders()

        val listedIds = try {
            manager.cameraIdList.toList()
        } catch (_: Exception) {
            emptyList()
        }

        // Collect standard IDs + API 28+ physical sub-camera IDs + safe Xiaomi HyperOS auxiliary IDs
        val candidateIds = LinkedHashMap<String, Boolean>() // id -> isAuxiliary
        listedIds.forEach { candidateIds[it] = false }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            listedIds.forEach { logicalId ->
                try {
                    val chars = manager.getCameraCharacteristics(logicalId)
                    chars.physicalCameraIds.forEach { physId ->
                        if (!candidateIds.containsKey(physId)) {
                            candidateIds[physId] = true
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        // Probe well-known Xiaomi/Redmi/MediaTek HyperOS auxiliary IDs (Ultra-Wide, Macro, Depth) safely
        val xiaomiAuxProbes = listOf("2", "3", "4", "5", "20", "21", "22", "23", "61")
        for (probeId in xiaomiAuxProbes) {
            if (!candidateIds.containsKey(probeId)) {
                candidateIds[probeId] = true
            }
        }

        for ((id, isAux) in candidateIds) {
            try {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing != CameraCharacteristics.LENS_FACING_BACK &&
                    facing != CameraCharacteristics.LENS_FACING_FRONT
                ) continue

                val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue

                val photoSizes = (map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray())
                    .map { Dims(it.width, it.height) }
                    .filter { it.width >= 320 && it.height >= 240 }

                val hasDepthCapability = capabilities.contains(
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT
                )
                val colorFilter = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                val isMono = colorFilter == CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME))

                if (photoSizes.isEmpty() && !hasDepthCapability) continue
                val effectivePhotoSizes = photoSizes.ifEmpty {
                    val arr = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    if (arr != null) listOf(Dims(arr.width, arr.height)) else listOf(Dims(1600, 1200))
                }

                val hiResSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    (map.getHighResolutionOutputSizes(ImageFormat.JPEG) ?: emptyArray())
                        .map { Dims(it.width, it.height) }
                } else {
                    emptyList()
                }

                // Android 12+ (API 31+): Query Ultra-High-Resolution Sensor API (108MP / 200MP!)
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

                val verifiedVideoProfiles = buildVerifiedVideoProfiles(
                    cameraId = id,
                    map = map,
                    halVideoSizes = videoSizes,
                    fpsRanges = fpsRanges,
                    encoderLimits = encoderLimits
                )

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
                val supports4k = verifiedVideoProfiles.any { it.size.width >= 3840 && it.size.height >= 2160 }
                val supports2k = verifiedVideoProfiles.any { it.size.width >= 2560 && it.size.height >= 1440 }
                val supports60Fps = verifiedVideoProfiles.any { it.maxFps >= 60 }

                val isDepthOnly = (hasDepthCapability && photoSizes.isEmpty()) ||
                    (isMono && effectivePhotoSizes.maxOf { it.megapixels } <= 3.5)

                val info = CameraLensInfo(
                    cameraId = id,
                    isFrontFacing = facing == CameraCharacteristics.LENS_FACING_FRONT,
                    role = if (facing == CameraCharacteristics.LENS_FACING_FRONT) LensRole.FRONT else LensRole.MAIN,
                    focalLengthMm = focalLength,
                    aperture = aperture,
                    sensorOrientation = sensorOrientation,
                    hardwareLevel = hwLevel,
                    hardwareLevelName = hardwareLevelToString(hwLevel),
                    photoSizes = effectivePhotoSizes,
                    hiResPhotoSizes = hiResSizes,
                    ultraHiResPhotoSizes = ultraHiResSizes,
                    physicalSensorSize = physicalSensorDims,
                    supportsUltraHighResSensor = supportsUltraHiRes && ultraHiResSizes.isNotEmpty(),
                    previewSizes = previewSizes,
                    videoSizes = videoSizes,
                    verifiedVideoProfiles = verifiedVideoProfiles,
                    fpsRanges = fpsRanges,
                    supports4kVideo = supports4k,
                    supports2kVideo = supports2k,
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
                    },
                    isDepthOnly = isDepthOnly,
                    isMonochromeSensor = isMono,
                    isAuxiliaryDiscovered = isAux
                )

                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    discoveredBack.add(info)
                } else {
                    discoveredFront.add(info)
                }
            } catch (_: Exception) {
                // Safely skip nonexistent or HyperOS-restricted auxiliary IDs
            }
        }

        val classifiedBack = classifyBackLenses(discoveredBack)
        val primaryFront = discoveredFront
            .sortedWith(compareBy<CameraLensInfo> { it.isAuxiliaryDiscovered }.thenByDescending { it.maxPhotoSize.area })
            .firstOrNull()
        val resolvedPrimaryBack = classifiedBack.firstOrNull { it.role == LensRole.MAIN }
            ?: classifiedBack.firstOrNull { !it.isDepthOnly }
            ?: classifiedBack.firstOrNull()
        val hasDepth = classifiedBack.any { it.role == LensRole.DEPTH }

        return DeviceCameraProfile(
            backLenses = classifiedBack,
            frontLens = primaryFront,
            primaryBackLens = resolvedPrimaryBack,
            hasHardwareDepthSensor = hasDepth
        )
    }

    /**
     * Pure, JVM-testable Triple-Camera classifier supporting BOTH Redmi Note 14 variants:
     * - Redmi Note 14 4G: 108MP Main + 2MP Macro + 2MP Depth
     * - Redmi Note 14 5G / Pro / Pro+: 108MP/200MP Main + 8MP Ultra-Wide + 2MP Macro
     * Also deduplicates Xiaomi virtual logical-camera aliases pointing at the exact same physical sensor.
     */
    fun classifyBackLenses(discoveredBack: List<CameraLensInfo>): List<CameraLensInfo> {
        if (discoveredBack.isEmpty()) return emptyList()

        // 1. Prefer standard listed IDs over duplicate aux aliases with identical sensor geometry
        val deduped = mutableListOf<CameraLensInfo>()
        val sortedByPriority = discoveredBack.sortedWith(
            compareBy<CameraLensInfo> { it.isAuxiliaryDiscovered }
                .thenBy { it.cameraId.toIntOrNull() ?: 999 }
        )
        for (candidate in sortedByPriority) {
            val isVirtualDuplicate = deduped.any { existing ->
                abs(existing.focalLengthMm - candidate.focalLengthMm) < 0.08f &&
                    abs(existing.aperture - candidate.aperture) < 0.08f &&
                    existing.maxPhotoSize == candidate.maxPhotoSize &&
                    existing.isDepthOnly == candidate.isDepthOnly &&
                    existing.isMonochromeSensor == candidate.isMonochromeSensor &&
                    existing.physicalSensorSize == candidate.physicalSensorSize &&
                    existing.maxPhotoSize.megapixels >= 4.0 // Keep distinct 2MP Macro vs 2MP Depth!
            }
            if (!isVirtualDuplicate) {
                deduped.add(candidate)
            }
        }

        // 2. Pick the primary high-MP rear camera (108MP / 50MP / 200MP with flash)
        val primaryBack = deduped
            .filter { !it.isDepthOnly }
            .maxWithOrNull(
                compareBy<CameraLensInfo> { !it.isAuxiliaryDiscovered }
                    .thenBy { it.hasFlash }
                    .thenBy { it.maxPhotoSize.area }
                    .thenBy {
                        it.hardwareLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 ||
                            it.hardwareLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL
                    }
            ) ?: return emptyList()

        val result = mutableListOf<CameraLensInfo>()
        result.add(primaryBack.copy(role = LensRole.MAIN))

        val others = deduped.filter { it.cameraId != primaryBack.cameraId }

        // 3. Identify Ultra-Wide (e.g. 8MP f/2.2 16mm on Redmi Note 14 5G / Pro / Pro+)
        val ultraWide = others
            .filter { !it.isDepthOnly && it.maxPhotoSize.megapixels >= 4.0 && it.focalLengthMm < primaryBack.focalLengthMm * 0.78f }
            .maxByOrNull { it.maxPhotoSize.area }
        if (ultraWide != null) {
            result.add(ultraWide.copy(role = LensRole.ULTRA_WIDE))
        }

        // 4. Identify Telephoto (e.g. 50MP Tele on Redmi Note 14 Pro+ India)
        val tele = others
            .filter {
                !it.isDepthOnly &&
                    it.cameraId != ultraWide?.cameraId &&
                    it.maxPhotoSize.megapixels >= 4.5 &&
                    it.focalLengthMm > primaryBack.focalLengthMm * 1.42f
            }
            .maxByOrNull { it.maxPhotoSize.area }
        if (tele != null) {
            result.add(tele.copy(role = LensRole.TELE))
        }

        // 5. Identify Macro (2MP f/2.4) & Depth (2MP f/2.4 on Redmi Note 14 4G) cleanly!
        val smallAux = others.filter {
            it.cameraId != ultraWide?.cameraId &&
                it.cameraId != tele?.cameraId &&
                (it.maxPhotoSize.megapixels <= 3.8 || it.isDepthOnly)
        }
        val explicitDepth = smallAux.filter { it.isDepthOnly || it.isMonochromeSensor }
        val colorSmallAux = smallAux.filter { !it.isDepthOnly && !it.isMonochromeSensor }

        // Best Macro candidate: full-color small sensor, preferring closer focus / higher resolution / lower ID
        val macro = colorSmallAux.maxWithOrNull(
            compareBy<CameraLensInfo> { it.videoSizes.isNotEmpty() }
                .thenBy { it.maxPhotoSize.area }
                .thenBy { it.minFocusDistance }
        )
        if (macro != null) {
            result.add(macro.copy(role = LensRole.MACRO))
        }

        // Second small rear sensor = dedicated Hardware Depth sensor (classic Redmi Note 14 4G triple cam!)
        val depth = explicitDepth.firstOrNull()
            ?: colorSmallAux.firstOrNull { it.cameraId != macro?.cameraId }
        if (depth != null) {
            result.add(depth.copy(role = LensRole.DEPTH, isDepthOnly = true))
        }

        return result.sortedBy {
            when (it.role) {
                LensRole.ULTRA_WIDE -> 0
                LensRole.MAIN -> 1
                LensRole.TELE -> 2
                LensRole.MACRO -> 3
                LensRole.DEPTH -> 4
                LensRole.FRONT -> 5
            }
        }
    }

    private fun queryHardwareVideoEncoders(): EncoderHardwareLimits {
        val avc = mutableListOf<MediaCodecInfo.VideoCapabilities>()
        val hevc = mutableListOf<MediaCodecInfo.VideoCapabilities>()
        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                val nameLower = info.name.lowercase()
                val isSoftware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    nameLower.startsWith("omx.google.") || nameLower.startsWith("c2.android.")
                }
                if (isSoftware) continue

                for (type in info.supportedTypes) {
                    try {
                        val caps = info.getCapabilitiesForType(type)?.videoCapabilities ?: continue
                        if (type.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)) {
                            avc.add(caps)
                        } else if (type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)) {
                            hevc.add(caps)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
        return EncoderHardwareLimits(avc, hevc)
    }

    /**
     * Intersects Camera2 HAL video sizes + per-size min frame duration + AE FPS ranges +
     * Hardware MediaCodec VideoCapabilities + CamcorderProfile so NoteCam Pro auto-detects the
     * EXACT maximum reliable recording resolution and frame rate on any phone!
     */
    private fun buildVerifiedVideoProfiles(
        cameraId: String,
        map: StreamConfigurationMap,
        halVideoSizes: List<Dims>,
        fpsRanges: List<Pair<Int, Int>>,
        encoderLimits: EncoderHardwareLimits
    ): List<VerifiedVideoProfile> {
        val standardTiers = listOf(
            Triple(Dims(3840, 2160), CamcorderProfile.QUALITY_2160P, CamcorderProfile.QUALITY_HIGH_SPEED_2160P),
            Triple(Dims(2560, 1440), CamcorderProfile.QUALITY_QHD, -1),
            Triple(Dims(1920, 1080), CamcorderProfile.QUALITY_1080P, CamcorderProfile.QUALITY_HIGH_SPEED_1080P),
            Triple(Dims(1280, 720), CamcorderProfile.QUALITY_720P, CamcorderProfile.QUALITY_HIGH_SPEED_720P)
        )

        val camIdInt = cameraId.toIntOrNull()
        val halMaxFpsGlobal = fpsRanges.maxOfOrNull { it.second } ?: 30
        val profiles = mutableListOf<VerifiedVideoProfile>()

        for ((tierSize, camcorderQuality, _) in standardTiers) {
            val halSupportsSize = halVideoSizes.any { it.width == tierSize.width && it.height == tierSize.height }
            if (!halSupportsSize) continue

            // Check hardware MediaCodec encoder support (prevents MediaTek fake 4K HAL listings!)
            val avcOk = encoderLimits.isAvcSupported(tierSize.width, tierSize.height)
            val hevcOk = encoderLimits.isHevcSupported(tierSize.width, tierSize.height)
            if (!avcOk && !hevcOk) continue

            // For >1080p (4K / 2K), also require CamcorderProfile confirmation on numeric IDs when available
            // so Helio G99 / Dimensity 7025 1080p-capped devices don't falsely advertise unstable 4K!
            if (tierSize.height > 1080 && camIdInt != null) {
                val hasCamcorderProfile = try {
                    CamcorderProfile.hasProfile(camIdInt, camcorderQuality)
                } catch (_: Exception) {
                    false
                }
                if (!hasCamcorderProfile) continue
            }

            // Compute true hardware max FPS for this exact resolution!
            val halSizeMaxFps = try {
                val minDurNs = map.getOutputMinFrameDuration(
                    MediaRecorder::class.java,
                    Size(tierSize.width, tierSize.height)
                )
                if (minDurNs > 0L) (1_000_000_000.0 / minDurNs.toDouble()).roundToInt() else halMaxFpsGlobal
            } catch (_: Exception) {
                halMaxFpsGlobal
            }

            val camcorderMaxFps = if (camIdInt != null) {
                try {
                    if (CamcorderProfile.hasProfile(camIdInt, camcorderQuality)) {
                        @Suppress("DEPRECATION")
                        CamcorderProfile.get(camIdInt, camcorderQuality).videoFrameRate
                    } else 30
                } catch (_: Exception) {
                    30
                }
            } else {
                30
            }

            val encoderSupports60 = encoderLimits.isAvcRateSupported(tierSize.width, tierSize.height, 60.0)
            val canDo60 = halMaxFpsGlobal >= 60 &&
                halSizeMaxFps >= 58 &&
                encoderSupports60 &&
                (tierSize.height <= 1080 || camcorderMaxFps >= 58)

            val maxFps = if (canDo60) 60 else minOf(30, halMaxFpsGlobal).coerceAtLeast(24)
            profiles.add(VerifiedVideoProfile(size = tierSize, maxFps = maxFps, supportsHevc = hevcOk))
        }

        // If a tiny auxiliary lens (e.g. 2MP Macro) has non-standard video sizes only, add its best verified size
        if (profiles.isEmpty() && halVideoSizes.isNotEmpty()) {
            val bestSmall = halVideoSizes
                .filter { encoderLimits.isAvcSupported(it.width, it.height) }
                .maxByOrNull { it.area }
                ?: halVideoSizes.maxBy { it.area }
            profiles.add(VerifiedVideoProfile(size = bestSmall, maxFps = 30, supportsHevc = false))
        }

        return profiles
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
