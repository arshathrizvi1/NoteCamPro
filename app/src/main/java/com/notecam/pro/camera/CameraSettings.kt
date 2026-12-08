package com.notecam.pro.camera

import android.content.Context
import android.content.SharedPreferences
import android.hardware.camera2.CaptureRequest
import com.notecam.pro.processing.AiEnhanceStrength
import com.notecam.pro.processing.PhotoStyleFilter
import com.notecam.pro.processing.SharpnessProfile
import com.notecam.pro.processing.SmoothnessLevel

enum class CameraMode(val label: String) {
    NIGHT("NIGHT"),
    HDR_PLUS("HDR+"),
    PHOTO("PHOTO"),
    VIDEO("VIDEO"),
    PRO("PRO")
}

enum class AspectRatioOption(val label: String, val ratio: Double) {
    RATIO_4_3("4:3", 4.0 / 3.0),
    RATIO_16_9("16:9", 16.0 / 9.0),
    RATIO_1_1("1:1", 1.0)
}

enum class FlashMode(val label: String) {
    AUTO("AUTO"),
    ON("ON"),
    OFF("OFF"),
    TORCH("TORCH")
}

enum class GridType(val label: String) {
    NONE("Off"),
    THIRDS("3×3"),
    GOLDEN("Golden"),
    CROSSHAIR("Cross")
}

enum class VideoResolutionOption(val label: String, val width: Int, val height: Int) {
    UHD_4K("4K UHD", 3840, 2160),
    QHD_2K("2K QHD", 2560, 1440),
    FHD_1080P("1080p", 1920, 1080),
    HD_720P("720p", 1280, 720)
}

enum class VideoFpsOption(val label: String, val fps: Int) {
    FPS_30("30fps", 30),
    FPS_60("60fps", 60)
}

enum class VideoCodecOption(val label: String, val shortLabel: String) {
    HEVC_H265("H.265 (HEVC)", "HEVC"),
    AVC_H264("H.264 (AVC)", "H.264")
}

enum class VideoBitrateOption(val label: String, val bps: Int) {
    MBPS_15("15 Mbps", 15_000_000),
    MBPS_30("30 Mbps", 30_000_000),
    MBPS_50("50 Mbps", 50_000_000)
}

