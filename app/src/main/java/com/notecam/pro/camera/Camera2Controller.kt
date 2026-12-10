package com.notecam.pro.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodecInfo
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import com.notecam.pro.processing.AiPhotoEngine
import com.notecam.pro.processing.AiSceneType
import com.notecam.pro.processing.CubeLutEngine
import com.notecam.pro.processing.HdrFusionProcessor
import com.notecam.pro.processing.LongExposureAccumulator
import com.notecam.pro.processing.MediaStoreSaver
import com.notecam.pro.processing.NightStackProcessor
import com.notecam.pro.processing.PendingVideoTarget
import com.notecam.pro.processing.PhotoExifInfo
import com.notecam.pro.processing.PhotoStyleFilter
import com.notecam.pro.processing.SmoothnessLevel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

interface CameraControllerListener {
    fun onPreviewSizeChosen(previewSize: Dims, captureSize: Dims)
    fun onCameraReady(lens: CameraLensInfo, activeVideoSize: Dims?, activeVideoFps: Int, isHdr10Active: Boolean)
    fun onCaptureStarted(mode: CameraMode)
    fun onProcessingStateChanged(isProcessing: Boolean, statusLabel: String?)
    fun onMediaSaved(uri: Uri, isVideo: Boolean, summary: String)
    fun onRecordingStateChanged(isRecording: Boolean, isPaused: Boolean)
    fun onLiveStatsUpdated(iso: Int?, exposureNs: Long?)
    fun onHistogramUpdated(bins: FloatArray)
    fun onRgbHistogramUpdated(rBins: FloatArray, gBins: FloatArray, bBins: FloatArray, lumaBins: FloatArray) {}
    fun onAudioLevelUpdated(normLevel: Float, db: Float, isLiveRecording: Boolean) {}
    fun onTimeLapseProgress(frameCount: Int) {}
    fun onLongExposureProgress(isActive: Boolean, framesCaptured: Int, elapsedSec: Float, totalSec: Int) {}
    fun onAiSceneUpdated(scene: AiSceneType)
    fun onLensOpenFailedFallback(failedLens: CameraLensInfo) {}
    fun onStatusMessage(message: String)
    fun onError(message: String)
}

interface VideoEncoderBridge {
    fun prepareEncoder(
        recorderSurface: Surface,
        videoWidth: Int,
        videoHeight: Int,
        sensorOrientation: Int,
        flipHorizontal: Boolean,
        timeLapseIntervalMs: Long = 0L,
        onTimeLapseFrameEncoded: ((Int) -> Unit)? = null
    ): Boolean

    fun beginEncoding()
    fun setEncoderPaused(paused: Boolean)
    fun stopEncoder(): Int
}

/**
 * Low-latency Camera2 Studio Controller v6.0 engineered for Redmi Note 14 (HyperOS / MediaTek):
 * - Android 12+ (API 31+) Ultra-High-Resolution 108MP Sensor Pixel Mode + Zero-Downscale Hi-Res
 * - Silky Photonic Pipeline + Custom .cube 3D LUTs + Pro Color Studio + Manual Kelvin WB
 * - Pure EGL14 Dual-Surface Cinema Video & Frame-Gated Time-Lapse Engine
 * - AI Computational Portrait Bokeh (f/1.4–f/8.0) & Streaming Long Exposure (Silky Water / Light Trails)
 * - Auto Exposure Bracketing (AEB 3/5-shot), Real-Time RGB Histogram & Audio VU Peak Meter
 */
