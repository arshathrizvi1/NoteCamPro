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
import com.notecam.pro.processing.HdrFusionProcessor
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
    fun onAiSceneUpdated(scene: AiSceneType)
    fun onStatusMessage(message: String)
    fun onError(message: String)
}

interface VideoEncoderBridge {
    fun startEncoder(
        recorderSurface: Surface,
        videoWidth: Int,
        videoHeight: Int,
        sensorOrientation: Int,
        flipHorizontal: Boolean
    ): Boolean

    fun setEncoderPaused(paused: Boolean)
    fun stopEncoder()
}

/**
 * Low-latency Camera2 controller v5.0 engineered for Redmi Note 14 (HyperOS / MediaTek):
 * - Android 12+ (API 31+) Ultra-High-Resolution 108MP Sensor Pixel Mode + Zero-Downscale Hi-Res
 * - Silky Photonic Pipeline (HQ hardware denoise + EDGE_MODE_OFF + OpenCV Domain-Transform)
 * - Pure EGL14 Dual-Surface Cinema Engine (live 60fps 21 AI Styles + live silky smooth + zero-stretch)
 * - Native OpenCV 4.10.0 AlignMTB + Mertens Laplacian Pyramid HDR+
 * - High-Bitrate 4K / 1080p60 HEVC & 10-bit HLG10 Video with CAMCORDER stereo AAC audio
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

    @Volatile
    private var currentZoomRatio: Float = 1.0f

    @Volatile
    private var deviceOrientationDegrees: Int = 0

    @Volatile
    private var isAeAfLocked: Boolean = false

    @Volatile
    private var lastExposureTimeNs: Long? = null

    @Volatile
    private var lastIso: Int? = null

    @Volatile
    private var lastAfState: Int = CaptureResult.CONTROL_AF_STATE_INACTIVE

    @Volatile
    private var lastAnalyzerUpdateMs: Long = 0L

    @Volatile
    private var lastStatsUpdateMs: Long = 0L

    // Burst / capture coordination
    private val isCapturing = AtomicBoolean(false)
    private var pendingBurstTargetCount = 0
    private var pendingBurstMode: CameraMode = CameraMode.PHOTO
    private var pendingMultiFramePhoto: Boolean = false
    private var pendingBurstMeta: PhotoExifInfo = PhotoExifInfo()
    private val collectedJpegFrames = CopyOnWriteArrayList<ByteArray>()
    private var pendingRawResult: TotalCaptureResult? = null
    private var pendingRawImage: Image? = null
    private var burstTimeoutRunnable: Runnable? = null

    // Photo & Video stream state
    private var mediaRecorder: MediaRecorder? = null
    private var pendingVideoTarget: PendingVideoTarget? = null
    private var activePreviewSize: Dims = Dims(1440, 1080)
    private var activePhotoCaptureSize: Dims = Dims(4000, 3000)
    private var activePhotoRequiresMaxResMode: Boolean = false
    private var activeVideoSize: Dims = Dims(1920, 1080)
    private var activeVideoFpsRange: Pair<Int, Int> = Pair(30, 30)
    private var isHdr10VideoActive: Boolean = false
    private var isEglVideoRecording: Boolean = false

    @Volatile
    var isRecording: Boolean = false
        private set

    @Volatile
    var isRecordingPaused: Boolean = false
        private set

    private var recordingStartTimestampMs: Long = 0L
    private var activeFocusResetRunnable: Runnable? = null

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
                            postMain { listener.onError("Camera HAL error ($error). Tap switch lens to recover.") }
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                openCloseLock.release()
                postMain { listener.onError("Failed to open camera: ${e.message}") }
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
                if (!isRecording && cameraDevice != null) {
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

    fun tapToFocus(touchX: Float, touchY: Float, viewWidth: Int, viewHeight: Int, lockAfterFocus: Boolean) {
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

        val isVideoMode = currentSettings.mode == CameraMode.VIDEO
        val targetCaptureSize: Dims
        if (isVideoMode) {
            activePhotoRequiresMaxResMode = false
            val (resolvedVideo, exactMatch) = ResolutionSelector.chooseVideoSize(
                lens.videoSizes,
                currentSettings.videoResolution
            )
            activeVideoSize = resolvedVideo
            activeVideoFpsRange = ResolutionSelector.chooseVideoFpsRange(
                lens.fpsRanges,
                currentSettings.videoFps.fps
            )
            targetCaptureSize = resolvedVideo
            if (!exactMatch && currentSettings.videoResolution == VideoResolutionOption.UHD_4K) {
                postMain {
                    listener.onStatusMessage("Chipset caps video at ${resolvedVideo.height}p — High-Bitrate ${currentSettings.videoCodec.shortLabel} Cinema active")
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

        val maxPreviewLong = if (isVideoMode && currentSettings.enableCinemaGpuVideo && !useHdr10) {
            maxOf(1920, targetCaptureSize.width)
        } else {
            1920
        }
        val maxPreviewShort = if (isVideoMode && currentSettings.enableCinemaGpuVideo && !useHdr10) {
            maxOf(1080, targetCaptureSize.height)
        } else {
            1080
        }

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

            // Lightweight YUV analyzer drives both Live AI Scene Detection & Live Histogram
            if (!activePhotoRequiresMaxResMode && (currentSettings.enableHistogram || currentSettings.enableAiEngine)) {
                analyzerReader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                        processAnalyzerImage(img)
                    }, handler)
                }
                outputSurfaces.add(analyzerReader!!.surface)
            }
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

        if (s.mode == CameraMode.PRO && lens.supportsManualFocus && s.manualFocusDistance != null) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                s.manualFocusDistance.coerceIn(0f, lens.minFocusDistance)
            )
        } else if (!isAeAfLocked) {
            val afMode = if (s.mode == CameraMode.VIDEO) {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        builder.set(CaptureRequest.CONTROL_AWB_MODE, s.whiteBalance.awbMode)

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

        if (s.mode == CameraMode.VIDEO) {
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
            if (s.mode == CameraMode.VIDEO) {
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
                (s.enableAiEngine || s.mode == CameraMode.HDR_PLUS || s.mode == CameraMode.NIGHT)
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
    // PHOTO CAPTURE WITH PRE-FOCUS LOCK + 3-FRAME AI DETAIL STACKING
    // ═══════════════════════════════════════════════════════════════

    fun capturePhoto() {
        val handler = bgHandler ?: return
        handler.post {
            if (isRecording || !isCapturing.compareAndSet(false, true)) return@post
            waitForAfConvergenceThenCapture(handler, attemptsLeft = 6)
        }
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
        pendingBurstMeta = PhotoExifInfo(
            orientationDegrees = jpegOrientation,
            iso = currentSettings.manualIso ?: lastIso,
            exposureTimeNs = currentSettings.manualExposureNs ?: lastExposureTimeNs,
            aperture = lens.aperture,
            focalLengthMm = lens.focalLengthMm,
            modeTag = "${mode.label}_${currentSettings.photoFilter.shortBadge}"
        )

        postMain { listener.onCaptureStarted(mode) }

        val useSmartMultiFramePhoto = mode == CameraMode.PHOTO &&
            currentSettings.enableAiEngine &&
            currentSettings.enableMultiFramePhoto &&
            !currentSettings.enableHiResPhoto &&
            !currentSettings.enableRawDng &&
            currentSettings.flashMode != FlashMode.ON

        when {
            mode == CameraMode.HDR_PLUS -> executeHdrPlusCapture(device, session, lens, reader, jpegOrientation, handler)
            mode == CameraMode.NIGHT -> executeNightBurstCapture(device, session, lens, reader, jpegOrientation, handler)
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

    private fun handleJpegImageAvailable(image: Image) {
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } finally {
            image.close()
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
        val exif = pendingBurstMeta
        val s = currentSettings
        val lensSnapshot = activeLens
        val captureDimsSnapshot = activePhotoCaptureSize
        isCapturing.set(false)

        if (frames.isEmpty()) {
            postMain { listener.onProcessingStateChanged(false, null) }
            return
        }

        val mirror = (lensSnapshot?.isFrontFacing == true) && s.mirrorFrontCamera
        val filterIntensity = s.filterIntensity / 100f
        val preserveFullRes = s.enableHiResPhoto && (mode == CameraMode.PHOTO || mode == CameraMode.PRO)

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
                        } else if (s.enableAiEngine || s.photoFilter != PhotoStyleFilter.ORIGINAL || s.smoothnessLevel != SmoothnessLevel.OFF) {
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

                // Step 2: Single-pass Upright Rotation + Mirror + Exact Aspect Crop + Silky Photonic Engine
                // When preserveFullRes is true, OpenCV processes 50MP/108MP natively in C++ strips with ZERO downscaling!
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
                    preserveFullResolution = preserveFullRes
                )

                val outBounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(finalBytes, 0, finalBytes.size, outBounds)
                val savedMp = if (outBounds.outWidth > 0 && outBounds.outHeight > 0) {
                    ((outBounds.outWidth.toLong() * outBounds.outHeight.toLong()) / 1_000_000.0).roundToInt()
                } else {
                    0
                }

                val label = buildString {
                    if (preserveFullRes && savedMp >= 16) append("${savedMp}MP · ")
                    else if (s.enableAiEngine) append("${detectedScene.badge} · ")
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

            val useHdr10 = shouldUseHdr10ForVideo()
            val canUseEglCinema = videoEncoderBridge != null &&
                currentSettings.enableCinemaGpuVideo &&
                !useHdr10 &&
                captureSession != null &&
                activePreviewSize.width >= activeVideoSize.width &&
                activePreviewSize.height >= activeVideoSize.height

            if (canUseEglCinema) {
                if (startEglCinemaRecording(lens)) return@post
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
     * Zero-lag, zero-stretch EGL14 Cinema Video Recording:
     * Renders every camera frame through our calibrated ACES Filmic + iPhone Styles GPU shader
     * straight into MediaRecorder's hardware encoder Surface with exact nanosecond PTS sync
     * and ZERO Camera2 session restart flicker!
     */
    private fun startEglCinemaRecording(lens: CameraLensInfo): Boolean {
        val bridge = videoEncoderBridge ?: return false
        val target = MediaStoreSaver.createVideoTarget(context) ?: return false
        val videoSize = activeVideoSize
        val videoFps = activeVideoFpsRange.second.coerceAtLeast(30)
        val safeBitrate = computeSafeBitrate(videoSize, currentSettings.videoBitrate.bps)
        val orientationHint = PreviewTransformCalculator.computeEglVideoOrientationHint(deviceOrientationDegrees)

        val recorder = prepareMediaRecorderWithAudioFallback(
            target = target,
            videoSize = videoSize,
            videoFps = videoFps,
            safeBitrate = safeBitrate,
            orientationHint = orientationHint,
            tryHdr10 = false
        ) ?: run {
            MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = false)
            return false
        }

        val flipHorizontal = lens.isFrontFacing && !currentSettings.mirrorFrontCamera
        val attached = bridge.startEncoder(
            recorderSurface = recorder.surface,
            videoWidth = videoSize.width,
            videoHeight = videoSize.height,
            sensorOrientation = lens.sensorOrientation,
            flipHorizontal = flipHorizontal
        )
        if (!attached) {
            try { recorder.release() } catch (_: Exception) {}
            MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = false)
            return false
        }

        return try {
            recorder.start()
            mediaRecorder = recorder
            pendingVideoTarget = target
            isEglVideoRecording = true
            isRecording = true
            isRecordingPaused = false
            isHdr10VideoActive = false
            recordingStartTimestampMs = System.currentTimeMillis()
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
        val videoFps = activeVideoFpsRange.second.coerceAtLeast(30)
        val safeBitrate = computeSafeBitrate(videoSize, currentSettings.videoBitrate.bps)

        val recorder = prepareMediaRecorderWithAudioFallback(
            target = target,
            videoSize = videoSize,
            videoFps = videoFps,
            safeBitrate = safeBitrate,
            orientationHint = orientationHint,
            tryHdr10 = tryHdr10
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
                    isRecording = true
                    isRecordingPaused = false
                    isHdr10VideoActive = tryHdr10
                    recordingStartTimestampMs = System.currentTimeMillis()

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

    private fun computeSafeBitrate(videoSize: Dims, requestedBps: Int): Int = when {
        videoSize.height <= 720 -> requestedBps.coerceAtMost(20_000_000)
        videoSize.height <= 1080 -> requestedBps.coerceAtMost(50_000_000)
        else -> requestedBps
    }

    private fun prepareMediaRecorderWithAudioFallback(
        target: PendingVideoTarget,
        videoSize: Dims,
        videoFps: Int,
        safeBitrate: Int,
        orientationHint: Int,
        tryHdr10: Boolean
    ): MediaRecorder? {
        val hasAudio = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        // Prefer CAMCORDER stereo directional camera mics (256kbps 48kHz), fallback cleanly to MIC mono
        val audioConfigs = if (hasAudio) {
            listOf(
                Triple(MediaRecorder.AudioSource.CAMCORDER, 2, 256_000),
                Triple(MediaRecorder.AudioSource.MIC, 1, 192_000)
            )
        } else {
            listOf(Triple(-1, 0, 0))
        }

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

                val videoEncoder = if (currentSettings.videoCodec == VideoCodecOption.HEVC_H265) {
                    MediaRecorder.VideoEncoder.HEVC
                } else {
                    MediaRecorder.VideoEncoder.H264
                }
                recorder.setVideoEncoder(videoEncoder)

                if (tryHdr10 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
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
        val rec = mediaRecorder
        val target = pendingVideoTarget
        val wasEgl = isEglVideoRecording
        val durationMs = System.currentTimeMillis() - recordingStartTimestampMs
        isRecording = false
        isRecordingPaused = false
        isEglVideoRecording = false
        mediaRecorder = null
        pendingVideoTarget = null

        var succeeded = false
        if (wasEgl) {
            // Detach EGL encoder surface BEFORE MediaRecorder.stop() — keeps viewfinder running zero-flash!
            videoEncoderBridge?.stopEncoder()
        } else {
            try { captureSession?.stopRepeating() } catch (_: Exception) {}
        }

        if (rec != null) {
            try {
                rec.stop()
                succeeded = durationMs >= 450L
            } catch (_: RuntimeException) {
                succeeded = false
            } finally {
                try { rec.reset() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
            }
        }

        if (target != null) {
            MediaStoreSaver.finalizeVideoTarget(context, target, succeeded = succeeded)
            if (succeeded) {
                val styleTag = if (wasEgl && currentSettings.photoFilter != PhotoStyleFilter.ORIGINAL) {
                    " · ${currentSettings.photoFilter.shortBadge}"
                } else ""
                val summary = "Video Saved (${activeVideoSize.height}p ${activeVideoFpsRange.second}fps$styleTag)"
                postMain { listener.onMediaSaved(target.uri, isVideo = true, summary = summary) }
            } else {
                postMain { listener.onStatusMessage("Recording too short — discarded") }
            }
        }

        postMain { listener.onRecordingStateChanged(isRecording = false, isPaused = false) }

        if (!wasEgl && restartPreview && cameraDevice != null) {
            createPreviewSessionInternal(useHdr10 = shouldUseHdr10ForVideo())
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // PREVIEW CALLBACK, LIVE AI SCENE DETECTOR & HISTOGRAM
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
            if (now - lastAnalyzerUpdateMs < 240L) return
            lastAnalyzerUpdateMs = now

            val yPlane = image.planes[0].buffer
            val remaining = yPlane.remaining()
            val bins = IntArray(64)
            var samples = 0
            var idx = 0
            while (idx < remaining) {
                val luma = yPlane.get(idx).toInt() and 0xFF
                bins[luma shr 2]++
                samples++
                idx += 8
            }
            if (samples == 0) return

            val maxBin = bins.maxOrNull()?.coerceAtLeast(1) ?: 1
            val normalized = FloatArray(64) { i -> bins[i].toFloat() / maxBin.toFloat() }
            val aiScene = AiPhotoEngine.classifyLiveHistogram(normalized)
            postMain {
                if (currentSettings.enableHistogram) {
                    listener.onHistogramUpdated(normalized)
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