enum class WhiteBalanceOption(val label: String, val awbMode: Int) {
    AUTO("AWB", CaptureRequest.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("Day", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("Cloud", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    INCANDESCENT("Bulb", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("Fluor", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT),
    SHADE("Shade", CaptureRequest.CONTROL_AWB_MODE_SHADE)
}

data class CameraSettings(
    val mode: CameraMode = CameraMode.PHOTO,
    val aspectRatio: AspectRatioOption = AspectRatioOption.RATIO_4_3,
    val flashMode: FlashMode = FlashMode.AUTO,
    val gridType: GridType = GridType.THIRDS,
    val timerSeconds: Int = 0,
    val jpegQuality: Int = 98,
    val videoResolution: VideoResolutionOption = VideoResolutionOption.UHD_4K,
    val videoFps: VideoFpsOption = VideoFpsOption.FPS_60,
    val videoCodec: VideoCodecOption = VideoCodecOption.HEVC_H265,
    val videoBitrate: VideoBitrateOption = VideoBitrateOption.MBPS_30,
    // v5.0 Studio OpenCV Silky Photonic Engine + 108MP Max-Res + EGL14 Cinema Video Engine
    val photoFilter: PhotoStyleFilter = PhotoStyleFilter.IPHONE_VIVID,
    val filterIntensity: Int = 82,
    val enableAiEngine: Boolean = true,
    val aiStrength: AiEnhanceStrength = AiEnhanceStrength.BALANCED,
    val sharpnessProfile: SharpnessProfile = SharpnessProfile.NATURAL_SOFT,
    val smoothnessLevel: SmoothnessLevel = SmoothnessLevel.IPHONE_SILKY,
    val enableMultiFramePhoto: Boolean = true,
    val enableCinemaGpuVideo: Boolean = true,
    val enableHardwareHdr: Boolean = false,
    val enableHdr10Video: Boolean = false,
    val enableStabilization: Boolean = true,
    val enableRawDng: Boolean = false,
    val enableHiResPhoto: Boolean = false,
    val enableLevelIndicator: Boolean = true,
    val enableShutterSound: Boolean = true,
    val mirrorFrontCamera: Boolean = true,
    val enableHistogram: Boolean = false,
    val enableFocusPeaking: Boolean = false,
    val enableZebraStripes: Boolean = false,
    // Runtime Pro manual state
    val manualIso: Int? = null,
    val manualExposureNs: Long? = null,
    val manualFocusDistance: Float? = null,
    val exposureCompensation: Int = 0,
    val whiteBalance: WhiteBalanceOption = WhiteBalanceOption.AUTO
)

class CameraSettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("notecam_pro_prefs_v5", Context.MODE_PRIVATE)

    fun load(): CameraSettings {
        return CameraSettings(
            mode = enumValueOrDefault(prefs.getString("mode", null), CameraMode.PHOTO),
            aspectRatio = enumValueOrDefault(prefs.getString("aspect", null), AspectRatioOption.RATIO_4_3),
            flashMode = enumValueOrDefault(prefs.getString("flash", null), FlashMode.AUTO),
            gridType = enumValueOrDefault(prefs.getString("grid", null), GridType.THIRDS),
            timerSeconds = prefs.getInt("timer", 0).takeIf { it in listOf(0, 3, 5, 10) } ?: 0,
            jpegQuality = prefs.getInt("jpeg_quality", 98).coerceIn(85, 100),
            videoResolution = enumValueOrDefault(prefs.getString("video_res", null), VideoResolutionOption.UHD_4K),
            videoFps = enumValueOrDefault(prefs.getString("video_fps", null), VideoFpsOption.FPS_60),
            videoCodec = enumValueOrDefault(prefs.getString("video_codec", null), VideoCodecOption.HEVC_H265),
            videoBitrate = enumValueOrDefault(prefs.getString("video_bitrate", null), VideoBitrateOption.MBPS_30),
            photoFilter = enumValueOrDefault(prefs.getString("photo_filter", null), PhotoStyleFilter.IPHONE_VIVID),
            filterIntensity = prefs.getInt("filter_intensity", 82).coerceIn(0, 100),
            enableAiEngine = prefs.getBoolean("ai_engine", true),
            aiStrength = enumValueOrDefault(prefs.getString("ai_strength", null), AiEnhanceStrength.BALANCED),
            sharpnessProfile = enumValueOrDefault(prefs.getString("sharpness_profile", null), SharpnessProfile.NATURAL_SOFT),
            smoothnessLevel = enumValueOrDefault(prefs.getString("smoothness_level", null), SmoothnessLevel.IPHONE_SILKY),
            enableMultiFramePhoto = prefs.getBoolean("mf_photo", true),
            enableCinemaGpuVideo = prefs.getBoolean("cinema_gpu_video", true),
            enableHardwareHdr = prefs.getBoolean("hw_hdr", false),
            enableHdr10Video = prefs.getBoolean("hdr10_video", false),
            enableStabilization = prefs.getBoolean("stab", true),
            enableRawDng = prefs.getBoolean("raw_dng", false),
            enableHiResPhoto = prefs.getBoolean("hi_res", false),
            enableLevelIndicator = prefs.getBoolean("level", true),
            enableShutterSound = prefs.getBoolean("shutter_sound", true),
            mirrorFrontCamera = prefs.getBoolean("mirror_front", true),
            enableHistogram = prefs.getBoolean("histogram", false),
            enableFocusPeaking = prefs.getBoolean("focus_peaking", false),
            enableZebraStripes = prefs.getBoolean("zebra_stripes", false)
        )
    }

    fun save(settings: CameraSettings) {
        prefs.edit()
            .putString("mode", settings.mode.name)
            .putString("aspect", settings.aspectRatio.name)
            .putString("flash", settings.flashMode.name)
            .putString("grid", settings.gridType.name)
            .putInt("timer", settings.timerSeconds)
            .putInt("jpeg_quality", settings.jpegQuality)
            .putString("video_res", settings.videoResolution.name)
            .putString("video_fps", settings.videoFps.name)
            .putString("video_codec", settings.videoCodec.name)
            .putString("video_bitrate", settings.videoBitrate.name)
            .putString("photo_filter", settings.photoFilter.name)
            .putInt("filter_intensity", settings.filterIntensity)
            .putBoolean("ai_engine", settings.enableAiEngine)
            .putString("ai_strength", settings.aiStrength.name)
            .putString("sharpness_profile", settings.sharpnessProfile.name)
            .putString("smoothness_level", settings.smoothnessLevel.name)
            .putBoolean("mf_photo", settings.enableMultiFramePhoto)
            .putBoolean("cinema_gpu_video", settings.enableCinemaGpuVideo)
            .putBoolean("hw_hdr", settings.enableHardwareHdr)
            .putBoolean("hdr10_video", settings.enableHdr10Video)
            .putBoolean("stab", settings.enableStabilization)
            .putBoolean("raw_dng", settings.enableRawDng)
            .putBoolean("hi_res", settings.enableHiResPhoto)
            .putBoolean("level", settings.enableLevelIndicator)
            .putBoolean("shutter_sound", settings.enableShutterSound)
            .putBoolean("mirror_front", settings.mirrorFrontCamera)
            .putBoolean("histogram", settings.enableHistogram)
            .putBoolean("focus_peaking", settings.enableFocusPeaking)
            .putBoolean("zebra_stripes", settings.enableZebraStripes)
            .apply()
    }

    private inline fun <reified T : Enum<T>> enumValueOrDefault(name: String?, default: T): T {
        if (name == null) return default
        return try {
            enumValueOf<T>(name)
        } catch (_: IllegalArgumentException) {
            default
        }
    }
}