class Camera2Controller(
    private val context: Context,
    private val previewSurfaceFactory: (width: Int, height: Int, sensorOrientation: Int) -> Surface?,
    private val videoEncoderBridge: VideoEncoderBridge?,
    private val listener: CameraControllerListener
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val processingExecutor = Executors.newFixedThreadPool(2)
    private val openCloseLock = Semaphore(1)

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private val pendingZoomRunnable = Runnable { applyRepeatingPreviewRequest() }

    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var analyzerReader: ImageReader? = null

    private var activeLens: CameraLensInfo? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var currentSettings: CameraSettings = CameraSettings()

    @Volatile private var currentZoomRatio: Float = 1.0f
    @Volatile private var deviceOrientationDegrees: Int = 0
    @Volatile private var isAeAfLocked: Boolean = false
    @Volatile private var lastExposureTimeNs: Long? = null
    @Volatile private var lastIso: Int? = null
    @Volatile private var lastAfState: Int = CaptureResult.CONTROL_AF_STATE_INACTIVE
    @Volatile private var lastAnalyzerUpdateMs: Long = 0L
    @Volatile private var lastStatsUpdateMs: Long = 0L
    @Volatile private var lastTapNormX: Float = 0.5f
    @Volatile private var lastTapNormY: Float = 0.44f
    @Volatile private var isSuperMacroAssistActive: Boolean = false

    // Burst / AEB / capture coordination
    private val isCapturing = AtomicBoolean(false)
    private var pendingBurstTargetCount = 0
    private var pendingBurstMode: CameraMode = CameraMode.PHOTO
    private var pendingMultiFramePhoto: Boolean = false
    private var pendingSaveEachAebBracket: Boolean = false
    private var pendingBurstMeta: PhotoExifInfo = PhotoExifInfo()
    private val collectedJpegFrames = CopyOnWriteArrayList<ByteArray>()
    private var pendingRawResult: TotalCaptureResult? = null
    private var pendingRawImage: Image? = null
    private var burstTimeoutRunnable: Runnable? = null

    // Streaming Long Exposure state (Silky Water / Night Light Trails)
    @Volatile
    var isLongExposureActive: Boolean = false
        private set
    private val longExpStopRequested = AtomicBoolean(false)
    private val longExpLock = Any()
    private var longExpAccumulator: LongExposureAccumulator? = null
    private var longExpFirstFrameRaw: ByteArray? = null
    private var longExpStartMs: Long = 0L
    private var longExpTargetDurationMs: Long = 4000L
    private var longExpExifMeta: PhotoExifInfo = PhotoExifInfo()
    private var longExpNextFrameRunnable: Runnable? = null

    // Photo & Video / Time-Lapse stream state
    private var mediaRecorder: MediaRecorder? = null
    private var pendingVideoTarget: PendingVideoTarget? = null
    private var activePreviewSize: Dims = Dims(1440, 1080)
    private var activePhotoCaptureSize: Dims = Dims(4000, 3000)
    private var activePhotoRequiresMaxResMode: Boolean = false
    private var activeVideoSize: Dims = Dims(1920, 1080)
    private var activeVideoFpsRange: Pair<Int, Int> = Pair(30, 30)
    private var isHdr10VideoActive: Boolean = false
    private var isEglVideoRecording: Boolean = false
    private var isTimeLapseRecording: Boolean = false
    @Volatile private var lastTimeLapseFrameCount: Int = 0

    @Volatile
    var isRecording: Boolean = false
        private set

    @Volatile
    var isRecordingPaused: Boolean = false
        private set

    private var recordingStartTimestampMs: Long = 0L
    private var activeFocusResetRunnable: Runnable? = null

    private val audioMeterRunnable = object : Runnable {
        override fun run() {
            if (!isRecording || isTimeLapseRecording) return
            val rec = mediaRecorder
            if (rec != null && !isRecordingPaused && currentSettings.enableAudioMeter) {
                try {
                    val amp = rec.maxAmplitude
                    val db = if (amp <= 1) -60f else (20.0 * log10(amp / 32767.0)).toFloat().coerceIn(-60f, 0f)
                    val norm = ((db + 60f) / 60f).coerceIn(0f, 1f)
                    listener.onAudioLevelUpdated(norm, db, true)
                } catch (_: Exception) {
                }
            }
            mainHandler.postDelayed(this, 85L)
        }
    }

    fun startBackgroundThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("NoteCam2Bg").apply { start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    fun stopBackgroundThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join(1000)
        } catch (_: InterruptedException) {
        }
        bgThread = null
        bgHandler = null
    }

    fun updateDeviceOrientation(degrees: Int) {
        deviceOrientationDegrees = degrees
    }

    fun getCurrentZoom(): Float = currentZoomRatio

    @SuppressLint("MissingPermission")
    fun openCamera(lens: CameraLensInfo, settings: CameraSettings, resetZoom: Boolean = true) {
        startBackgroundThread()
        val handler = bgHandler ?: return

        handler.post {
            closeCameraInternal()
            activeLens = lens
            currentSettings = settings
            currentZoomRatio = if (resetZoom) {
                1.0f.coerceIn(lens.minZoom, lens.maxZoom)
            } else {
                currentZoomRatio.coerceIn(lens.minZoom, lens.maxZoom)
            }
            isAeAfLocked = false

            try {
                activeCharacteristics = cameraManager.getCameraCharacteristics(lens.cameraId)
            } catch (e: Exception) {
                postMain { listener.onError("Unable to inspect camera ${lens.cameraId}: ${e.message}") }
                return@post
            }

            if (!openCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                postMain { listener.onError("Camera busy — please retry") }
                return@post
            }

            try {
                cameraManager.openCamera(
                    lens.cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            openCloseLock.release()
                            cameraDevice = camera
                            createPreviewSessionInternal(useHdr10 = shouldUseHdr10ForVideo())
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            openCloseLock.release()
                            camera.close()
                            cameraDevice = null
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            openCloseLock.release()
                            camera.close()
                            cameraDevice = null
                            if (lens.isAuxiliaryDiscovered || lens.role == LensRole.MACRO || lens.role == LensRole.ULTRA_WIDE) {
                                postMain { listener.onLensOpenFailedFallback(lens) }
                            } else {
                                postMain { listener.onError("Camera HAL error ($error). Tap switch lens to recover.") }
                            }
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                openCloseLock.release()
                if (lens.isAuxiliaryDiscovered || lens.role == LensRole.MACRO || lens.role == LensRole.ULTRA_WIDE) {
                    postMain { listener.onLensOpenFailedFallback(lens) }
                } else {
                    postMain { listener.onError("Failed to open camera: ${e.message}") }
                }
            }
        }
    }

    fun closeCamera() {
        val handler = bgHandler
        if (handler != null) {
            val latch = Semaphore(0)
            handler.post {
                closeCameraInternal()
                latch.release()
            }
            latch.tryAcquire(2000, TimeUnit.MILLISECONDS)
        } else {
            closeCameraInternal()
        }
    }

    fun release() {
        closeCamera()
        stopBackgroundThread()
        processingExecutor.shutdown()
    }

    private fun closeCameraInternal() {
        try {
            openCloseLock.acquire()
            mainHandler.removeCallbacks(audioMeterRunnable)
            cancelLongExposureInternal()
            if (isRecording) {
                stopVideoRecordingInternal(restartPreview = false)
            }
            cancelBurstTimeout()
            isCapturing.set(false)
            collectedJpegFrames.clear()
            pendingRawImage?.close()
            pendingRawImage = null
            pendingRawResult = null

            try { captureSession?.stopRepeating() } catch (_: Exception) {}
            try { captureSession?.close() } catch (_: Exception) {}
            captureSession = null

            try { cameraDevice?.close() } catch (_: Exception) {}
            cameraDevice = null

            jpegReader?.close()
            jpegReader = null
            rawReader?.close()
            rawReader = null
            analyzerReader?.close()
            analyzerReader = null

            mediaRecorder?.release()
            mediaRecorder = null
        } catch (_: Exception) {
        } finally {
            openCloseLock.release()
        }
    }

    fun updateSettings(newSettings: CameraSettings, requiresSessionRebuild: Boolean) {
        val handler = bgHandler ?: return
        handler.post {
            currentSettings = newSettings
            if (requiresSessionRebuild) {
                if (!isRecording && !isLongExposureActive && cameraDevice != null) {
                    createPreviewSessionInternal(useHdr10 = shouldUseHdr10ForVideo())
                }
            } else {
                applyRepeatingPreviewRequest()
            }
        }
    }

    fun setZoomRatio(zoom: Float) {
        val lens = activeLens ?: return
        val clamped = zoom.coerceIn(lens.minZoom, lens.maxZoom)
        if (kotlin.math.abs(clamped - currentZoomRatio) < 0.01f) return
        currentZoomRatio = clamped
        val handler = bgHandler ?: return
        handler.removeCallbacks(pendingZoomRunnable)
        handler.post(pendingZoomRunnable)
    }

    fun setExposureCompensation(evIndex: Int) {
        val lens = activeLens ?: return
        val clamped = evIndex.coerceIn(lens.evRange.lower, lens.evRange.upper)
        currentSettings = currentSettings.copy(exposureCompensation = clamped)
        val handler = bgHandler ?: return
        handler.removeCallbacks(pendingZoomRunnable)
        handler.post(pendingZoomRunnable)
    }

    fun setSuperMacroAssist(enabled: Boolean) {
        if (isSuperMacroAssistActive == enabled) return
        isSuperMacroAssistActive = enabled
        val handler = bgHandler ?: return
        handler.post { applyRepeatingPreviewRequest() }
    }

    fun tapToFocus(touchX: Float, touchY: Float, viewWidth: Int, viewHeight: Int, lockAfterFocus: Boolean) {
        if (viewWidth > 0 && viewHeight > 0) {
            lastTapNormX = (touchX / viewWidth.toFloat()).coerceIn(0.15f, 0.85f)
            lastTapNormY = (touchY / viewHeight.toFloat()).coerceIn(0.15f, 0.80f)
        }
        val handler = bgHandler ?: return
        handler.post {
            val lens = activeLens ?: return@post
            val chars = activeCharacteristics ?: return@post
            val session = captureSession ?: return@post
            val builder = previewRequestBuilder ?: return@post
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post

            // Always map touch through the active zoomed crop region so tap-to-focus stays exact at 2x–10x zoom!
            val cropRect = FocusCoordinateMapper.computeZoomCropRegion(
                SensorRect(activeArray.left, activeArray.top, activeArray.right, activeArray.bottom),
                currentZoomRatio
            )

            val mapped = FocusCoordinateMapper.mapTapToSensorRegion(
                touchX = touchX,
                touchY = touchY,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                sensorOrientation = lens.sensorOrientation,
                isFrontFacing = lens.isFrontFacing,
                cropRegion = cropRect
            )

            val meteringRect = MeteringRectangle(
                Rect(mapped.left, mapped.top, mapped.right, mapped.bottom),
                MeteringRectangle.METERING_WEIGHT_MAX - 100
            )

            isAeAfLocked = lockAfterFocus

            try {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(builder.build(), previewCallback, handler)

                currentSettings = currentSettings.copy(manualFocusDistance = null)
                val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                if (maxAfRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                }
                if (maxAeRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                }
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
                session.capture(builder.build(), previewCallback, handler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                builder.set(CaptureRequest.CONTROL_AE_LOCK, lockAfterFocus)
                session.setRepeatingRequest(builder.build(), previewCallback, handler)

                activeFocusResetRunnable?.let { handler.removeCallbacks(it) }
                if (!lockAfterFocus) {
                    val reset = Runnable {
                        if (!isAeAfLocked && captureSession != null) {
                            resetMeteringToContinuous()
                        }
                    }
                    activeFocusResetRunnable = reset
                    handler.postDelayed(reset, 4000L)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun resetMeteringToContinuous() {
        val builder = previewRequestBuilder ?: return
        val chars = activeCharacteristics ?: return
        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (maxAfRegions > 0) {
            builder.set(
                CaptureRequest.CONTROL_AF_REGIONS,
                arrayOf(MeteringRectangle(0, 0, 0, 0, MeteringRectangle.METERING_WEIGHT_DONT_CARE))
            )
        }
        if (maxAeRegions > 0) {
            builder.set(
                CaptureRequest.CONTROL_AE_REGIONS,
                arrayOf(MeteringRectangle(0, 0, 0, 0, MeteringRectangle.METERING_WEIGHT_DONT_CARE))
            )
        }
        applyRepeatingPreviewRequest()
    }

    private fun shouldUseHdr10ForVideo(): Boolean {
        val lens = activeLens ?: return false
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            currentSettings.mode == CameraMode.VIDEO &&
            currentSettings.enableHdr10Video &&
            currentSettings.videoCodec == VideoCodecOption.HEVC_H265 &&
            lens.supportsHdr10Video
    }

    private fun createPreviewSessionInternal(useHdr10: Boolean, forceStandardRes: Boolean = false) {
        val device = cameraDevice ?: return
        val lens = activeLens ?: return
        val handler = bgHandler ?: return

        try { captureSession?.stopRepeating() } catch (_: Exception) {}
        try { captureSession?.abortCaptures() } catch (_: Exception) {}
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null

        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        analyzerReader?.close(); analyzerReader = null

        val isVideoMode = currentSettings.mode == CameraMode.VIDEO || currentSettings.mode == CameraMode.TIMELAPSE
        val targetCaptureSize: Dims
        if (isVideoMode) {
            activePhotoRequiresMaxResMode = false
            val isTimeLapse = currentSettings.mode == CameraMode.TIMELAPSE
            val requestedResOpt = if (isTimeLapse &&
                (currentSettings.videoResolution == VideoResolutionOption.AUTO_MAX ||
                    currentSettings.videoResolution == VideoResolutionOption.UHD_4K ||
                    currentSettings.videoResolution == VideoResolutionOption.QHD_2K)
            ) {
                VideoResolutionOption.FHD_1080P
            } else {
                currentSettings.videoResolution
            }
            val requestedFpsOpt = if (isTimeLapse) VideoFpsOption.FPS_30 else currentSettings.videoFps
            val (resolvedVideo, resolvedFps, exactMatch) = ResolutionSelector.chooseVerifiedVideoConfig(
                verifiedProfiles = lens.verifiedVideoProfiles,
                fallbackVideoSizes = lens.videoSizes,
                availableFpsRanges = lens.fpsRanges,
                requestedResolution = requestedResOpt,
                requestedFps = requestedFpsOpt
            )
            activeVideoSize = resolvedVideo
            activeVideoFpsRange = ResolutionSelector.chooseVideoFpsRange(
                lens.fpsRanges,
                resolvedFps
            )
            targetCaptureSize = resolvedVideo
            if (!exactMatch && currentSettings.videoResolution == VideoResolutionOption.UHD_4K && !isTimeLapse) {
                postMain {
                    listener.onStatusMessage("Hardware max video: ${resolvedVideo.height}p ${activeVideoFpsRange.second}fps (${currentSettings.videoCodec.shortLabel})")
                }
            }
        } else {
            val allowHiResInMode = currentSettings.enableHiResPhoto &&
                (currentSettings.mode == CameraMode.PHOTO || currentSettings.mode == CameraMode.PRO)
            val photoSelection = ResolutionSelector.choosePhotoSizeWithMode(
                standardSizes = lens.photoSizes,
                hiResSizes = lens.hiResPhotoSizes,
                ultraHiResSizes = if (forceStandardRes) emptyList() else lens.ultraHiResPhotoSizes,
                targetAspect = currentSettings.aspectRatio,
                preferHiRes = allowHiResInMode
            )
            targetCaptureSize = photoSelection.size
            activePhotoCaptureSize = photoSelection.size
            activePhotoRequiresMaxResMode = photoSelection.requiresMaxResPixelMode &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        }

        val useEglPreviewScale = isVideoMode &&
            (currentSettings.mode == CameraMode.TIMELAPSE || (currentSettings.enableCinemaGpuVideo && !useHdr10))
        val maxPreviewLong = if (useEglPreviewScale) maxOf(1920, targetCaptureSize.width) else 1920
        val maxPreviewShort = if (useEglPreviewScale) maxOf(1080, targetCaptureSize.height) else 1080

        val previewSize = ResolutionSelector.choosePreviewSize(
            previewSizes = lens.previewSizes,
            targetSize = targetCaptureSize,
            maxLongEdge = maxPreviewLong,
            maxShortEdge = maxPreviewShort
        )
        activePreviewSize = previewSize

        // Acquire a guaranteed size-matched Surface (recreates SurfaceTexture whenever dimensions change!)
        val previewSurface = previewSurfaceFactory(previewSize.width, previewSize.height, lens.sensorOrientation)
        if (previewSurface == null || !previewSurface.isValid) return

        postMain {
            listener.onPreviewSizeChosen(previewSize, targetCaptureSize)
        }

        val outputSurfaces = mutableListOf<Surface>()
        outputSurfaces.add(previewSurface)

        if (!isVideoMode) {
            val maxJpegBuffers = if (activePhotoRequiresMaxResMode || targetCaptureSize.area > 30_000_000L) 2 else 6
            jpegReader = ImageReader.newInstance(
                targetCaptureSize.width,
                targetCaptureSize.height,
                ImageFormat.JPEG,
                maxJpegBuffers
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    handleJpegImageAvailable(image)
                }, handler)
            }
            outputSurfaces.add(jpegReader!!.surface)

            // Android 12+ MAXIMUM_RESOLUTION (108MP) CTS guarantees [PREVIEW, MAX_RES_JPEG] only — skip extra streams in MaxRes!
            if (!activePhotoRequiresMaxResMode &&
                currentSettings.enableRawDng && lens.supportsRawDng &&
                (currentSettings.mode == CameraMode.PHOTO || currentSettings.mode == CameraMode.PRO)
            ) {
                val map = activeCharacteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val rawSize = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
                if (rawSize != null) {
                    rawReader = ImageReader.newInstance(
                        rawSize.width,
                        rawSize.height,
                        ImageFormat.RAW_SENSOR,
                        2
                    ).apply {
                        setOnImageAvailableListener({ reader ->
                            val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                            handleRawImageAvailable(img)
                        }, handler)
                    }
                    outputSurfaces.add(rawReader!!.surface)
                }
            }

            // Lightweight YUV analyzer drives both Live AI Scene Detection & Live RGB Histogram
            if (!activePhotoRequiresMaxResMode && (currentSettings.enableHistogram || currentSettings.enableAiEngine)) {
                analyzerReader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                        processAnalyzerImage(img)
                    }, handler)
                }
                outputSurfaces.add(analyzerReader!!.surface)
            }
        } else if (currentSettings.enableHistogram && useEglPreviewScale) {
            // Enable live RGB Parade Histogram in EGL Cinema Video & Time-Lapse modes (falls back cleanly if HAL caps streams)
            analyzerReader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    processAnalyzerImage(img)
                }, handler)
            }
            outputSurfaces.add(analyzerReader!!.surface)
        }

        isHdr10VideoActive = false

        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (cameraDevice == null) {
                    session.close()
                    return
                }
                captureSession = session
                try {
                    val template = if (isVideoMode) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                    val builder = device.createCaptureRequest(template)
                    builder.addTarget(previewSurface)
                    analyzerReader?.surface?.let { builder.addTarget(it) }
                    previewRequestBuilder = builder
                    applyRepeatingPreviewRequest()
                    postMain {
                        listener.onCameraReady(
                            lens = lens,
                            activeVideoSize = if (isVideoMode) activeVideoSize else null,
                            activeVideoFps = activeVideoFpsRange.second,
                            isHdr10Active = useHdr10 && lens.supportsHdr10Video
                        )
                    }
                } catch (e: Exception) {
                    postMain { listener.onError("Preview start failed: ${e.message}") }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                // Automatic recovery if vendor HAL rejects API 31+ MAXIMUM_RESOLUTION 108MP session
                if (activePhotoRequiresMaxResMode && !forceStandardRes) {
                    activePhotoRequiresMaxResMode = false
                    postMain {
                        listener.onStatusMessage("Using ${lens.maxStandardPhotoSize.megapixels.roundToInt()}MP Native HAL High-Res")
                    }
                    createPreviewSessionInternal(useHdr10 = false, forceStandardRes = true)
                    return
                }
                // Retry without analyzer surface in case a lens caps concurrent stream count at 2
                if (analyzerReader != null) {
                    analyzerReader?.close()
                    analyzerReader = null
                    createMinimalSessionInternal(device, lens, previewSurface, isVideoMode, handler)
                } else {
                    postMain { listener.onError("Camera session configuration failed on this lens.") }
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val jpegSurf = jpegReader?.surface
                val configs = outputSurfaces.map { surface ->
                    OutputConfiguration(surface).apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && activePhotoRequiresMaxResMode) {
                            if (surface === jpegSurf) {
                                addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                            } else {
                                addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_DEFAULT)
                            }
                        }
                    }
                }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    configs,
                    { cmd -> handler.post(cmd) },
                    stateCallback
                )
                device.createCaptureSession(sessionConfig)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(outputSurfaces, stateCallback, handler)
            }
        } catch (e: Exception) {
            if (activePhotoRequiresMaxResMode && !forceStandardRes) {
                activePhotoRequiresMaxResMode = false
                createPreviewSessionInternal(useHdr10 = false, forceStandardRes = true)
            } else {
                postMain { listener.onError("Failed to create capture session: ${e.message}") }
            }
        }
    }

    private fun createMinimalSessionInternal(
        device: CameraDevice,
        lens: CameraLensInfo,
        previewSurface: Surface,
        isVideoMode: Boolean,
        handler: Handler
    ) {
        val minimalSurfaces = mutableListOf(previewSurface)
        jpegReader?.surface?.let { minimalSurfaces.add(it) }
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                try {
                    val builder = device.createCaptureRequest(
                        if (isVideoMode) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                    )
                    builder.addTarget(previewSurface)
                    previewRequestBuilder = builder
                    applyRepeatingPreviewRequest()
                    postMain {
                        listener.onCameraReady(
                            lens = lens,
                            activeVideoSize = if (isVideoMode) activeVideoSize else null,
                            activeVideoFps = activeVideoFpsRange.second,
                            isHdr10Active = false
                        )
                    }
                } catch (_: Exception) {
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                postMain { listener.onError("Unable to start preview on this lens.") }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cfgs = minimalSurfaces.map { OutputConfiguration(it) }
                device.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, cfgs, { handler.post(it) }, cb)
                )
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(minimalSurfaces, cb, handler)
            }
        } catch (_: Exception) {
        }
    }

    private fun applyRepeatingPreviewRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val lens = activeLens ?: return
        val handler = bgHandler ?: return

        applyCommonRequestParams(builder, lens, isStillCapture = false)
        try {
            session.setRepeatingRequest(builder.build(), previewCallback, handler)
        } catch (_: Exception) {
        }
    }

    private fun applyCommonRequestParams(
        builder: CaptureRequest.Builder,
        lens: CameraLensInfo,
        isStillCapture: Boolean
    ) {
        val s = currentSettings
        val isProManualExposure = s.mode == CameraMode.PRO &&
            lens.supportsManualSensor &&
            (s.manualIso != null || s.manualExposureNs != null)

        // Only engage MediaTek SCENE_MODE_HDR if user explicitly turned it on AND AI multi-frame is off
        val useHardwareSceneHdr = !isProManualExposure &&
            s.mode == CameraMode.PHOTO &&
            s.enableHardwareHdr &&
            !s.enableAiEngine &&
            lens.supportsHardwareHdr &&
            s.flashMode != FlashMode.ON &&
            s.flashMode != FlashMode.TORCH

        if (useHardwareSceneHdr) {
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
            builder.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_HDR)
        } else {
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        }

        if (isProManualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val isoRange = lens.isoRange
            val expRange = lens.exposureTimeRangeNs
            val targetIso = (s.manualIso ?: lastIso ?: 200).let {
                if (isoRange != null) it.coerceIn(isoRange.lower, isoRange.upper) else it
            }
            val targetExp = (s.manualExposureNs ?: lastExposureTimeNs ?: 16_666_666L).let {
                if (expRange != null) it.coerceIn(expRange.lower, expRange.upper) else it
            }
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExp)
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (s.flashMode == FlashMode.TORCH && lens.hasFlash) CaptureRequest.FLASH_MODE_TORCH
                else CaptureRequest.FLASH_MODE_OFF
            )
        } else {
            val aeMode = when {
                !lens.hasFlash || s.flashMode == FlashMode.OFF -> CaptureRequest.CONTROL_AE_MODE_ON
                s.flashMode == FlashMode.TORCH -> CaptureRequest.CONTROL_AE_MODE_ON
                s.flashMode == FlashMode.ON && isStillCapture -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                s.flashMode == FlashMode.AUTO && isStillCapture -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                else -> CaptureRequest.CONTROL_AE_MODE_ON
            }
            builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            if (lens.hasFlash && s.flashMode == FlashMode.TORCH) {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            } else if (aeMode == CaptureRequest.CONTROL_AE_MODE_ON) {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
            val clampedEv = s.exposureCompensation.coerceIn(lens.evRange.lower, lens.evRange.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, isAeAfLocked)
        }

        val isVideoLike = s.mode == CameraMode.VIDEO || s.mode == CameraMode.TIMELAPSE
        if (s.mode == CameraMode.PRO && lens.supportsManualFocus && s.manualFocusDistance != null) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                s.manualFocusDistance.coerceIn(0f, lens.minFocusDistance)
            )
        } else if (!isAeAfLocked) {
            val availAf = activeCharacteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            val afMode = when {
                isSuperMacroAssistActive && !isVideoLike && availAf.contains(CaptureRequest.CONTROL_AF_MODE_MACRO) ->
                    CaptureRequest.CONTROL_AF_MODE_MACRO
                isVideoLike -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        // When Manual Kelvin WB is set in Pro mode, lock hardware AWB to neutral DAYLIGHT so our calibrated Planckian Kelvin transform stays 100% consistent!
        val hwAwb = if (s.manualKelvinWb != null) CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT else s.whiteBalance.awbMode
        builder.set(CaptureRequest.CONTROL_AWB_MODE, hwAwb)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lens.supportsZoomRatio) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoomRatio.coerceIn(lens.minZoom, lens.maxZoom))
        } else {
            val activeArray = activeCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (activeArray != null) {
                val crop = FocusCoordinateMapper.computeZoomCropRegion(
                    SensorRect(activeArray.left, activeArray.top, activeArray.right, activeArray.bottom),
                    currentZoomRatio
                )
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(crop.left, crop.top, crop.right, crop.bottom))
            }
        }

        if (isVideoLike) {
            builder.set(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(activeVideoFpsRange.first, activeVideoFpsRange.second)
            )
        }

        if (s.enableStabilization) {
            if (lens.supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }
            if (isVideoLike) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && lens.supportsPreviewStabilization) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    )
                } else if (lens.supportsEis) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    )
                }
            }
        } else {
            if (lens.supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
            }
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        // Eliminate 50Hz/60Hz indoor LED/fluorescent rolling flicker bands in video & photos
        setIfSupported(
            builder,
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO,
            lens.antibandingModes
        )
        // Eliminate purple/green chromatic aberration borders along high-contrast edges
        setIfSupported(
            builder,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY,
            lens.aberrationModes
        )
        setIfSupported(builder, CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY, lens.shadingModes)
        setIfSupported(builder, CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY, lens.hotPixelModes)

        if (isStillCapture) {
            // CRITICAL ANTI-HALO FIX: Disable harsh MediaTek ISP edge ringing ("border sharp")!
            val disablePhotoEdge = s.sharpnessProfile.disableIspEdgeInPhoto &&
                (s.enableAiEngine || s.mode == CameraMode.HDR_PLUS || s.mode == CameraMode.NIGHT ||
                    s.mode == CameraMode.PORTRAIT || s.mode == CameraMode.LONG_EXP)
            val targetPhotoEdge = when {
                disablePhotoEdge && lens.edgeModes.contains(CaptureRequest.EDGE_MODE_OFF) ->
                    CaptureRequest.EDGE_MODE_OFF
                lens.edgeModes.contains(CaptureRequest.EDGE_MODE_FAST) ->
                    CaptureRequest.EDGE_MODE_FAST
                else -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
            }
            setIfSupported(builder, CaptureRequest.EDGE_MODE, targetPhotoEdge, lens.edgeModes)
            setIfSupported(
                builder,
                CaptureRequest.NOISE_REDUCTION_MODE,
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                lens.noiseReductionModes
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                setIfSupported(
                    builder,
                    CaptureRequest.DISTORTION_CORRECTION_MODE,
                    CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY,
                    lens.distortionCorrectionModes
                )
            }
        } else {
            // CRITICAL VIDEO ANTI-HALO FIX: Disable MediaTek ISP digital edge outlining in Video/Preview!
            val targetVideoEdge = when {
                s.sharpnessProfile.disableIspEdgeInVideo && lens.edgeModes.contains(CaptureRequest.EDGE_MODE_OFF) ->
                    CaptureRequest.EDGE_MODE_OFF
                lens.edgeModes.contains(CaptureRequest.EDGE_MODE_ZERO_SHUTTER_LAG) ->
                    CaptureRequest.EDGE_MODE_ZERO_SHUTTER_LAG
                else -> CaptureRequest.EDGE_MODE_FAST
            }
            setIfSupported(builder, CaptureRequest.EDGE_MODE, targetVideoEdge, lens.edgeModes)
            setIfSupported(
                builder,
                CaptureRequest.NOISE_REDUCTION_MODE,
                CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                lens.noiseReductionModes
            )
        }
    }

    private fun setIfSupported(
        builder: CaptureRequest.Builder,
        key: CaptureRequest.Key<Int>,
        value: Int,
        supported: IntArray
    ) {
        if (supported.contains(value)) {
            builder.set(key, value)
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // PHOTO, PORTRAIT, LONG EXPOSURE & AEB BRACKET CAPTURE
    // ═══════════════════════════════════════════════════════════════

    fun capturePhoto() {
        val handler = bgHandler ?: return
        handler.post {
            if (isLongExposureActive) {
                stopLongExposureEarly()
                return@post
            }
            if (isRecording || !isCapturing.compareAndSet(false, true)) return@post
            waitForAfConvergenceThenCapture(handler, attemptsLeft = 6)
        }
    }

    fun stopLongExposureEarly() {
        if (!isLongExposureActive) return
        longExpStopRequested.set(true)
        longExpNextFrameRunnable?.let { bgHandler?.removeCallbacks(it) }
        longExpNextFrameRunnable = null
        finalizeLongExposureCapture()
    }

    private fun waitForAfConvergenceThenCapture(handler: Handler, attemptsLeft: Int) {
        val isManualFocus = currentSettings.mode == CameraMode.PRO && currentSettings.manualFocusDistance != null
        val isScanning = lastAfState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN ||
            lastAfState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN

        if (!isManualFocus && isScanning && attemptsLeft > 0) {
            handler.postDelayed({ waitForAfConvergenceThenCapture(handler, attemptsLeft - 1) }, 55L)
            return
        }
        dispatchPhotoCapture(handler)
    }

    private fun dispatchPhotoCapture(handler: Handler) {
        val device = cameraDevice
        val session = captureSession
        val lens = activeLens
        val reader = jpegReader
        if (device == null || session == null || lens == null || reader == null) {
            isCapturing.set(false)
            return
        }

        val mode = currentSettings.mode
        val jpegOrientation = ResolutionSelector.computeJpegOrientation(
            sensorOrientation = lens.sensorOrientation,
            deviceOrientationDegrees = deviceOrientationDegrees,
            isFrontFacing = lens.isFrontFacing
        )

        collectedJpegFrames.clear()
        pendingBurstMode = mode
        pendingMultiFramePhoto = false
        pendingSaveEachAebBracket = false
        pendingBurstMeta = PhotoExifInfo(
            orientationDegrees = jpegOrientation,
            iso = currentSettings.manualIso ?: lastIso,
            exposureTimeNs = currentSettings.manualExposureNs ?: lastExposureTimeNs,
            aperture = if (mode == CameraMode.PORTRAIT) currentSettings.portraitAperture else lens.aperture,
            focalLengthMm = lens.focalLengthMm,
            modeTag = "${mode.label}_${currentSettings.photoFilter.shortBadge}"
        )

        postMain { listener.onCaptureStarted(mode) }

        val useAebBracketing = mode == CameraMode.PRO && currentSettings.aebMode != AebMode.OFF
        val useSmartMultiFramePhoto = (mode == CameraMode.PHOTO || mode == CameraMode.PORTRAIT) &&
            currentSettings.enableAiEngine &&
            currentSettings.enableMultiFramePhoto &&
            !currentSettings.enableHiResPhoto &&
            !currentSettings.enableRawDng &&
            currentSettings.flashMode != FlashMode.ON

        when {
            mode == CameraMode.LONG_EXP -> startLongExposureCapture(device, session, lens, reader, jpegOrientation, handler)
            mode == CameraMode.HDR_PLUS -> executeHdrPlusCapture(device, session, lens, reader, jpegOrientation, handler)
            mode == CameraMode.NIGHT -> executeNightBurstCapture(device, session, lens, reader, jpegOrientation, handler)
            useAebBracketing -> executeAebBracketCapture(device, session, lens, reader, jpegOrientation, handler)
            useSmartMultiFramePhoto -> executeSmartPhotoBurstCapture(device, session, lens, reader, jpegOrientation, handler)
            else -> executeSinglePhotoCapture(device, session, lens, reader, jpegOrientation, handler)
        }
    }

    /**
     * Rapid 3-frame Zero-Shutter-Lag burst for default AI Photo mode.
     * Combines Hardware HQ Denoise + EDGE_MODE_OFF + 3-frame alignment stack + OpenCV Silky Engine!
     */
    private fun executeSmartPhotoBurstCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        lens: CameraLensInfo,
        reader: ImageReader,
        jpegOrientation: Int,
        handler: Handler
    ) {
        pendingMultiFramePhoto = true
        pendingBurstTargetCount = 3
        scheduleBurstTimeout(4800L)
        postMain { listener.onProcessingStateChanged(true, "AI Silky Burst...") }

        try {
            val useHqNoiseReduction = currentSettings.smoothnessLevel != SmoothnessLevel.OFF
            val requests = (0 until 3).map {
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    applyCommonRequestParams(this, lens, isStillCapture = true)
                    if (!useHqNoiseReduction && lens.noiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                    }
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                }.build()
            }
            session.captureBurst(requests, null, handler)
        } catch (e: Exception) {
            pendingMultiFramePhoto = false
            executeSinglePhotoCapture(device, session, lens, reader, jpegOrientation, handler)
        }
    }

    private fun executeSinglePhotoCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        lens: CameraLensInfo,
        reader: ImageReader,
        jpegOrientation: Int,
        handler: Handler
    ) {
        val isHiResCapture = currentSettings.enableHiResPhoto &&
            (currentSettings.mode == CameraMode.PHOTO || currentSettings.mode == CameraMode.PRO)
        pendingBurstTargetCount = 1
        scheduleBurstTimeout(if (isHiResCapture || activePhotoRequiresMaxResMode) 9000L else 4200L)
        if (isHiResCapture) {
            val mp = activePhotoCaptureSize.megapixels.roundToInt().coerceAtLeast(1)
            postMain { listener.onProcessingStateChanged(true, "Capturing ${mp}MP Ultra-HD...") }
        }

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(reader.surface)
            val captureRaw = !activePhotoRequiresMaxResMode &&
                currentSettings.enableRawDng && rawReader != null && lens.supportsRawDng
            if (captureRaw) {
                builder.addTarget(rawReader!!.surface)
            }
            applyCommonRequestParams(builder, lens, isStillCapture = true)
            if (activePhotoRequiresMaxResMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.set(
                    CaptureRequest.SENSOR_PIXEL_MODE,
                    CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
                )
                if (!lens.supportsZoomRatio) {
                    val maxArray = activeCharacteristics?.get(
                        CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION
                    )
                    if (maxArray != null) {
                        val crop = FocusCoordinateMapper.computeZoomCropRegion(
                            SensorRect(maxArray.left, maxArray.top, maxArray.right, maxArray.bottom),
                            currentZoomRatio
                        )
                        builder.set(
                            CaptureRequest.SCALER_CROP_REGION,
                            Rect(crop.left, crop.top, crop.right, crop.bottom)
                        )
                    }
                }
            }
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            builder.set(CaptureRequest.JPEG_QUALITY, 100.toByte())

            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (captureRaw) {
                            pendingRawResult = result
                            trySavePendingRawDng()
                        }
                    }

                    override fun onCaptureFailed(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        cancelBurstTimeout()
                        isCapturing.set(false)
                        postMain {
                            listener.onProcessingStateChanged(false, null)
                            listener.onError("Capture failed — please try again")
                        }
                    }
                },
                handler
            )
        } catch (e: Exception) {
            cancelBurstTimeout()
            isCapturing.set(false)
            postMain {
                listener.onProcessingStateChanged(false, null)
                listener.onError("Capture error: ${e.message}")
            }
        }
    }

    private fun executeHdrPlusCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        lens: CameraLensInfo,
        reader: ImageReader,
        jpegOrientation: Int,
        handler: Handler
    ) {
        pendingBurstTargetCount = 3
        scheduleBurstTimeout(5500L)
        postMain { listener.onProcessingStateChanged(true, "Capturing 3-Frame HDR+...") }

        val baseExp = lastExposureTimeNs
        val baseIso = lastIso
        val expRange = lens.exposureTimeRangeNs
        val isoRange = lens.isoRange

        if (lens.supportsManualSensor && baseExp != null && baseIso != null && expRange != null && isoRange != null) {
            try {
                val underExp = (baseExp / 4L).coerceIn(expRange.lower, expRange.upper)
                val underIso = baseIso.coerceIn(isoRange.lower, isoRange.upper)
                val midExp = baseExp.coerceIn(expRange.lower, expRange.upper)
                val midIso = baseIso.coerceIn(isoRange.lower, isoRange.upper)
                val maxHandheldExp = 66_666_666L.coerceIn(expRange.lower, expRange.upper)
                val desiredOverExp = baseExp * 4L
                val overExp = desiredOverExp.coerceAtMost(maxHandheldExp).coerceIn(expRange.lower, expRange.upper)
                val remainingGain = (desiredOverExp.toDouble() / overExp.coerceAtLeast(1L).toDouble()).coerceIn(1.0, 2.5)
                val overIso = (baseIso * remainingGain).toInt().coerceIn(isoRange.lower, isoRange.upper)

                val brackets = listOf(Pair(underExp, underIso), Pair(midExp, midIso), Pair(overExp, overIso))
                val requests = brackets.map { (exp, iso) ->
                    device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        applyCommonRequestParams(this, lens, isStillCapture = true)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                        set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                    }.build()
                }
                session.captureBurst(requests, null, handler)
                return
            } catch (_: Exception) {
            }
        }

        val stepsFor2Ev = (2.0f / lens.evStep.coerceAtLeast(0.1f)).toInt().coerceAtLeast(2)
        val evSteps = listOf(
            (currentSettings.exposureCompensation - stepsFor2Ev).coerceIn(lens.evRange.lower, lens.evRange.upper),
            currentSettings.exposureCompensation.coerceIn(lens.evRange.lower, lens.evRange.upper),
            (currentSettings.exposureCompensation + stepsFor2Ev).coerceIn(lens.evRange.lower, lens.evRange.upper)
        )

        fun captureBracketIndex(idx: Int) {
            if (idx >= evSteps.size || captureSession == null || cameraDevice == null) {
                applyRepeatingPreviewRequest()
                return
            }
            val ev = evSteps[idx]
            try {
                previewRequestBuilder?.let { pb ->
                    pb.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                    session.setRepeatingRequest(pb.build(), previewCallback, handler)
                }
            } catch (_: Exception) {
            }
            handler.postDelayed({
                try {
                    val still = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        applyCommonRequestParams(this, lens, isStillCapture = true)
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                    }
                    session.capture(still.build(), null, handler)
                } catch (_: Exception) {
                }
                if (idx + 1 < evSteps.size) {
                    captureBracketIndex(idx + 1)
                } else {
                    handler.postDelayed({ applyRepeatingPreviewRequest() }, 180L)
                }
            }, 220L)
        }
        captureBracketIndex(0)
    }

    private fun executeNightBurstCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        lens: CameraLensInfo,
        reader: ImageReader,
        jpegOrientation: Int,
        handler: Handler
    ) {
        val frameCount = 4
        pendingBurstTargetCount = frameCount
        scheduleBurstTimeout(6500L)
        postMain { listener.onProcessingStateChanged(true, "Capturing 4-Frame Night Stack...") }

        try {
            val useHqNoiseReduction = currentSettings.smoothnessLevel != SmoothnessLevel.OFF
            val requests = (0 until frameCount).map {
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    applyCommonRequestParams(this, lens, isStillCapture = true)
                    if (!useHqNoiseReduction && lens.noiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                    }
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                }.build()
            }
            session.captureBurst(requests, null, handler)
        } catch (e: Exception) {
            cancelBurstTimeout()
            isCapturing.set(false)
            postMain {
                listener.onProcessingStateChanged(false, null)
                listener.onError("Night burst error: ${e.message}")
            }
        }
    }

    /**
     * Auto Exposure Bracketing (AEB) for Pro mode:
     * Captures 3 (-1.5, 0, +1.5 EV) or 5 (-2, -1, 0, +1, +2 EV) separate exposures and saves each
     * frame individually to Gallery for desktop Lightroom/HDR workflows!
     */
    private fun executeAebBracketCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        lens: CameraLensInfo,
        reader: ImageReader,
        jpegOrientation: Int,
        handler: Handler
    ) {
        val aeb = currentSettings.aebMode
        val count = aeb.frameCount
        pendingSaveEachAebBracket = true
        pendingBurstTargetCount = count
        scheduleBurstTimeout(9500L)
        postMain { listener.onProcessingStateChanged(true, "Capturing ${aeb.label} AEB...") }

        val evOffsets = if (count == 5) listOf(-2.0f, -1.0f, 0.0f, 1.0f, 2.0f) else listOf(-1.5f, 0.0f, 1.5f)
        val baseExp = lastExposureTimeNs
        val baseIso = lastIso
        val expRange = lens.exposureTimeRangeNs
        val isoRange = lens.isoRange

        if (lens.supportsManualSensor && baseExp != null && baseIso != null && expRange != null && isoRange != null) {
            try {
                val requests = evOffsets.map { evDelta ->
                    val mul = 2.0.pow(evDelta.toDouble())
                    val targetExp = (baseExp * mul).toLong().coerceIn(expRange.lower, expRange.upper)
                    val remaining = ((baseExp * mul) / targetExp.coerceAtLeast(1L).toDouble()).coerceIn(0.5, 3.0)
                    val targetIso = (baseIso * remaining).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
                    device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        applyCommonRequestParams(this, lens, isStillCapture = true)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExp)
                        set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                    }.build()
                }
                session.captureBurst(requests, null, handler)
                return
            } catch (_: Exception) {
            }
        }

        // AE EV-compensation fallback when manual sensor isn't exposed
        val stepSize = lens.evStep.coerceAtLeast(0.1f)
        val evSteps = evOffsets.map { delta ->
            (currentSettings.exposureCompensation + (delta / stepSize).roundToInt())
                .coerceIn(lens.evRange.lower, lens.evRange.upper)
        }
        fun shootAebIdx(idx: Int) {
            if (idx >= evSteps.size || captureSession == null || cameraDevice == null) {
                applyRepeatingPreviewRequest()
                return
            }
            val ev = evSteps[idx]
            try {
                previewRequestBuilder?.let { pb ->
                    pb.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                    session.setRepeatingRequest(pb.build(), previewCallback, handler)
                }
            } catch (_: Exception) {
            }
            handler.postDelayed({
                try {
                    val still = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        applyCommonRequestParams(this, lens, isStillCapture = true)
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                    }
                    session.capture(still.build(), null, handler)
                } catch (_: Exception) {
                }
                if (idx + 1 < evSteps.size) shootAebIdx(idx + 1)
                else handler.postDelayed({ applyRepeatingPreviewRequest() }, 180L)
            }, 220L)
        }
        shootAebIdx(0)
    }

    /**
     * Computational Streaming Long Exposure (Silky Water / Motion Blur & Night Light Trails):
     * Captures a continuous cadence of full-quality frames directly into an O(1)-RAM accumulator!
     */
    private fun startLongExposureCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        lens: CameraLensInfo,
        reader: ImageReader,
        jpegOrientation: Int,
        handler: Handler
    ) {
        val style = currentSettings.longExpStyle
        val totalSec = currentSettings.longExpDuration.seconds
        synchronized(longExpLock) {
            longExpAccumulator = LongExposureAccumulator(style)
            longExpFirstFrameRaw = null
        }
        longExpStartMs = System.currentTimeMillis()
        longExpTargetDurationMs = totalSec * 1000L
        longExpExifMeta = pendingBurstMeta.copy(modeTag = "LONGEXP_${style.shortBadge}_${totalSec}S")
        longExpStopRequested.set(false)
        isLongExposureActive = true

        postMain {
            listener.onLongExposureProgress(true, 0, 0f, totalSec)
            listener.onProcessingStateChanged(true, "${style.label}: 0.0s / ${totalSec}s (Tap Shutter to Finish)")
        }

        fun triggerNextLongExpFrame() {
            if (!isLongExposureActive || longExpStopRequested.get() || captureSession == null || cameraDevice == null) {
                return
            }
            val elapsedMs = System.currentTimeMillis() - longExpStartMs
            if (elapsedMs >= longExpTargetDurationMs) {
                finalizeLongExposureCapture()
                return
            }
            try {
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    applyCommonRequestParams(this, lens, isStillCapture = true)
                    if (lens.noiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                    }
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                }.build()
                session.capture(req, null, handler)
            } catch (_: Exception) {
                finalizeLongExposureCapture()
                return
            }

            val nextRunnable = Runnable { triggerNextLongExpFrame() }
            longExpNextFrameRunnable = nextRunnable
            handler.postDelayed(nextRunnable, 270L)
        }

        triggerNextLongExpFrame()
    }

    private fun finalizeLongExposureCapture() {
        if (!isLongExposureActive) return
        isLongExposureActive = false
        longExpNextFrameRunnable?.let { bgHandler?.removeCallbacks(it) }
        longExpNextFrameRunnable = null
        isCapturing.set(false)

        val s = currentSettings
        val lensSnapshot = activeLens
        val exif = longExpExifMeta
        val totalSec = s.longExpDuration.seconds
        val mirror = (lensSnapshot?.isFrontFacing == true) && s.mirrorFrontCamera
        val filterIntensity = s.filterIntensity / 100f

        postMain {
            listener.onLongExposureProgress(false, 0, 0f, totalSec)
            listener.onProcessingStateChanged(true, "Developing ${s.longExpStyle.label}...")
        }

        processingExecutor.execute {
            try {
                val mergedJpeg: ByteArray?
                val rawFirst: ByteArray?
                val count: Int
                synchronized(longExpLock) {
                    val acc = longExpAccumulator
                    count = acc?.frameCount ?: 0
                    mergedJpeg = acc?.buildOutputJpeg(jpegQuality = 100)
                    rawFirst = longExpFirstFrameRaw
                    acc?.reset()
                    longExpAccumulator = null
                    longExpFirstFrameRaw = null
                }

                if (mergedJpeg == null || rawFirst == null || count == 0) {
                    postMain {
                        listener.onProcessingStateChanged(false, null)
                        listener.onError("Long exposure ended before capturing frames.")
                    }
                    return@execute
                }

                val sourceExifOrientation = com.notecam.pro.processing.JpegOrientationHelper.readExifOrientation(rawFirst)
                val rawBounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(rawFirst, 0, rawFirst.size, rawBounds)
                val rotationDegrees = com.notecam.pro.processing.JpegOrientationHelper.resolveRotationDegrees(
                    sourceExifOrientation = sourceExifOrientation,
                    rawWidth = rawBounds.outWidth,
                    rawHeight = rawBounds.outHeight,
                    requestedJpegOrientation = exif.orientationDegrees
                )

                val activeLut = CubeLutEngine.resolveLutById(context, s.activeLutId)
                val (finalBytes, _) = AiPhotoEngine.enhanceJpeg(
                    jpegBytes = mergedJpeg,
                    rotationDegrees = rotationDegrees,
                    mirrorHorizontally = mirror,
                    targetAspect = s.aspectRatio,
                    enableAi = s.enableAiEngine,
                    aiStrength = s.aiStrength,
                    sharpnessProfile = s.sharpnessProfile,
                    smoothnessLevel = s.smoothnessLevel,
                    filter = s.photoFilter,
                    filterIntensity = filterIntensity,
                    jpegQuality = s.jpegQuality,
                    preserveFullResolution = false,
                    proColorGrade = s.effectiveColorGrade(),
                    cubeLut = activeLut,
                    lutIntensity = s.lutIntensity / 100f,
                    watermarkStyle = s.watermarkStyle,
                    exifInfo = exif
                )

                val uri = MediaStoreSaver.saveUprightJpeg(
                    context = context,
                    uprightJpegBytes = finalBytes,
                    suffix = "_LONGEXP",
                    exifInfo = exif
                )
                postMain {
                    listener.onProcessingStateChanged(false, null)
                    if (uri != null) {
                        listener.onMediaSaved(uri, isVideo = false, summary = "${s.longExpStyle.label} (${count}F) Saved")
                    } else {
                        listener.onError("Could not save long exposure photo.")
                    }
                }
            } catch (e: Exception) {
                postMain {
                    listener.onProcessingStateChanged(false, null)
                    listener.onError("Long exposure error: ${e.message}")
                }
            }
        }
    }

    private fun cancelLongExposureInternal() {
        isLongExposureActive = false
        longExpStopRequested.set(true)
        longExpNextFrameRunnable?.let { bgHandler?.removeCallbacks(it) }
        longExpNextFrameRunnable = null
        synchronized(longExpLock) {
            longExpAccumulator?.reset()
            longExpAccumulator = null
            longExpFirstFrameRaw = null
        }
        postMain { listener.onLongExposureProgress(false, 0, 0f, currentSettings.longExpDuration.seconds) }
    }

    private fun handleJpegImageAvailable(image: Image) {
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } finally {
            image.close()
        }

        if (isLongExposureActive) {
            val totalSec = currentSettings.longExpDuration.seconds
            val styleLabel = currentSettings.longExpStyle.label
            processingExecutor.execute {
                val frameCount: Int
                synchronized(longExpLock) {
                    val acc = longExpAccumulator ?: return@execute
                    if (longExpFirstFrameRaw == null) longExpFirstFrameRaw = bytes
                    acc.addJpegFrame(bytes)
                    frameCount = acc.frameCount
                }
                val elapsedSec = ((System.currentTimeMillis() - longExpStartMs) / 1000f).coerceAtMost(totalSec.toFloat())
                postMain {
                    if (isLongExposureActive) {
                        listener.onLongExposureProgress(true, frameCount, elapsedSec, totalSec)
                        listener.onProcessingStateChanged(
                            true,
                            String.format(java.util.Locale.US, "%s: %.1fs / %ds · %dF", styleLabel, elapsedSec, totalSec, frameCount)
                        )
                    }
                }
            }
            return
        }

        if (!isCapturing.get()) return
        collectedJpegFrames.add(bytes)

        if (collectedJpegFrames.size >= pendingBurstTargetCount) {
            finalizeCollectedBurst()
        }
    }

    private fun finalizeCollectedBurst() {
        cancelBurstTimeout()
        val frames = collectedJpegFrames.toList()
        collectedJpegFrames.clear()

        val mode = pendingBurstMode
        val wasMultiFramePhoto = pendingMultiFramePhoto
        val saveEachAeb = pendingSaveEachAebBracket
        val exif = pendingBurstMeta
        val s = currentSettings
        val lensSnapshot = activeLens
        val captureDimsSnapshot = activePhotoCaptureSize
        val tapX = lastTapNormX
        val tapY = lastTapNormY
        isCapturing.set(false)

        if (frames.isEmpty()) {
            postMain { listener.onProcessingStateChanged(false, null) }
            return
        }

        val mirror = (lensSnapshot?.isFrontFacing == true) && s.mirrorFrontCamera
        val filterIntensity = s.filterIntensity / 100f
        val preserveFullRes = s.enableHiResPhoto && (mode == CameraMode.PHOTO || mode == CameraMode.PRO) && !saveEachAeb

        processingExecutor.execute {
            try {
                // CRITICAL: Read EXIF orientation & raw dimensions from the original Camera2 JPEG
                // BEFORE any Bitmap merge/compression strips EXIF (fixes Xiaomi MediaTek double-rotation!).
                val rawFirst = frames.first()
                val sourceExifOrientation = com.notecam.pro.processing.JpegOrientationHelper.readExifOrientation(rawFirst)
                val rawBounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(rawFirst, 0, rawFirst.size, rawBounds)
                val rotationDegrees = com.notecam.pro.processing.JpegOrientationHelper.resolveRotationDegrees(
                    sourceExifOrientation = sourceExifOrientation,
                    rawWidth = rawBounds.outWidth,
                    rawHeight = rawBounds.outHeight,
                    requestedJpegOrientation = exif.orientationDegrees
                )

                val activeLut = CubeLutEngine.resolveLutById(context, s.activeLutId)
                val colorGrade = s.effectiveColorGrade()
                val lutWeight = s.lutIntensity / 100f

                // PRO AEB BRACKETING PATH: save each exposure bracket individually!
                if (saveEachAeb && frames.size >= 2) {
                    var lastUri: Uri? = null
                    var savedCount = 0
                    frames.forEachIndexed { idx, frameBytes ->
                        postMain {
                            listener.onProcessingStateChanged(true, "Saving AEB Bracket ${idx + 1}/${frames.size}...")
                        }
                        val (bracketOut, _) = AiPhotoEngine.enhanceJpeg(
                            jpegBytes = frameBytes,
                            rotationDegrees = rotationDegrees,
                            mirrorHorizontally = mirror,
                            targetAspect = s.aspectRatio,
                            enableAi = false,
                            aiStrength = s.aiStrength,
                            sharpnessProfile = s.sharpnessProfile,
                            smoothnessLevel = s.smoothnessLevel,
                            filter = s.photoFilter,
                            filterIntensity = filterIntensity,
                            jpegQuality = s.jpegQuality,
                            preserveFullResolution = false,
                            proColorGrade = colorGrade,
                            cubeLut = activeLut,
                            lutIntensity = lutWeight,
                            watermarkStyle = s.watermarkStyle,
                            exifInfo = exif.copy(modeTag = "PRO_AEB_${idx + 1}")
                        )
                        val u = MediaStoreSaver.saveUprightJpeg(
                            context = context,
                            uprightJpegBytes = bracketOut,
                            suffix = "_AEB${idx + 1}",
                            exifInfo = exif.copy(modeTag = "PRO_AEB_${idx + 1}")
                        )
                        if (u != null) {
                            lastUri = u
                            savedCount++
                        }
                    }
                    postMain {
                        listener.onProcessingStateChanged(false, null)
                        val finalUri = lastUri
                        if (finalUri != null) {
                            listener.onMediaSaved(finalUri, isVideo = false, summary = "Saved $savedCount AEB Brackets (${s.aebMode.label})")
                        } else {
                            listener.onError("Could not save AEB brackets.")
                        }
                    }
                    return@execute
                }

                // Step 1: Multi-frame merge (Noise elimination / Dynamic Range Fusion)
                val baseMergedBytes: ByteArray
                val suffix: String
                when {
                    mode == CameraMode.HDR_PLUS && frames.size >= 3 -> {
                        postMain { listener.onProcessingStateChanged(true, "OpenCV Align + Mertens HDR+...") }
                        baseMergedBytes = HdrFusionProcessor.fuseJpegBrackets(
                            underBytes = frames[0],
                            midBytes = frames[1],
                            overBytes = frames[2],
                            jpegQuality = 100
                        )
                        suffix = "_HDR"
                    }
                    mode == CameraMode.NIGHT && frames.size >= 2 -> {
                        postMain { listener.onProcessingStateChanged(true, "OpenCV 4-Frame Silky Night...") }
                        baseMergedBytes = NightStackProcessor.stackJpegBurst(
                            frames = frames,
                            jpegQuality = 100,
                            shadowLiftStrength = 0.22f
                        )
                        suffix = "_NIGHT"
                    }
                    mode == CameraMode.PORTRAIT -> {
                        val apStr = String.format(java.util.Locale.US, "f/%.1f", s.portraitAperture)
                        postMain { listener.onProcessingStateChanged(true, "AI Portrait Bokeh ($apStr)...") }
                        baseMergedBytes = if (wasMultiFramePhoto && frames.size >= 2) {
                            NightStackProcessor.stackJpegBurst(frames, jpegQuality = 100, shadowLiftStrength = 0f)
                        } else {
                            frames.last()
                        }
                        suffix = "_PORTRAIT"
                    }
                    wasMultiFramePhoto && frames.size >= 2 -> {
                        postMain { listener.onProcessingStateChanged(true, "Silky Photonic (${s.photoFilter.displayName})...") }
                        baseMergedBytes = NightStackProcessor.stackJpegBurst(
                            frames = frames,
                            jpegQuality = 100,
                            shadowLiftStrength = 0f
                        )
                        suffix = if (s.photoFilter != PhotoStyleFilter.ORIGINAL) "_${s.photoFilter.shortBadge.replace(" ", "")}" else "_AI"
                    }
                    else -> {
                        val mp = captureDimsSnapshot.megapixels.roundToInt().coerceAtLeast(1)
                        if (preserveFullRes) {
                            postMain { listener.onProcessingStateChanged(true, "Processing ${mp}MP Silky Ultra-HD...") }
                        } else if (s.enableAiEngine || s.photoFilter != PhotoStyleFilter.ORIGINAL || s.smoothnessLevel != SmoothnessLevel.OFF || activeLut != null) {
                            postMain { listener.onProcessingStateChanged(true, "Silky ${s.photoFilter.displayName}...") }
                        }
                        baseMergedBytes = frames.last()
                        suffix = when {
                            preserveFullRes -> "_${mp}MP"
                            mode == CameraMode.PRO -> "_PRO"
                            else -> ""
                        }
                    }
                }

                // Step 2: Single-pass Upright Rotation + Mirror + Aspect Crop + Portrait Bokeh + Silky Photonic + LUT + Watermark
                val (finalBytes, detectedScene) = AiPhotoEngine.enhanceJpeg(
                    jpegBytes = baseMergedBytes,
                    rotationDegrees = rotationDegrees,
                    mirrorHorizontally = mirror,
                    targetAspect = s.aspectRatio,
                    enableAi = s.enableAiEngine,
                    aiStrength = s.aiStrength,
                    sharpnessProfile = s.sharpnessProfile,
                    smoothnessLevel = s.smoothnessLevel,
                    filter = s.photoFilter,
                    filterIntensity = filterIntensity,
                    jpegQuality = s.jpegQuality,
                    preserveFullResolution = preserveFullRes,
                    proColorGrade = colorGrade,
                    cubeLut = activeLut,
                    lutIntensity = lutWeight,
                    portraitAperture = if (mode == CameraMode.PORTRAIT) s.portraitAperture else null,
                    portraitFocusX = tapX,
                    portraitFocusY = tapY,
                    watermarkStyle = s.watermarkStyle,
                    exifInfo = exif
                )

                val outBounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(finalBytes, 0, finalBytes.size, outBounds)
                val savedMp = if (outBounds.outWidth > 0 && outBounds.outHeight > 0) {
                    ((outBounds.outWidth.toLong() * outBounds.outHeight.toLong()) / 1_000_000.0).roundToInt()
                } else {
                    0
                }

                val label = buildString {
                    when {
                        mode == CameraMode.PORTRAIT -> append(String.format(java.util.Locale.US, "Portrait f/%.1f · ", s.portraitAperture))
                        preserveFullRes && savedMp >= 16 -> append("${savedMp}MP · ")
                        s.enableAiEngine -> append("${detectedScene.badge} · ")
                    }
                    if (activeLut != null) append("${activeLut.title} · ")
                    append(s.photoFilter.displayName)
                    append(" Saved")
                }

                val uri = MediaStoreSaver.saveUprightJpeg(
                    context = context,
                    uprightJpegBytes = finalBytes,
                    suffix = suffix,
                    exifInfo = exif
                )

                postMain {
                    listener.onProcessingStateChanged(false, null)
                    if (uri != null) {
                        listener.onMediaSaved(uri, isVideo = false, summary = label)
                    } else {
                        listener.onError("Could not save photo to Gallery.")
                    }
                }
            } catch (e: Exception) {
                postMain {
                    listener.onProcessingStateChanged(false, null)
                    listener.onError("Processing error: ${e.message}")
                }
            }
        }
    }

    private fun handleRawImageAvailable(image: Image) {
        pendingRawImage?.close()
        pendingRawImage = image
        trySavePendingRawDng()
    }

    private fun trySavePendingRawDng() {
        val rawImg = pendingRawImage ?: return
        val rawRes = pendingRawResult ?: return
        val chars = activeCharacteristics ?: return
        pendingRawImage = null
        pendingRawResult = null

        processingExecutor.execute {
            try {
                DngCreator(chars, rawRes).use { dngCreator ->
                    MediaStoreSaver.saveRawDng(context) { os ->
                        dngCreator.writeImage(os, rawImg)
                    }
                }
                postMain { listener.onStatusMessage("RAW DNG saved alongside JPEG") }
            } catch (_: Exception) {
            } finally {
                rawImg.close()
            }
        }
    }

    private fun scheduleBurstTimeout(timeoutMs: Long) {
        cancelBurstTimeout()
        val runnable = Runnable {
            if (isCapturing.get()) {
                finalizeCollectedBurst()
            }
        }
        burstTimeoutRunnable = runnable
        bgHandler?.postDelayed(runnable, timeoutMs)
    }

    private fun cancelBurstTimeout() {
        burstTimeoutRunnable?.let { bgHandler?.removeCallbacks(it) }
        burstTimeoutRunnable = null
    }

    // ═══════════════════════════════════════════════════════════════
    // VIDEO RECORDING (EGL14 ZERO-STRETCH CINEMA GPU + DIRECT HLG10/4K)
    // ═══════════════════════════════════════════════════════════════

    fun startVideoRecording() {
        val handler = bgHandler ?: return
        handler.post {
            if (isRecording) return@post
            val device = cameraDevice ?: return@post
            val lens = activeLens ?: return@post

            val isTimeLapse = currentSettings.mode == CameraMode.TIMELAPSE
            val useHdr10 = !isTimeLapse && shouldUseHdr10ForVideo()
            val canUseEglCinema = videoEncoderBridge != null &&
                (isTimeLapse || currentSettings.enableCinemaGpuVideo) &&
                !useHdr10 &&
                captureSession != null &&
                activePreviewSize.width >= activeVideoSize.width &&
                activePreviewSize.height >= activeVideoSize.height

            if (canUseEglCinema) {
                if (startEglCinemaRecording(lens, isTimeLapse = isTimeLapse)) return@post
            }

            if (isTimeLapse) {
                postMain { listener.onError("Time-Lapse requires EGL Cinema preview — switch to 1080p if 4K preview is capped.") }
                return@post
            }

            // Fallback / Direct Hardware Path (10-bit HLG10 or 4K when SurfaceTexture caps at 1080p)
            val matchingPreview = ResolutionSelector.choosePreviewSize(
                previewSizes = lens.previewSizes,
                targetSize = activeVideoSize
            )
            activePreviewSize = matchingPreview
            try { captureSession?.stopRepeating() } catch (_: Exception) {}
            try { captureSession?.close() } catch (_: Exception) {}
            captureSession = null

            val previewSurface = previewSurfaceFactory(
                matchingPreview.width,
                matchingPreview.height,
                lens.sensorOrientation
            )
            if (previewSurface == null || !previewSurface.isValid) return@post

            startVideoRecordingAttempt(device, lens, previewSurface, handler, tryHdr10 = useHdr10)
        }
    }

    /**
     * Zero-lag, zero-stretch EGL14 Cinema Video & Time-Lapse Recording:
     * Renders every frame through our calibrated ACES Filmic + 22 Styles + Pro Color Grade + .cube LUT shader
     * straight into MediaRecorder's hardware encoder Surface with CLOCK_MONOTONIC PTS sync!
     *
     * CRITICAL LIFECYCLE ORDER:
     * 1. prepareEncoder(...) creates the EGL window surface with frame emission PAUSED (zero premature frames)
     * 2. recorder.start() starts Audio + Video muxer cleanly at t = System.nanoTime()
     * 3. beginEncoding() immediately begins emitting CLOCK_MONOTONIC-normalized frames in lockstep with audio!
     */
    private fun startEglCinemaRecording(lens: CameraLensInfo, isTimeLapse: Boolean = false): Boolean {
        val bridge = videoEncoderBridge ?: return false
        val target = MediaStoreSaver.createVideoTarget(context) ?: return false
        val videoSize = activeVideoSize
        val videoFps = if (isTimeLapse) 30 else activeVideoFpsRange.second.coerceAtLeast(24)
        val safeBitrate = computeSafeBitrate(videoSize, videoFps, currentSettings.videoBitrate.bps)
        val orientationHint = PreviewTransformCalculator.computeEglVideoOrientationHint(deviceOrientationDegrees)

        val recorder = prepareMediaRecorderWithAudioFallback(
            target = target,
            videoSize = videoSize,
            videoFps = videoFps,
            safeBitrate = safeBitrate,
            orientationHint = orientationHint,
            tryHdr10 = false,
            disableAudio = isTimeLapse
        ) ?: run {
            MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = false)
            return false
        }

        val flipHorizontal = lens.isFrontFacing && !currentSettings.mirrorFrontCamera
        lastTimeLapseFrameCount = 0
        val tlInterval = if (isTimeLapse) currentSettings.timeLapseInterval.intervalMs else 0L
        val prepared = bridge.prepareEncoder(
            recorderSurface = recorder.surface,
            videoWidth = videoSize.width,
            videoHeight = videoSize.height,
            sensorOrientation = lens.sensorOrientation,
            flipHorizontal = flipHorizontal,
            timeLapseIntervalMs = tlInterval,
            onTimeLapseFrameEncoded = if (isTimeLapse) { count ->
                lastTimeLapseFrameCount = count
                listener.onTimeLapseProgress(count)
            } else null
        )
        if (!prepared) {
            try { recorder.release() } catch (_: Exception) {}
            MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = false)
            return false
        }

        return try {
            recorder.start()
            bridge.beginEncoding()
            mediaRecorder = recorder
            pendingVideoTarget = target
            isEglVideoRecording = true
            isTimeLapseRecording = isTimeLapse
            isRecording = true
            isRecordingPaused = false
            isHdr10VideoActive = false
            recordingStartTimestampMs = System.currentTimeMillis()
            if (!isTimeLapse && currentSettings.enableAudioMeter) {
                mainHandler.removeCallbacks(audioMeterRunnable)
                mainHandler.postDelayed(audioMeterRunnable, 120L)
            }
            postMain { listener.onRecordingStateChanged(isRecording = true, isPaused = false) }
            true
        } catch (_: Exception) {
            bridge.stopEncoder()
            try { recorder.release() } catch (_: Exception) {}
            MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = false)
            false
        }
    }

    private fun startVideoRecordingAttempt(
        device: CameraDevice,
        lens: CameraLensInfo,
        previewSurface: Surface,
        handler: Handler,
        tryHdr10: Boolean
    ) {
        val target = MediaStoreSaver.createVideoTarget(context)
        if (target == null) {
            postMain { listener.onError("Cannot create video file in Movies/NoteCamPro") }
            return
        }
        pendingVideoTarget = target

        val orientationHint = ResolutionSelector.computeJpegOrientation(
            sensorOrientation = lens.sensorOrientation,
            deviceOrientationDegrees = deviceOrientationDegrees,
            isFrontFacing = lens.isFrontFacing
        )

        val videoSize = activeVideoSize
        val videoFps = activeVideoFpsRange.second.coerceAtLeast(24)
        val safeBitrate = computeSafeBitrate(videoSize, videoFps, currentSettings.videoBitrate.bps)

        val recorder = prepareMediaRecorderWithAudioFallback(
            target = target,
            videoSize = videoSize,
            videoFps = videoFps,
            safeBitrate = safeBitrate,
            orientationHint = orientationHint,
            tryHdr10 = tryHdr10,
            disableAudio = false
        )
        if (recorder == null) {
            MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = false)
            pendingVideoTarget = null
            if (tryHdr10) {
                startVideoRecordingAttempt(device, lens, previewSurface, handler, tryHdr10 = false)
            } else {
                postMain { listener.onError("Video encoder setup failed at ${videoSize} ${videoFps}fps.") }
            }
            return
        }

        mediaRecorder = recorder
        val recorderSurface = recorder.surface

        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null

        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                try {
                    val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    builder.addTarget(previewSurface)
                    builder.addTarget(recorderSurface)
                    previewRequestBuilder = builder
                    applyCommonRequestParams(builder, lens, isStillCapture = false)
                    session.setRepeatingRequest(builder.build(), previewCallback, handler)

                    recorder.start()
                    isEglVideoRecording = false
                    isTimeLapseRecording = false
                    isRecording = true
                    isRecordingPaused = false
                    isHdr10VideoActive = tryHdr10
                    recordingStartTimestampMs = System.currentTimeMillis()
                    if (currentSettings.enableAudioMeter) {
                        mainHandler.removeCallbacks(audioMeterRunnable)
                        mainHandler.postDelayed(audioMeterRunnable, 120L)
                    }

                    postMain { listener.onRecordingStateChanged(isRecording = true, isPaused = false) }
                } catch (e: Exception) {
                    stopVideoRecordingInternal(restartPreview = true)
                    postMain { listener.onError("Could not start recording: ${e.message}") }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                recorder.release()
                mediaRecorder = null
                MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = false)
                pendingVideoTarget = null
                if (tryHdr10) {
                    startVideoRecordingAttempt(device, lens, previewSurface, handler, tryHdr10 = false)
                } else {
                    createPreviewSessionInternal(useHdr10 = false)
                    postMain { listener.onError("Video session failed at ${videoSize} ${videoFps}fps.") }
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val previewCfg = OutputConfiguration(previewSurface)
                val recordCfg = OutputConfiguration(recorderSurface).apply {
                    if (tryHdr10 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        dynamicRangeProfile = DynamicRangeProfiles.HLG10
                    }
                }
                val cfg = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(previewCfg, recordCfg),
                    { cmd -> handler.post(cmd) },
                    sessionCallback
                )
                device.createCaptureSession(cfg)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(previewSurface, recorderSurface), sessionCallback, handler)
            }
        } catch (e: Exception) {
            recorder.release()
            mediaRecorder = null
            MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = false)
            pendingVideoTarget = null
            if (tryHdr10) {
                startVideoRecordingAttempt(device, lens, previewSurface, handler, tryHdr10 = false)
            } else {
                createPreviewSessionInternal(useHdr10 = false)
                postMain { listener.onError("Video start error: ${e.message}") }
            }
        }
    }

    private fun computeSafeBitrate(videoSize: Dims, videoFps: Int, requestedBps: Int): Int = when {
        videoSize.height <= 720 -> requestedBps.coerceAtMost(14_000_000)
        videoSize.height <= 1080 -> requestedBps.coerceAtMost(if (videoFps >= 55) 30_000_000 else 22_000_000)
        videoSize.height <= 1440 -> requestedBps.coerceAtMost(36_000_000)
        else -> requestedBps.coerceAtMost(50_000_000)
    }

    private fun prepareMediaRecorderWithAudioFallback(
        target: PendingVideoTarget,
        videoSize: Dims,
        videoFps: Int,
        safeBitrate: Int,
        orientationHint: Int,
        tryHdr10: Boolean,
        disableAudio: Boolean = false
    ): MediaRecorder? {
        val hasAudio = !disableAudio && ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        // Prefer CAMCORDER stereo directional mics (256kbps 48kHz), fallback to MIC mono
        val audioConfigs = if (hasAudio) {
            listOf(
                Triple(MediaRecorder.AudioSource.CAMCORDER, 2, 256_000),
                Triple(MediaRecorder.AudioSource.MIC, 1, 192_000)
            )
        } else {
            listOf(Triple(-1, 0, 0))
        }

        // Try user's preferred codec first; if HEVC fails on this lens/device, auto-fallback to universal H.264!
        val primaryCodec = if (currentSettings.videoCodec == VideoCodecOption.HEVC_H265) {
            MediaRecorder.VideoEncoder.HEVC
        } else {
            MediaRecorder.VideoEncoder.H264
        }
        val codecsToTry = if (primaryCodec == MediaRecorder.VideoEncoder.HEVC && !tryHdr10) {
            listOf(MediaRecorder.VideoEncoder.HEVC, MediaRecorder.VideoEncoder.H264)
        } else {
            listOf(primaryCodec)
        }

        for (videoEncoder in codecsToTry) {
            for ((audioSource, channels, audioBitrate) in audioConfigs) {
                val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(context)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
                try {
                    if (audioSource >= 0) {
                        recorder.setAudioSource(audioSource)
                    }
                    recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                    recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

                    if (target.pfd != null) {
                        recorder.setOutputFile(target.pfd.fileDescriptor)
                    } else if (target.legacyFile != null) {
                        recorder.setOutputFile(target.legacyFile.absolutePath)
                    }

                    recorder.setVideoEncodingBitRate(safeBitrate)
                    recorder.setVideoFrameRate(videoFps)
                    recorder.setVideoSize(videoSize.width, videoSize.height)
                    recorder.setVideoEncoder(videoEncoder)

                    if (tryHdr10 && videoEncoder == MediaRecorder.VideoEncoder.HEVC &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ) {
                        recorder.setVideoEncodingProfileLevel(
                            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
                        )
                    }

                    if (audioSource >= 0) {
                        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                        recorder.setAudioChannels(channels)
                        recorder.setAudioEncodingBitRate(audioBitrate)
                        recorder.setAudioSamplingRate(48_000)
                    }
                    recorder.setOrientationHint(orientationHint)
                    recorder.prepare()
                    return recorder
                } catch (_: Exception) {
                    try { recorder.release() } catch (_: Exception) {}
                }
            }
        }
        return null
    }

    fun togglePauseVideoRecording() {
        val handler = bgHandler ?: return
        handler.post {
            if (!isRecording) return@post
            val rec = mediaRecorder ?: return@post
            try {
                if (isRecordingPaused) {
                    rec.resume()
                    isRecordingPaused = false
                    if (isEglVideoRecording) videoEncoderBridge?.setEncoderPaused(false)
                } else {
                    if (isEglVideoRecording) videoEncoderBridge?.setEncoderPaused(true)
                    rec.pause()
                    isRecordingPaused = true
                }
                postMain { listener.onRecordingStateChanged(isRecording = true, isPaused = isRecordingPaused) }
            } catch (_: Exception) {
            }
        }
    }

    fun stopVideoRecording() {
        val handler = bgHandler ?: return
        handler.post {
            if (!isRecording) return@post
            stopVideoRecordingInternal(restartPreview = true)
        }
    }

    private fun stopVideoRecordingInternal(restartPreview: Boolean) {
        mainHandler.removeCallbacks(audioMeterRunnable)
        postMain { listener.onAudioLevelUpdated(0f, -60f, false) }

        val rec = mediaRecorder
        val target = pendingVideoTarget
        val wasEgl = isEglVideoRecording
        val wasTimeLapse = isTimeLapseRecording
        val tlFrames = lastTimeLapseFrameCount
        val durationMs = System.currentTimeMillis() - recordingStartTimestampMs
        isRecording = false
        isRecordingPaused = false
        isEglVideoRecording = false
        isTimeLapseRecording = false
        mediaRecorder = null
        pendingVideoTarget = null

        var succeeded = false
        var encodedEglFrames = 0
        if (wasEgl) {
            // Flush & detach EGL encoder surface BEFORE MediaRecorder.stop() — keeps viewfinder running zero-flash!
            encodedEglFrames = videoEncoderBridge?.stopEncoder() ?: 0
        } else {
            try { captureSession?.stopRepeating() } catch (_: Exception) {}
        }

        if (rec != null) {
            try {
                rec.stop()
                succeeded = when {
                    wasTimeLapse -> tlFrames >= 2
                    wasEgl -> encodedEglFrames >= 2 && durationMs >= 400L
                    else -> durationMs >= 450L
                }
            } catch (_: RuntimeException) {
                succeeded = false
            } finally {
                try { rec.reset() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
            }
        }

        if (target != null) {
            val verifiedMs = MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = succeeded)
            if (succeeded) {
                val styleTag = if (wasEgl && currentSettings.photoFilter != PhotoStyleFilter.ORIGINAL) {
                    " · ${currentSettings.photoFilter.shortBadge}"
                } else ""
                val durTag = verifiedMs?.let { ms ->
                    val s = (ms / 1000L).toInt()
                    String.format(java.util.Locale.US, " · %d:%02d", s / 60, s % 60)
                } ?: ""
                val resTag = if (activeVideoSize.height >= 2160) "4K" else "${activeVideoSize.height}p"
                val summary = if (wasTimeLapse) {
                    "Time-Lapse Saved · $tlFrames frames · $resTag$durTag$styleTag"
                } else {
                    "Video Saved · $resTag ${activeVideoFpsRange.second}fps$durTag$styleTag"
                }
                postMain { listener.onMediaSaved(target.uri, isVideo = true, summary = summary) }
            } else {
                postMain {
                    listener.onStatusMessage(
                        if (wasTimeLapse) "Time-Lapse too short — record at least 2 frames"
                        else "Recording too short — discarded"
                    )
                }
            }
        }

        postMain { listener.onRecordingStateChanged(isRecording = false, isPaused = false) }

        if (!wasEgl && restartPreview && cameraDevice != null) {
            createPreviewSessionInternal(useHdr10 = shouldUseHdr10ForVideo())
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // PREVIEW CALLBACK, LIVE AI SCENE DETECTOR & RGB PARADE HISTOGRAM
    // ═══════════════════════════════════════════════════════════════

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val iso = result.get(TotalCaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME)
            val af = result.get(TotalCaptureResult.CONTROL_AF_STATE)
            if (iso != null) lastIso = iso
            if (exp != null) lastExposureTimeNs = exp
            if (af != null) lastAfState = af

            val now = System.currentTimeMillis()
            if (now - lastStatsUpdateMs >= 250L) {
                lastStatsUpdateMs = now
                postMain { listener.onLiveStatsUpdated(lastIso, lastExposureTimeNs) }
            }
        }
    }

    private fun processAnalyzerImage(image: Image) {
        try {
            val now = System.currentTimeMillis()
            if (now - lastAnalyzerUpdateMs < 220L) return
            lastAnalyzerUpdateMs = now

            val w = image.width
            val h = image.height
            val yPlane = image.planes[0]
            val uPlane = if (image.planes.size >= 3) image.planes[1] else null
            val vPlane = if (image.planes.size >= 3) image.planes[2] else null

            val yBuf = yPlane.buffer
            val yRowStride = yPlane.rowStride
            val yPixStride = yPlane.pixelStride
            val uBuf = uPlane?.buffer
            val vBuf = vPlane?.buffer
            val uRowStride = uPlane?.rowStride ?: 0
            val uPixStride = uPlane?.pixelStride ?: 1
            val vRowStride = vPlane?.rowStride ?: 0
            val vPixStride = vPlane?.pixelStride ?: 1

            val yBins = IntArray(64)
            val rBins = IntArray(64)
            val gBins = IntArray(64)
            val bBins = IntArray(64)
            var samples = 0

            val step = 4
            var row = 0
            while (row < h) {
                val yRowOff = row * yRowStride
                val uvRow = row shr 1
                val uRowOff = uvRow * uRowStride
                val vRowOff = uvRow * vRowStride
                var col = 0
                while (col < w) {
                    val yIdx = yRowOff + col * yPixStride
                    if (yIdx < yBuf.limit()) {
                        val yVal = yBuf.get(yIdx).toInt() and 0xFF
                        yBins[yVal shr 2]++
                        if (uBuf != null && vBuf != null) {
                            val uvCol = col shr 1
                            val uIdx = uRowOff + uvCol * uPixStride
                            val vIdx = vRowOff + uvCol * vPixStride
                            if (uIdx < uBuf.limit() && vIdx < vBuf.limit()) {
                                val u = (uBuf.get(uIdx).toInt() and 0xFF) - 128
                                val v = (vBuf.get(vIdx).toInt() and 0xFF) - 128
                                // Fast integer BT.601 YUV -> RGB
                                val r = (yVal + ((359 * v) shr 8)).coerceIn(0, 255)
                                val g = (yVal - ((88 * u + 183 * v) shr 8)).coerceIn(0, 255)
                                val b = (yVal + ((454 * u) shr 8)).coerceIn(0, 255)
                                rBins[r shr 2]++
                                gBins[g shr 2]++
                                bBins[b shr 2]++
                            }
                        }
                        samples++
                    }
                    col += step
                }
                row += step
            }
            if (samples == 0) return

            val maxY = yBins.maxOrNull()?.coerceAtLeast(1) ?: 1
            val maxRgb = maxOf(
                rBins.maxOrNull() ?: 1,
                gBins.maxOrNull() ?: 1,
                bBins.maxOrNull() ?: 1
            ).coerceAtLeast(1)

            val yNorm = FloatArray(64) { i -> yBins[i].toFloat() / maxY.toFloat() }
            val rNorm = FloatArray(64) { i -> rBins[i].toFloat() / maxRgb.toFloat() }
            val gNorm = FloatArray(64) { i -> gBins[i].toFloat() / maxRgb.toFloat() }
            val bNorm = FloatArray(64) { i -> bBins[i].toFloat() / maxRgb.toFloat() }
            val aiScene = AiPhotoEngine.classifyLiveHistogram(yNorm)

            postMain {
                if (currentSettings.enableHistogram) {
                    if (uBuf != null && vBuf != null) {
                        listener.onRgbHistogramUpdated(rNorm, gNorm, bNorm, yNorm)
                    } else {
                        listener.onHistogramUpdated(yNorm)
                    }
                }
                if (currentSettings.enableAiEngine) {
                    listener.onAiSceneUpdated(aiScene)
                }
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    private fun postMain(action: () -> Unit) {
        mainHandler.post(action)
    }
}
