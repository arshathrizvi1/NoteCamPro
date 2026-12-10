package com.notecam.pro

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaActionSound
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.notecam.pro.camera.AebMode
import com.notecam.pro.camera.AspectRatioOption
import com.notecam.pro.camera.Camera2Controller
import com.notecam.pro.camera.CameraCapabilityInspector
import com.notecam.pro.camera.CameraControllerListener
import com.notecam.pro.camera.CameraLensInfo
import com.notecam.pro.camera.CameraMode
import com.notecam.pro.camera.CameraSettings
import com.notecam.pro.camera.CameraSettingsStore
import com.notecam.pro.camera.CinemaFrameGuide
import com.notecam.pro.camera.DeviceCameraProfile
import com.notecam.pro.camera.Dims
import com.notecam.pro.camera.FlashMode
import com.notecam.pro.camera.GridType
import com.notecam.pro.camera.LensRole
import com.notecam.pro.camera.TimeLapseInterval
import com.notecam.pro.camera.VideoBitrateOption
import com.notecam.pro.camera.VideoCodecOption
import com.notecam.pro.camera.VideoEncoderBridge
import com.notecam.pro.camera.VideoFpsOption
import com.notecam.pro.camera.VideoResolutionOption
import com.notecam.pro.camera.WhiteBalanceOption
import com.notecam.pro.databinding.ActivityMainBinding
import com.notecam.pro.processing.AiEnhanceStrength
import com.notecam.pro.processing.AiSceneType
import com.notecam.pro.processing.CubeLut3D
import com.notecam.pro.processing.CubeLutEngine
import com.notecam.pro.processing.LongExpDuration
import com.notecam.pro.processing.LongExpStyle
import com.notecam.pro.processing.OpenCvPhotoEngine
import com.notecam.pro.processing.PhotoStyleFilter
import com.notecam.pro.processing.ProColorGrade
import com.notecam.pro.processing.SharpnessProfile
import com.notecam.pro.processing.SmoothnessLevel
import com.notecam.pro.processing.WatermarkStyle
import com.notecam.pro.ui.CameraGlPreviewView
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), CameraControllerListener, SensorEventListener {

    private enum class ProControl { ISO, SHUTTER, FOCUS, EV, WB }
    private enum class StudioTab { STYLES, TUNE, LUTS }
    private enum class StudioTuneParam(val label: String) {
        EXPOSURE("Exp"),
        CONTRAST("Con"),
        HIGHLIGHTS("High"),
        SHADOWS("Shad"),
        SATURATION("Sat"),
        WARMTH("Warm"),
        TINT("Tint")
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsStore: CameraSettingsStore
    private var settings: CameraSettings = CameraSettings()

    private var cameraProfile: DeviceCameraProfile? = null
    private var currentLens: CameraLensInfo? = null
    private var isFrontActive: Boolean = false

    private var controller: Camera2Controller? = null
    @Volatile
    private var activePreviewSurface: Surface? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbExecutor = Executors.newSingleThreadExecutor()
    private var mediaActionSound: MediaActionSound? = null

    private var lastSavedUri: Uri? = null
    private var lastSavedIsVideo: Boolean = false
    private var activeVideoSize: Dims? = null
    private var activeVideoFps: Int = 30
    private var activeHdr10Video: Boolean = false
    private var liveAiScene: AiSceneType = AiSceneType.BALANCED
    private var isFilterDrawerOpen: Boolean = false
    private var isSuperMacroAssistActive: Boolean = false
    private val blockedAuxCameraIds = mutableSetOf<String>()

    // Studio Drawer state (Styles / Pro Tune / 3D LUTs)
    private var activeStudioTab: StudioTab = StudioTab.STYLES
    private var activeTuneParam: StudioTuneParam = StudioTuneParam.EXPOSURE
    private var resolvedActiveLut: CubeLut3D? = null
    private var liveTimeLapseFrames: Int = 0
    private var isLongExpRunning: Boolean = false

    // Pro controls state
    private var activeProControl: ProControl = ProControl.ISO
    private var isUpdatingSliderProgrammatically = false

    // Timer & recording clock
    private var countdownTimer: CountDownTimer? = null
    private var recordingBaseElapsedMs: Long = 0L
    private var recordingAccumulatedMs: Long = 0L
    private val recordingClockRunnable = object : Runnable {
        override fun run() {
            val ctrl = controller ?: return
            if (!ctrl.isRecording) return
            val elapsedMs = if (ctrl.isRecordingPaused) {
                recordingAccumulatedMs
            } else {
                recordingAccumulatedMs + (SystemClock.elapsedRealtime() - recordingBaseElapsedMs)
            }
            val totalSec = (elapsedMs / 1000L).toInt()
            val mins = totalSec / 60
            val secs = totalSec % 60
            if (settings.mode == CameraMode.TIMELAPSE) {
                val outSec = liveTimeLapseFrames / 30
                val prefix = if (ctrl.isRecordingPaused) "PAUSED" else "● TL"
                binding.statusPill.text = String.format(
                    Locale.US,
                    "%s %02d:%02d · %dF (%ds OUT)",
                    prefix, mins, secs, liveTimeLapseFrames, outSec
                )
            } else {
                val prefix = if (ctrl.isRecordingPaused) "PAUSED" else "● REC"
                binding.statusPill.text = String.format(Locale.US, "%s  %02d:%02d", prefix, mins, secs)
            }
            mainHandler.postDelayed(this, 250L)
        }
    }

    // Sensors
    private var orientationListener: OrientationEventListener? = null
    private var sensorManager: SensorManager? = null
    private var accelSensor: Sensor? = null

    // Touch gestures on viewfinder
    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestureDetector: GestureDetector
    private var wasMultiTouchInGesture: Boolean = false
    private var isDraggingEv: Boolean = false
    private var evDragStartY: Float = 0f
    private var evDragStartIndex: Int = 0

    private val hideFeedbackRunnable = Runnable {
        binding.feedbackBanner.animate().alpha(0f).setDuration(250L).withEndAction {
            binding.feedbackBanner.visibility = View.GONE
            binding.feedbackBanner.alpha = 1f
        }.start()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (hasCameraPermission()) {
            binding.permissionOverlay.visibility = View.GONE
            initializeCameraSystem()
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
        }
    }

    private val importLutLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        thumbExecutor.execute {
            val loaded = try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "custom.cube"
                    CubeLutEngine.importCustomCubeLut(this, name, stream)
                }
            } catch (_: Exception) {
                null
            }
            mainHandler.post {
                if (loaded != null) {
                    resolvedActiveLut = loaded
                    settings = settings.copy(activeLutId = loaded.id)
                    settingsStore.save(settings)
                    buildStudioLutPills()
                    applyActivePreviewFilterAndOverlays()
                    controller?.updateSettings(settings, requiresSessionRebuild = false)
                    updateStatusPillText()
                    showFeedback("Imported 3D LUT: ${loaded.title}")
                } else {
                    showFeedback("Invalid .cube 3D LUT file")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        settingsStore = CameraSettingsStore(this)
        settings = settingsStore.load()

        // Warm up native OpenCV 4.10.0 ARM64 NEON engine & active 3D LUT asynchronously
        thumbExecutor.execute {
            OpenCvPhotoEngine.isAvailable()
            val lut = CubeLutEngine.resolveLutById(this, settings.activeLutId)
            if (lut != null) {
                resolvedActiveLut = lut
                mainHandler.post { applyActivePreviewFilterAndOverlays() }
            }
        }

        applyWindowInsets()
        setupSoundAndSensors()
        setupGlViewfinder()
        setupTouchGestures()
        setupUiControls()
        buildFilterPills()
        buildStudioTunePills()
        buildStudioLutPills()
        buildTimeLapseChips()
        buildLongExpChips()
        selectStudioTab(StudioTab.STYLES)
        syncAllUiState()

        if (hasCameraPermission()) {
            binding.permissionOverlay.visibility = View.GONE
            initializeCameraSystem()
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
            requestCameraPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
        if (settings.enableLevelIndicator && accelSensor != null) {
            sensorManager?.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_UI)
        }
        applyActivePreviewFilterAndOverlays()
        binding.glPreviewView.onResume()
        if (hasCameraPermission() && activePreviewSurface?.isValid == true) {
            openActiveLens(resetZoom = false)
        }
    }

    override fun onPause() {
        countdownTimer?.cancel()
        binding.countdownText.visibility = View.GONE
        mainHandler.removeCallbacks(recordingClockRunnable)
        orientationListener?.disable()
        sensorManager?.unregisterListener(this)
        controller?.closeCamera()
        binding.glPreviewView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        controller?.release()
        mediaActionSound?.release()
        thumbExecutor.shutdown()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (hasCameraPermission() && binding.permissionOverlay.visibility != View.VISIBLE) {
                onShutterPressed()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun configureEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.rootLayout.updatePadding(top = sysBars.top, bottom = sysBars.bottom)
            insets
        }
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestCameraPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun setupSoundAndSensors() {
        try {
            mediaActionSound = MediaActionSound().apply {
                load(MediaActionSound.SHUTTER_CLICK)
                load(MediaActionSound.START_VIDEO_RECORDING)
                load(MediaActionSound.STOP_VIDEO_RECORDING)
            }
        } catch (_: Exception) {
        }

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                controller?.updateDeviceOrientation(orientation)
            }
        }

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ACCELEROMETER) return
        val ax = event.values[0]
        val ay = event.values[1]
        val rollRad = atan2(ax.toDouble(), ay.toDouble())
        val rollDeg = Math.toDegrees(rollRad).toFloat()
        binding.overlayView.updateLevelAngle(rollDeg)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun initializeCameraSystem() {
        if (cameraProfile == null) {
            cameraProfile = CameraCapabilityInspector.inspect(this)
            currentLens = cameraProfile?.primaryBackLens ?: cameraProfile?.frontLens
            isFrontActive = currentLens?.isFrontFacing == true
        }
        if (controller == null) {
            val encoderBridge = object : VideoEncoderBridge {
                override fun prepareEncoder(
                    recorderSurface: Surface,
                    videoWidth: Int,
                    videoHeight: Int,
                    sensorOrientation: Int,
                    flipHorizontal: Boolean,
                    timeLapseIntervalMs: Long,
                    onTimeLapseFrameEncoded: ((Int) -> Unit)?
                ): Boolean {
                    return binding.glPreviewView.prepareVideoEncoder(
                        recorderSurface = recorderSurface,
                        videoWidth = videoWidth,
                        videoHeight = videoHeight,
                        sensorOrientation = sensorOrientation,
                        flipHorizontal = flipHorizontal,
                        timeLapseIntervalMs = timeLapseIntervalMs,
                        onTimeLapseFrameEncoded = onTimeLapseFrameEncoded
                    )
                }

                override fun beginEncoding() {
                    binding.glPreviewView.beginVideoEncoding()
                }

                override fun setEncoderPaused(paused: Boolean) {
                    binding.glPreviewView.setVideoEncoderPaused(paused)
                }

                override fun stopEncoder(): Int {
                    return binding.glPreviewView.stopVideoEncoder()
                }
            }
            controller = Camera2Controller(
                context = this,
                previewSurfaceFactory = { w, h, sensorOrient ->
                    val fresh = binding.glPreviewView.acquireSurfaceForSize(w, h, sensorOrient)
                    if (fresh != null) activePreviewSurface = fresh
                    fresh
                },
                videoEncoderBridge = encoderBridge,
                listener = this
            )
        }
        rebuildZoomPills()
        if (activePreviewSurface?.isValid == true) {
            openActiveLens(resetZoom = true)
        }
    }

    private fun openActiveLens(resetZoom: Boolean) {
        val lens = currentLens ?: return
        if (activePreviewSurface?.isValid != true) return
        val isVideoLike = settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE
        binding.glPreviewView.setTargetAspectRatio(settings.aspectRatio, isVideoLike)
        controller?.openCamera(lens, settings, resetZoom = resetZoom)
    }

    private fun setupGlViewfinder() {
        val isVideoLike = settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE
        binding.glPreviewView.setFilter(settings.photoFilter, settings.filterIntensity / 100f)
        binding.glPreviewView.setSmoothness(settings.smoothnessLevel)
        binding.glPreviewView.setProColorGrade(settings.effectiveColorGrade())
        binding.glPreviewView.setTargetAspectRatio(settings.aspectRatio, isVideoLike)
        binding.glPreviewView.surfaceListener = object : CameraGlPreviewView.PreviewSurfaceListener {
            override fun onPreviewSurfaceAvailable(surface: Surface) {
                activePreviewSurface = surface
                if (hasCameraPermission()) {
                    if (cameraProfile == null) initializeCameraSystem()
                    else openActiveLens(resetZoom = false)
                }
            }

            override fun onPreviewSurfaceDestroyed() {
                activePreviewSurface = null
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGestures() {
        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    wasMultiTouchInGesture = true
                    isDraggingEv = false
                    binding.overlayView.hideFocusReticleImmediately()
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val ctrl = controller ?: return false
                    val lens = currentLens ?: return false
                    val safeFactor = detector.scaleFactor.coerceIn(0.85f, 1.18f)
                    val newZoom = (ctrl.getCurrentZoom() * safeFactor)
                        .coerceIn(lens.minZoom, lens.maxZoom)
                    ctrl.setZoomRatio(newZoom)
                    highlightActiveZoom(newZoom)
                    return true
                }
            }
        )

        gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (isFilterDrawerOpen) {
                        isFilterDrawerOpen = false
                        syncFilterDrawerUi()
                        syncTopBarUi()
                    }
                    val lens = currentLens ?: return false
                    val ctrl = controller ?: return false
                    val vw = binding.overlayView.width
                    val vh = binding.overlayView.height
                    ctrl.tapToFocus(
                        touchX = e.x,
                        touchY = e.y,
                        viewWidth = vw,
                        viewHeight = vh,
                        lockAfterFocus = false
                    )
                    if (settings.mode == CameraMode.PORTRAIT && vw > 0 && vh > 0) {
                        binding.glPreviewView.setPortraitPreview(
                            enabled = true,
                            fNumber = settings.portraitAperture,
                            focusX = e.x / vw.toFloat(),
                            focusY = e.y / vh.toFloat()
                        )
                    }
                    val evFrac = evToFraction(settings.exposureCompensation, lens)
                    binding.overlayView.showFocusReticle(e.x, e.y, locked = false, evFraction = evFrac)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (wasMultiTouchInGesture) return
                    val lens = currentLens ?: return
                    val ctrl = controller ?: return
                    binding.overlayView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    ctrl.tapToFocus(
                        touchX = e.x,
                        touchY = e.y,
                        viewWidth = binding.overlayView.width,
                        viewHeight = binding.overlayView.height,
                        lockAfterFocus = true
                    )
                    val evFrac = evToFraction(settings.exposureCompensation, lens)
                    binding.overlayView.showFocusReticle(e.x, e.y, locked = true, evFraction = evFrac)
                    showFeedback("AE/AF Locked — tap anywhere to unlock")
                }
            }
        )

        binding.overlayView.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN || event.pointerCount > 1) {
                wasMultiTouchInGesture = true
                isDraggingEv = false
            }

            scaleDetector.onTouchEvent(event)

            if (!wasMultiTouchInGesture && !scaleDetector.isInProgress) {
                gestureDetector.onTouchEvent(event)
                if (binding.overlayView.isFocusReticleVisible()) {
                    handleEvVerticalDrag(event)
                }
            }

            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                wasMultiTouchInGesture = false
                isDraggingEv = false
            }
            true
        }
    }

    private fun handleEvVerticalDrag(event: MotionEvent) {
        val lens = currentLens ?: return
        val ctrl = controller ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isDraggingEv = false
                evDragStartY = event.y
                evDragStartIndex = settings.exposureCompensation
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !wasMultiTouchInGesture) {
                    val dy = evDragStartY - event.y
                    if (kotlin.math.abs(dy) > 40f) {
                        isDraggingEv = true
                    }
                    if (isDraggingEv) {
                        val rangeSpan = (lens.evRange.upper - lens.evRange.lower).coerceAtLeast(1)
                        val deltaSteps = ((dy / 520f) * rangeSpan).roundToInt()
                        val targetEv = (evDragStartIndex + deltaSteps).coerceIn(lens.evRange.lower, lens.evRange.upper)
                        if (targetEv != settings.exposureCompensation) {
                            settings = settings.copy(exposureCompensation = targetEv)
                            ctrl.setExposureCompensation(targetEv)
                            binding.overlayView.updateFocusEv(evToFraction(targetEv, lens))
                            updateProChipLabels()
                            syncEvResetPill()
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDraggingEv = false
            }
        }
    }

    private fun setupUiControls() {
        binding.btnGrantPermission.setOnClickListener { requestCameraPermissions() }

        // Top Bar Controls
        binding.btnFlash.setOnClickListener {
            val next = when (settings.flashMode) {
                FlashMode.AUTO -> FlashMode.ON
                FlashMode.ON -> FlashMode.OFF
                FlashMode.OFF -> FlashMode.TORCH
                FlashMode.TORCH -> FlashMode.AUTO
            }
            settings = settings.copy(flashMode = next)
            settingsStore.save(settings)
            controller?.updateSettings(settings, requiresSessionRebuild = false)
            syncTopBarUi()
            showFeedback("Flash: ${next.label}")
        }

        binding.btnAiToggle.setOnClickListener {
            val next = !settings.enableAiEngine
            settings = settings.copy(enableAiEngine = next)
            settingsStore.save(settings)
            controller?.updateSettings(settings, requiresSessionRebuild = false)
            syncTopBarUi()
            updateStatusPillText()
            showFeedback(
                if (next) "Silky Photonic AI ON: 3-Frame Fusion + Skin Polish"
                else "AI Engine OFF (Raw Sensor Color)"
            )
        }

        binding.btnFilterToggle.setOnClickListener {
            if (controller?.isRecording == true) return@setOnClickListener
            isFilterDrawerOpen = !isFilterDrawerOpen
            syncFilterDrawerUi()
            syncTopBarUi()
        }

        binding.btnTimer.setOnClickListener {
            val next = when (settings.timerSeconds) {
                0 -> 3
                3 -> 5
                5 -> 10
                else -> 0
            }
            settings = settings.copy(timerSeconds = next)
            settingsStore.save(settings)
            syncTopBarUi()
            showFeedback(if (next == 0) "Timer Off" else "Timer: ${next}s")
        }

        binding.btnRatioOrQuality.setOnClickListener {
            if (controller?.isRecording == true) return@setOnClickListener
            if (settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE) {
                val lens = currentLens
                val supportedCycle = mutableListOf(VideoResolutionOption.AUTO_MAX)
                if (lens?.supports4kVideo == true && settings.mode != CameraMode.TIMELAPSE) {
                    supportedCycle.add(VideoResolutionOption.UHD_4K)
                }
                if (lens?.supports2kVideo == true && settings.mode != CameraMode.TIMELAPSE) {
                    supportedCycle.add(VideoResolutionOption.QHD_2K)
                }
                supportedCycle.add(VideoResolutionOption.FHD_1080P)
                supportedCycle.add(VideoResolutionOption.HD_720P)
                val curIdx = supportedCycle.indexOf(settings.videoResolution)
                val nextRes = supportedCycle[(curIdx + 1) % supportedCycle.size]
                settings = settings.copy(videoResolution = nextRes)
                settingsStore.save(settings)
                controller?.updateSettings(settings, requiresSessionRebuild = true)
                syncTopBarUi()
                val label = if (nextRes == VideoResolutionOption.AUTO_MAX) {
                    val best = lens?.autoMaxVideoProfile
                    "Video: Auto Max (${best?.size?.height ?: 1080}p ${best?.maxFps ?: 30}fps)"
                } else {
                    "Video: ${nextRes.label}"
                }
                showFeedback(label)
            } else {
                val nextRatio = when (settings.aspectRatio) {
                    AspectRatioOption.RATIO_4_3 -> AspectRatioOption.RATIO_16_9
                    AspectRatioOption.RATIO_16_9 -> AspectRatioOption.RATIO_1_1
                    AspectRatioOption.RATIO_1_1 -> AspectRatioOption.RATIO_4_3
                }
                settings = settings.copy(aspectRatio = nextRatio)
                settingsStore.save(settings)
                binding.overlayView.showSquareMask = false
                binding.glPreviewView.setTargetAspectRatio(nextRatio, videoMode = false)
                controller?.updateSettings(settings, requiresSessionRebuild = true)
                syncTopBarUi()
                showFeedback("Aspect Ratio: ${nextRatio.label}")
            }
        }

        binding.btnHiResTogglePill.setOnClickListener {
            if (controller?.isRecording == true) return@setOnClickListener
            val next = !settings.enableHiResPhoto
            settings = settings.copy(enableHiResPhoto = next)
            settingsStore.save(settings)
            binding.rootLayout.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            syncTopBarUi()
            updateStatusPillText()
            controller?.updateSettings(settings, requiresSessionRebuild = true)
            val maxMp = currentLens?.maxPhotoMegapixelsRounded ?: 50
            showFeedback(
                if (next) "${maxMp}MP Ultra-HD ON (Full Native Pixels, Zero Downscale)"
                else "12MP Silky 3-Frame AI Mode"
            )
        }

        binding.btnEvResetPill.setOnClickListener {
            settings = settings.copy(exposureCompensation = 0)
            controller?.setExposureCompensation(0)
            binding.overlayView.hideFocusReticleImmediately()
            updateProChipLabels()
            syncEvResetPill()
            showFeedback("Exposure Reset (EV 0.0)")
        }

        binding.btnSettings.setOnClickListener {
            if (controller?.isRecording == true || isLongExpRunning) return@setOnClickListener
            openSettingsSheet()
        }

        // 3-Tab Studio Drawer Switcher (STYLES / PRO TUNE / 3D LUTS)
        binding.tabStudioStyles.setOnClickListener { selectStudioTab(StudioTab.STYLES) }
        binding.tabStudioTune.setOnClickListener { selectStudioTab(StudioTab.TUNE) }
        binding.tabStudioLuts.setOnClickListener { selectStudioTab(StudioTab.LUTS) }

        binding.filterIntensitySeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                settings = settings.copy(filterIntensity = progress)
                binding.txtFilterIntensityValue.text = "$progress%"
                binding.glPreviewView.setFilter(settings.photoFilter, progress / 100f)
                controller?.updateSettings(settings, requiresSessionRebuild = false)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) { settingsStore.save(settings) }
        })

        binding.btnStudioTuneReset.setOnClickListener {
            settings = settings.copy(proColorGrade = ProColorGrade.NEUTRAL)
            settingsStore.save(settings)
            syncStudioTuneSlider()
            applyActivePreviewFilterAndOverlays()
            controller?.updateSettings(settings, requiresSessionRebuild = false)
            showFeedback("Pro Color Studio Reset")
        }

        binding.studioTuneSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || isUpdatingSliderProgrammatically) return
                val centered = (progress - 50) / 50f
                val g = settings.proColorGrade
                val updated = when (activeTuneParam) {
                    StudioTuneParam.EXPOSURE -> g.copy(exposure = centered * 1.0f)
                    StudioTuneParam.CONTRAST -> g.copy(contrast = centered * 0.40f)
                    StudioTuneParam.HIGHLIGHTS -> g.copy(highlights = centered * 0.50f)
                    StudioTuneParam.SHADOWS -> g.copy(shadows = centered * 0.50f)
                    StudioTuneParam.SATURATION -> g.copy(saturation = centered * 0.50f)
                    StudioTuneParam.WARMTH -> g.copy(warmth = centered * 0.50f)
                    StudioTuneParam.TINT -> g.copy(tint = centered * 0.50f)
                }
                settings = settings.copy(proColorGrade = updated)
                syncStudioTuneValueLabel()
                applyActivePreviewFilterAndOverlays()
                controller?.updateSettings(settings, requiresSessionRebuild = false)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) { settingsStore.save(settings) }
        })

        binding.studioLutSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                settings = settings.copy(lutIntensity = progress)
                binding.txtStudioLutVal.text = "$progress%"
                applyActivePreviewFilterAndOverlays()
                controller?.updateSettings(settings, requiresSessionRebuild = false)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) { settingsStore.save(settings) }
        })

        // Contextual Portrait Aperture Slider (f/1.4 – f/8.0)
        binding.portraitApertureSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val fStop = (1.4f + progress * 0.1f).coerceIn(1.4f, 8.0f)
                settings = settings.copy(portraitAperture = fStop)
                binding.txtPortraitApertureVal.text = String.format(Locale.US, "f/%.1f", fStop)
                binding.glPreviewView.setPortraitPreview(true, fStop)
                controller?.updateSettings(settings, requiresSessionRebuild = false)
                updateStatusPillText()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) { settingsStore.save(settings) }
        })

        // 8-Mode Studio Strip
        binding.modeNight.setOnClickListener { selectCameraMode(CameraMode.NIGHT) }
        binding.modeHdr.setOnClickListener { selectCameraMode(CameraMode.HDR_PLUS) }
        binding.modePortrait.setOnClickListener { selectCameraMode(CameraMode.PORTRAIT) }
        binding.modePhoto.setOnClickListener { selectCameraMode(CameraMode.PHOTO) }
        binding.modeVideo.setOnClickListener { selectCameraMode(CameraMode.VIDEO) }
        binding.modeTimeLapse.setOnClickListener { selectCameraMode(CameraMode.TIMELAPSE) }
        binding.modeLongExp.setOnClickListener { selectCameraMode(CameraMode.LONG_EXP) }
        binding.modePro.setOnClickListener { selectCameraMode(CameraMode.PRO) }

        // Shutter Deck
        binding.btnShutter.setOnClickListener { onShutterPressed() }
        binding.btnPauseResume.setOnClickListener { controller?.togglePauseVideoRecording() }
        binding.btnFlipCamera.setOnClickListener { flipFrontRearCamera() }
        binding.galleryContainer.setOnClickListener { openLastSavedMedia() }

        // Pro Controls (+ AEB & Manual Kelvin WB)
        binding.proChipIso.setOnClickListener { selectProControl(ProControl.ISO) }
        binding.proChipShutter.setOnClickListener { selectProControl(ProControl.SHUTTER) }
        binding.proChipFocus.setOnClickListener { selectProControl(ProControl.FOCUS) }
        binding.proChipEv.setOnClickListener { selectProControl(ProControl.EV) }
        binding.proChipWb.setOnClickListener { selectProControl(ProControl.WB) }
        binding.proChipAeb.setOnClickListener {
            val nextAeb = when (settings.aebMode) {
                AebMode.OFF -> AebMode.AEB_3
                AebMode.AEB_3 -> AebMode.AEB_5
                AebMode.AEB_5 -> AebMode.OFF
            }
            settings = settings.copy(aebMode = nextAeb)
            settingsStore.save(settings)
            controller?.updateSettings(settings, requiresSessionRebuild = false)
            updateProChipLabels()
            updateStatusPillText()
            showFeedback(if (nextAeb == AebMode.OFF) "AEB Bracketing OFF" else "AEB Bracketing: ${nextAeb.label}")
        }

        binding.btnProAutoReset.setOnClickListener { resetActiveProControl() }
        setupProSeekBar()
        setupProWhiteBalanceRow()
        setupProKelvinSlider()
    }

    private fun selectStudioTab(tab: StudioTab) {
        activeStudioTab = tab
        binding.studioStylesContent.visibility = if (tab == StudioTab.STYLES) View.VISIBLE else View.GONE
        binding.studioTuneContent.visibility = if (tab == StudioTab.TUNE) View.VISIBLE else View.GONE
        binding.studioLutsContent.visibility = if (tab == StudioTab.LUTS) View.VISIBLE else View.GONE
        styleStudioTab(binding.tabStudioStyles, tab == StudioTab.STYLES)
        styleStudioTab(binding.tabStudioTune, tab == StudioTab.TUNE)
        styleStudioTab(binding.tabStudioLuts, tab == StudioTab.LUTS)
        if (tab == StudioTab.TUNE) syncStudioTuneSlider()
        if (tab == StudioTab.LUTS) buildStudioLutPills()
    }

    private fun styleStudioTab(tv: TextView, selected: Boolean) {
        if (selected) {
            tv.setBackgroundResource(R.drawable.bg_pill_amber)
            tv.setTextColor(ContextCompat.getColor(this, R.color.amber_accent))
        } else {
            tv.background = null
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun buildFilterPills() {
        val row = binding.filterPillRow
        row.removeAllViews()
        val density = resources.displayMetrics.density
        val dotSizePx = (8f * density).roundToInt().coerceAtLeast(10)
        val dotStrokePx = (1f * density).roundToInt().coerceAtLeast(1)
        val padH = (10f * density).roundToInt()
        val padV = (4f * density).roundToInt()
        val dotGap = (5f * density).roundToInt()

        PhotoStyleFilter.entries.forEach { style ->
            val swatchDot = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(style.swatchColor)
                setStroke(dotStrokePx, 0xCCFFFFFF.toInt())
                setBounds(0, 0, dotSizePx, dotSizePx)
            }
            val tv = TextView(this).apply {
                text = style.displayName
                textSize = 11f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padH, padV, padH, padV)
                compoundDrawablePadding = dotGap
                setCompoundDrawablesRelative(swatchDot, null, null, null)
                tag = style
                setOnClickListener { selectPhotoFilter(style) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4; marginEnd = 4 }
            row.addView(tv, lp)
        }
    }

    private fun buildStudioTunePills() {
        val row = binding.studioTunePillRow
        row.removeAllViews()
        val d = resources.displayMetrics.density
        StudioTuneParam.entries.forEach { param ->
            val tv = TextView(this).apply {
                text = param.label
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                tag = param
                setOnClickListener {
                    activeTuneParam = param
                    syncStudioTunePills()
                    syncStudioTuneSlider()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4; marginEnd = 4 }
            row.addView(tv, lp)
        }
        syncStudioTunePills()
    }

    private fun syncStudioTunePills() {
        for (i in 0 until binding.studioTunePillRow.childCount) {
            val tv = binding.studioTunePillRow.getChildAt(i) as? TextView ?: continue
            styleZoomPill(tv, tv.tag == activeTuneParam)
        }
    }

    private fun syncStudioTuneSlider() {
        isUpdatingSliderProgrammatically = true
        val g = settings.proColorGrade
        val progress = when (activeTuneParam) {
            StudioTuneParam.EXPOSURE -> (50 + (g.exposure / 1.0f) * 50f).roundToInt()
            StudioTuneParam.CONTRAST -> (50 + (g.contrast / 0.40f) * 50f).roundToInt()
            StudioTuneParam.HIGHLIGHTS -> (50 + (g.highlights / 0.50f) * 50f).roundToInt()
            StudioTuneParam.SHADOWS -> (50 + (g.shadows / 0.50f) * 50f).roundToInt()
            StudioTuneParam.SATURATION -> (50 + (g.saturation / 0.50f) * 50f).roundToInt()
            StudioTuneParam.WARMTH -> (50 + (g.warmth / 0.50f) * 50f).roundToInt()
            StudioTuneParam.TINT -> (50 + (g.tint / 0.50f) * 50f).roundToInt()
        }.coerceIn(0, 100)
        binding.studioTuneSeekBar.progress = progress
        syncStudioTuneValueLabel()
        isUpdatingSliderProgrammatically = false
    }

    private fun syncStudioTuneValueLabel() {
        val g = settings.proColorGrade
        binding.txtStudioTuneVal.text = when (activeTuneParam) {
            StudioTuneParam.EXPOSURE -> String.format(Locale.US, "%+.1f", g.exposure)
            StudioTuneParam.CONTRAST -> String.format(Locale.US, "%+d", (g.contrast * 100).roundToInt())
            StudioTuneParam.HIGHLIGHTS -> String.format(Locale.US, "%+d", (g.highlights * 100).roundToInt())
            StudioTuneParam.SHADOWS -> String.format(Locale.US, "%+d", (g.shadows * 100).roundToInt())
            StudioTuneParam.SATURATION -> String.format(Locale.US, "%+d", (g.saturation * 100).roundToInt())
            StudioTuneParam.WARMTH -> String.format(Locale.US, "%+d", (g.warmth * 100).roundToInt())
            StudioTuneParam.TINT -> String.format(Locale.US, "%+d", (g.tint * 100).roundToInt())
        }
    }

    private fun buildStudioLutPills() {
        val row = binding.studioLutPillRow
        row.removeAllViews()
        val d = resources.displayMetrics.density

        fun addLutPill(label: String, selected: Boolean, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                styleZoomPill(this, selected)
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4; marginEnd = 4 }
            row.addView(tv, lp)
        }

        addLutPill("+ .cube", false) {
            importLutLauncher.launch(arrayOf("*/*"))
        }
        addLutPill("Off", settings.activeLutId == CubeLutEngine.LUT_NONE_ID) {
            resolvedActiveLut = null
            settings = settings.copy(activeLutId = CubeLutEngine.LUT_NONE_ID)
            settingsStore.save(settings)
            buildStudioLutPills()
            applyActivePreviewFilterAndOverlays()
            controller?.updateSettings(settings, requiresSessionRebuild = false)
            updateStatusPillText()
            showFeedback("3D LUT Off")
        }
        CubeLutEngine.listAvailableLuts(this).forEach { lut ->
            addLutPill(lut.title, settings.activeLutId == lut.id) {
                resolvedActiveLut = lut
                settings = settings.copy(activeLutId = lut.id)
                settingsStore.save(settings)
                buildStudioLutPills()
                applyActivePreviewFilterAndOverlays()
                controller?.updateSettings(settings, requiresSessionRebuild = false)
                updateStatusPillText()
                showFeedback("3D LUT: ${lut.title}")
            }
        }
        val showLutMix = settings.activeLutId != CubeLutEngine.LUT_NONE_ID
        binding.studioLutIntensityRow.visibility = if (showLutMix) View.VISIBLE else View.GONE
        binding.studioLutSeekBar.progress = settings.lutIntensity
        binding.txtStudioLutVal.text = "${settings.lutIntensity}%"
    }

    private fun buildTimeLapseChips() {
        val row = binding.timeLapseChipRow
        row.removeAllViews()
        val d = resources.displayMetrics.density
        TimeLapseInterval.entries.forEach { interval ->
            val tv = TextView(this).apply {
                text = interval.label
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                tag = interval
                setOnClickListener {
                    settings = settings.copy(timeLapseInterval = interval)
                    settingsStore.save(settings)
                    syncContextualModePanels()
                    controller?.updateSettings(settings, requiresSessionRebuild = false)
                    updateStatusPillText()
                    showFeedback("Time-Lapse: ${interval.label}")
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4; marginEnd = 4 }
            row.addView(tv, lp)
        }
    }

    private fun buildLongExpChips() {
        val row = binding.longExpChipRow
        row.removeAllViews()
        val d = resources.displayMetrics.density
        LongExpStyle.entries.forEach { st ->
            val tv = TextView(this).apply {
                text = st.label
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                tag = st
                setOnClickListener {
                    settings = settings.copy(longExpStyle = st)
                    settingsStore.save(settings)
                    syncContextualModePanels()
                    controller?.updateSettings(settings, requiresSessionRebuild = false)
                    updateStatusPillText()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4; marginEnd = 4 }
            row.addView(tv, lp)
        }
        LongExpDuration.entries.forEach { dur ->
            val tv = TextView(this).apply {
                text = dur.label
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                tag = dur
                setOnClickListener {
                    settings = settings.copy(longExpDuration = dur)
                    settingsStore.save(settings)
                    syncContextualModePanels()
                    controller?.updateSettings(settings, requiresSessionRebuild = false)
                    updateStatusPillText()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4; marginEnd = 4 }
            row.addView(tv, lp)
        }
    }

    private fun syncContextualModePanels() {
        val isRecordingOrLongExp = controller?.isRecording == true || isLongExpRunning
        binding.portraitPanel.visibility = if (!isRecordingOrLongExp && settings.mode == CameraMode.PORTRAIT) View.VISIBLE else View.GONE
        binding.timeLapsePanel.visibility = if (!isRecordingOrLongExp && settings.mode == CameraMode.TIMELAPSE) View.VISIBLE else View.GONE
        binding.longExpPanel.visibility = if (!isRecordingOrLongExp && settings.mode == CameraMode.LONG_EXP) View.VISIBLE else View.GONE

        if (settings.mode == CameraMode.PORTRAIT) {
            val prog = ((settings.portraitAperture - 1.4f) * 10f).roundToInt().coerceIn(0, 66)
            binding.portraitApertureSeekBar.progress = prog
            binding.txtPortraitApertureVal.text = String.format(Locale.US, "f/%.1f", settings.portraitAperture)
        }
        for (i in 0 until binding.timeLapseChipRow.childCount) {
            val tv = binding.timeLapseChipRow.getChildAt(i) as? TextView ?: continue
            styleZoomPill(tv, tv.tag == settings.timeLapseInterval)
        }
        for (i in 0 until binding.longExpChipRow.childCount) {
            val tv = binding.longExpChipRow.getChildAt(i) as? TextView ?: continue
            val isSelected = tv.tag == settings.longExpStyle || tv.tag == settings.longExpDuration
            styleZoomPill(tv, isSelected)
        }
    }

    private fun applyActivePreviewFilterAndOverlays() {
        val videoUsesDirectRaw = settings.mode == CameraMode.VIDEO &&
            (!settings.enableCinemaGpuVideo || (settings.enableHdr10Video && currentLens?.supportsHdr10Video == true))
        if (videoUsesDirectRaw) {
            binding.glPreviewView.setFilter(PhotoStyleFilter.ORIGINAL, 0f)
            binding.glPreviewView.setSmoothness(SmoothnessLevel.OFF)
            binding.glPreviewView.setProColorGrade(ProColorGrade.NEUTRAL)
            binding.glPreviewView.setCubeLut(null, 0f)
        } else {
            binding.glPreviewView.setFilter(settings.photoFilter, settings.filterIntensity / 100f)
            binding.glPreviewView.setSmoothness(settings.smoothnessLevel)
            binding.glPreviewView.setProColorGrade(settings.effectiveColorGrade())
            binding.glPreviewView.setCubeLut(resolvedActiveLut, settings.lutIntensity / 100f)
        }
        binding.glPreviewView.setPortraitPreview(
            enabled = settings.mode == CameraMode.PORTRAIT,
            fNumber = settings.portraitAperture
        )
        val showPeaking = settings.mode == CameraMode.PRO &&
            (settings.enableFocusPeaking || settings.manualFocusDistance != null)
        binding.glPreviewView.setProOverlays(
            focusPeaking = showPeaking,
            zebraStripes = settings.enableZebraStripes,
            falseColor = settings.enableFalseColor
        )
        binding.overlayView.showFalseColorLegend = settings.enableFalseColor
        binding.overlayView.cinemaFrameGuide = settings.cinemaFrameGuide
        binding.overlayView.showAudioMeter = settings.enableAudioMeter && settings.mode == CameraMode.VIDEO
    }

    private fun selectPhotoFilter(style: PhotoStyleFilter) {
        settings = settings.copy(photoFilter = style)
        settingsStore.save(settings)
        binding.rootLayout.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        applyActivePreviewFilterAndOverlays()
        controller?.updateSettings(settings, requiresSessionRebuild = false)
        syncTopBarUi()
        syncFilterDrawerUi()
        updateStatusPillText()
        showFeedback("Style: ${style.displayName}")
    }

    private fun syncFilterDrawerUi() {
        val videoDirectRaw = settings.mode == CameraMode.VIDEO &&
            (!settings.enableCinemaGpuVideo || (settings.enableHdr10Video && currentLens?.supportsHdr10Video == true))
        val hideForOtherPanels = controller?.isRecording == true ||
            isLongExpRunning ||
            settings.mode == CameraMode.PRO ||
            videoDirectRaw
        val shouldShow = isFilterDrawerOpen && !hideForOtherPanels
        val drawer = binding.filterDrawer
        if (shouldShow && drawer.visibility != View.VISIBLE) {
            drawer.alpha = 0f
            drawer.translationY = 18f
            drawer.visibility = View.VISIBLE
            drawer.animate().alpha(1f).translationY(0f).setDuration(180L).start()
        } else if (!shouldShow && drawer.visibility == View.VISIBLE) {
            drawer.visibility = View.GONE
        }

        val showIntensity = settings.photoFilter != PhotoStyleFilter.ORIGINAL
        binding.filterIntensityRow.visibility = if (showIntensity) View.VISIBLE else View.GONE
        binding.filterIntensitySeekBar.progress = settings.filterIntensity
        binding.txtFilterIntensityValue.text = "${settings.filterIntensity}%"

        for (i in 0 until binding.filterPillRow.childCount) {
            val tv = binding.filterPillRow.getChildAt(i) as? TextView ?: continue
            styleZoomPill(tv, tv.tag == settings.photoFilter)
        }
    }

    private fun selectCameraMode(mode: CameraMode) {
        if (controller?.isRecording == true || isLongExpRunning || settings.mode == mode) return
        val prevWasVideo = settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE
        val nowIsVideo = mode == CameraMode.VIDEO || mode == CameraMode.TIMELAPSE
        val prevWasPhotoOrPro = settings.mode == CameraMode.PHOTO || settings.mode == CameraMode.PRO
        val nowIsPhotoOrPro = mode == CameraMode.PHOTO || mode == CameraMode.PRO

        settings = settings.copy(mode = mode, exposureCompensation = 0)
        settingsStore.save(settings)

        binding.rootLayout.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        binding.overlayView.hideFocusReticleImmediately()
        binding.glPreviewView.setTargetAspectRatio(settings.aspectRatio, videoMode = nowIsVideo)
        applyActivePreviewFilterAndOverlays()
        syncAllUiState()

        val needsRebuild = (prevWasVideo != nowIsVideo) ||
            ((settings.enableRawDng || settings.enableHiResPhoto) && prevWasPhotoOrPro != nowIsPhotoOrPro)
        controller?.updateSettings(settings, requiresSessionRebuild = needsRebuild)

        val hint = when (mode) {
            CameraMode.HDR_PLUS -> "HDR+: OpenCV Align + Mertens Fusion · ${settings.photoFilter.displayName}"
            CameraMode.NIGHT -> "Night: OpenCV 4-Frame Silky Denoise · ${settings.sharpnessProfile.label}"
            CameraMode.PORTRAIT -> String.format(Locale.US, "AI Portrait Bokeh (f/%.1f) — tap subject to focus", settings.portraitAperture)
            CameraMode.TIMELAPSE -> "Time-Lapse: ${settings.timeLapseInterval.label} · 30fps Cinema MP4"
            CameraMode.LONG_EXP -> "Long Exposure: ${settings.longExpStyle.label} (${settings.longExpDuration.label}) — hold steady!"
            CameraMode.PRO -> "Pro: Manual ISO, Shutter, MF, Kelvin WB & AEB Bracketing"
            CameraMode.VIDEO -> if (settings.enableCinemaGpuVideo) {
                "Cinema Video: Zero-Stretch GPU · ${settings.photoFilter.displayName} · ${settings.smoothnessLevel.shortBadge}"
            } else {
                "Video: Direct HAL ${settings.videoCodec.shortLabel}"
            }
            CameraMode.PHOTO -> if (settings.enableHiResPhoto) {
                val mp = currentLens?.maxPhotoMegapixelsRounded ?: 50
                "${mp}MP Ultra-HD · ${settings.photoFilter.displayName} · ${settings.smoothnessLevel.shortBadge}"
            } else if (settings.enableAiEngine) {
                "Silky Photonic: ${settings.photoFilter.displayName} · ${settings.smoothnessLevel.label}"
            } else {
                "Photo: ${settings.photoFilter.displayName}"
            }
        }
        showFeedback(hint)
    }

    private fun onShutterPressed() {
        val ctrl = controller ?: return
        binding.btnShutter.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)

        binding.shutterInner.animate().scaleX(0.86f).scaleY(0.86f).setDuration(75L).withEndAction {
            binding.shutterInner.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
        }.start()

        if (settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE) {
            if (ctrl.isRecording) {
                if (settings.enableShutterSound) {
                    try { mediaActionSound?.play(MediaActionSound.STOP_VIDEO_RECORDING) } catch (_: Exception) {}
                }
                ctrl.stopVideoRecording()
            } else {
                if (settings.enableShutterSound) {
                    try { mediaActionSound?.play(MediaActionSound.START_VIDEO_RECORDING) } catch (_: Exception) {}
                }
                liveTimeLapseFrames = 0
                ctrl.startVideoRecording()
            }
            return
        }

        if (settings.mode == CameraMode.LONG_EXP && ctrl.isLongExposureActive) {
            ctrl.stopLongExposureEarly()
            return
        }

        if (settings.timerSeconds > 0) {
            startPhotoCountdown(settings.timerSeconds)
        } else {
            ctrl.capturePhoto()
        }
    }

    private fun startPhotoCountdown(seconds: Int) {
        countdownTimer?.cancel()
        binding.countdownText.visibility = View.VISIBLE
        countdownTimer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = ((millisUntilFinished + 500L) / 1000L).toInt().coerceAtLeast(1)
                binding.countdownText.text = sec.toString()
                binding.countdownText.scaleX = 1.35f
                binding.countdownText.scaleY = 1.35f
                binding.countdownText.animate().scaleX(1f).scaleY(1f).setDuration(260L).start()
            }

            override fun onFinish() {
                binding.countdownText.visibility = View.GONE
                controller?.capturePhoto()
            }
        }.start()
    }

    private fun flipFrontRearCamera() {
        if (controller?.isRecording == true || isLongExpRunning) return
        val profile = cameraProfile ?: return
        val nextLens = if (isFrontActive) profile.primaryBackLens else profile.frontLens
        if (nextLens == null) {
            showFeedback("Alternate camera not available")
            return
        }
        isSuperMacroAssistActive = false
        controller?.setSuperMacroAssist(false)
        isFrontActive = nextLens.isFrontFacing
        currentLens = nextLens
        settings = settings.copy(exposureCompensation = 0)
        binding.overlayView.hideFocusReticleImmediately()
        syncEvResetPill()
        binding.btnFlipCamera.animate().rotationBy(180f).setDuration(260L).start()
        rebuildZoomPills()
        openActiveLens(resetZoom = true)
    }

    private data class LensPillTag(
        val lensId: String,
        val zoomValue: Float,
        val isMacroAssist: Boolean = false
    )

    private fun rebuildZoomPills() {
        val container = binding.zoomBarContainer
        container.removeAllViews()
        val profile = cameraProfile ?: return
        val active = currentLens ?: return

        if (isFrontActive) {
            addZoomPill("1×", LensPillTag(active.cameraId, 1.0f), isSelected = true)
            if (active.maxZoom >= 2.0f) {
                addZoomPill("2×", LensPillTag(active.cameraId, 2.0f), isSelected = false)
            }
            return
        }

        val mainLens = profile.primaryBackLens ?: active
        val ultraWide = profile.switchableBackLenses.firstOrNull {
            it.role == LensRole.ULTRA_WIDE && !blockedAuxCameraIds.contains(it.cameraId)
        }
        val tele = profile.switchableBackLenses.firstOrNull {
            it.role == LensRole.TELE && !blockedAuxCameraIds.contains(it.cameraId)
        }
        val physicalMacro = profile.switchableBackLenses.firstOrNull {
            it.role == LensRole.MACRO && !blockedAuxCameraIds.contains(it.cameraId)
        }

        if (ultraWide != null) {
            addZoomPill(
                "0.6×",
                LensPillTag(ultraWide.cameraId, 1.0f),
                isSelected = active.cameraId == ultraWide.cameraId && !isSuperMacroAssistActive
            )
        } else if (mainLens.minZoom <= 0.7f) {
            addZoomPill(
                "0.6×",
                LensPillTag(mainLens.cameraId, mainLens.minZoom),
                isSelected = false
            )
        }

        addZoomPill(
            "1×",
            LensPillTag(mainLens.cameraId, 1.0f),
            isSelected = active.cameraId == mainLens.cameraId && !isSuperMacroAssistActive
        )

        if (mainLens.maxZoom >= 2.0f) {
            addZoomPill("2×", LensPillTag(mainLens.cameraId, 2.0f), isSelected = false)
        }
        if (tele != null) {
            addZoomPill(
                "3×",
                LensPillTag(tele.cameraId, 1.0f),
                isSelected = active.cameraId == tele.cameraId && !isSuperMacroAssistActive
            )
        } else if (mainLens.maxZoom >= 3.0f) {
            // Redmi Note 14 108MP 3× lossless in-sensor zoom preset
            addZoomPill("3×", LensPillTag(mainLens.cameraId, 3.0f), isSelected = false)
        }

        if (physicalMacro != null) {
            addZoomPill(
                "M",
                LensPillTag(physicalMacro.cameraId, 1.0f),
                isSelected = active.cameraId == physicalMacro.cameraId,
                isMacroButton = true
            )
        } else {
            // Always provide Super Macro close-focus 2× on Main 108MP when HyperOS hides/restricts 2MP aux ID
            addZoomPill(
                "M",
                LensPillTag(mainLens.cameraId, 2.0f.coerceAtMost(mainLens.maxZoom), isMacroAssist = true),
                isSelected = isSuperMacroAssistActive,
                isMacroButton = true
            )
        }
    }

    private fun addZoomPill(
        label: String,
        pillTag: LensPillTag,
        isSelected: Boolean,
        isMacroButton: Boolean = false
    ) {
        val d = resources.displayMetrics.density
        val tv = TextView(this).apply {
            text = if (isMacroButton) "" else label
            textSize = 11f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = (30 * d).roundToInt()
            minHeight = (30 * d).roundToInt()
            val padH = if (isMacroButton) (7 * d).roundToInt() else (9 * d).roundToInt()
            setPadding(padH, (4 * d).roundToInt(), padH, (4 * d).roundToInt())
            if (isMacroButton) {
                val icon = ContextCompat.getDrawable(context, R.drawable.ic_macro)?.mutate()
                val sz = (15 * d).roundToInt()
                icon?.setBounds(0, 0, sz, sz)
                setCompoundDrawablesRelative(icon, null, null, null)
            }
            tag = pillTag
            styleLensPill(this, isSelected, isMacroButton)
            setOnClickListener {
                binding.rootLayout.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                if ((controller?.isRecording == true || isLongExpRunning) && pillTag.lensId != currentLens?.cameraId) {
                    showFeedback("Stop recording to switch physical lens")
                    return@setOnClickListener
                }
                val profile = cameraProfile ?: return@setOnClickListener
                isSuperMacroAssistActive = pillTag.isMacroAssist
                controller?.setSuperMacroAssist(pillTag.isMacroAssist)

                if (pillTag.lensId != currentLens?.cameraId) {
                    val target = (profile.backLenses + listOfNotNull(profile.frontLens))
                        .firstOrNull { it.cameraId == pillTag.lensId } ?: return@setOnClickListener
                    currentLens = target
                    isFrontActive = target.isFrontFacing
                    openActiveLens(resetZoom = true)
                    if (pillTag.zoomValue != 1.0f) {
                        mainHandler.postDelayed({ controller?.setZoomRatio(pillTag.zoomValue) }, 220L)
                    }
                    showFeedback(
                        when (target.role) {
                            LensRole.ULTRA_WIDE -> "0.6× Ultra-Wide (${target.maxPhotoMegapixelsRounded}MP)"
                            LensRole.MACRO -> "Dedicated Macro Lens (4cm Close-Up)"
                            LensRole.TELE -> "3× Telephoto Lens"
                            else -> "1× Main ${target.maxPhotoMegapixelsRounded}MP"
                        }
                    )
                } else {
                    controller?.setZoomRatio(pillTag.zoomValue)
                    if (pillTag.isMacroAssist) {
                        showFeedback("Super Macro (2× Close-Focus · Main 108MP)")
                    }
                }
                highlightActiveZoom(pillTag.zoomValue, pillTag.lensId, pillTag.isMacroAssist)
            }
        }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            (30 * d).roundToInt()
        ).apply { marginStart = (2 * d).roundToInt(); marginEnd = (2 * d).roundToInt() }
        binding.zoomBarContainer.addView(tv, params)
    }

    private fun highlightActiveZoom(
        zoomValue: Float,
        lensId: String? = currentLens?.cameraId,
        macroAssist: Boolean = isSuperMacroAssistActive
    ) {
        val container = binding.zoomBarContainer
        var matchedAny = false
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) as? TextView ?: continue
            val pillTag = child.tag as? LensPillTag ?: continue
            val isMacroBtn = pillTag.isMacroAssist || child.text.isEmpty()
            val isMatch = if (macroAssist) {
                pillTag.isMacroAssist
            } else {
                !pillTag.isMacroAssist &&
                    pillTag.lensId == lensId &&
                    kotlin.math.abs(pillTag.zoomValue - zoomValue) < 0.25f
            }
            if (isMatch) matchedAny = true
            styleLensPill(child, isMatch, isMacroBtn)
        }
        if (!matchedAny) {
            binding.statusPill.text = String.format(Locale.US, "ZOOM  %.1f×", zoomValue)
        } else {
            updateStatusPillText()
        }
    }

    private fun styleLensPill(tv: TextView, selected: Boolean, isMacroButton: Boolean) {
        val activeColor = ContextCompat.getColor(this, R.color.amber_accent)
        val idleColor = ContextCompat.getColor(this, R.color.text_primary)
        if (selected) {
            tv.setBackgroundResource(R.drawable.bg_lens_active_circle)
            tv.setTextColor(activeColor)
        } else {
            tv.background = null
            tv.setTextColor(idleColor)
        }
        if (isMacroButton) {
            tv.compoundDrawablesRelative.firstOrNull()?.setTint(if (selected) activeColor else idleColor)
        }
    }

    private fun styleZoomPill(tv: TextView, selected: Boolean) {
        if (selected) {
            tv.setBackgroundResource(R.drawable.bg_pill_amber)
            tv.setTextColor(ContextCompat.getColor(this, R.color.amber_accent))
        } else {
            tv.background = null
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // PRO MANUAL CONTROLS (ISO / SHUTTER / FOCUS / EV / WB+KELVIN / AEB)
    // ═══════════════════════════════════════════════════════════════

    private fun selectProControl(control: ProControl) {
        activeProControl = control
        val lens = currentLens
        val isWb = control == ProControl.WB
        binding.proSliderRow.visibility = if (isWb) View.GONE else View.VISIBLE
        binding.proWbContainer.visibility = if (isWb) View.VISIBLE else View.GONE

        if (!isWb && lens != null) {
            if ((control == ProControl.ISO || control == ProControl.SHUTTER) && !lens.supportsManualSensor) {
                showFeedback("Manual ISO/Shutter not exposed on this lens HAL")
            } else if (control == ProControl.FOCUS && !lens.supportsManualFocus) {
                showFeedback("Manual Focus not supported on this fixed-focus lens")
            }
        }
        syncProControlsUi()
    }

    private fun setupProSeekBar() {
        binding.proSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || isUpdatingSliderProgrammatically) return
                val lens = currentLens ?: return
                val fraction = progress / 100f

                when (activeProControl) {
                    ProControl.ISO -> {
                        val range = lens.isoRange ?: return
                        val minLn = ln(range.lower.coerceAtLeast(1).toDouble())
                        val maxLn = ln(range.upper.coerceAtLeast(range.lower + 1).toDouble())
                        val iso = exp(minLn + fraction * (maxLn - minLn)).roundToInt()
                            .coerceIn(range.lower, range.upper)
                        settings = settings.copy(manualIso = iso)
                        binding.txtProActiveValue.text = iso.toString()
                    }
                    ProControl.SHUTTER -> {
                        val range = lens.exposureTimeRangeNs ?: return
                        val minNs = range.lower.coerceAtLeast(100_000L)
                        val maxNs = range.upper.coerceAtMost(8_000_000_000L).coerceAtLeast(minNs + 1)
                        val expNs = exp(ln(minNs.toDouble()) + fraction * (ln(maxNs.toDouble()) - ln(minNs.toDouble())))
                            .toLong()
                            .coerceIn(minNs, maxNs)
                        settings = settings.copy(manualExposureNs = expNs)
                        binding.txtProActiveValue.text = CameraCapabilityInspector.formatShutterSpeed(expNs)
                    }
                    ProControl.FOCUS -> {
                        if (!lens.supportsManualFocus) return
                        val focusDist = fraction * lens.minFocusDistance
                        settings = settings.copy(manualFocusDistance = focusDist)
                        binding.txtProActiveValue.text = if (fraction < 0.05f) "∞" else String.format(Locale.US, "%.1fD", focusDist)
                        applyActivePreviewFilterAndOverlays()
                    }
                    ProControl.EV -> {
                        val minEv = lens.evRange.lower
                        val maxEv = lens.evRange.upper
                        val ev = (minEv + fraction * (maxEv - minEv)).roundToInt().coerceIn(minEv, maxEv)
                        settings = settings.copy(exposureCompensation = ev)
                        val stops = ev * lens.evStep
                        binding.txtProActiveValue.text = String.format(Locale.US, "%+.1f", stops)
                        syncEvResetPill()
                    }
                    ProControl.WB -> return
                }

                updateProChipLabels()
                controller?.updateSettings(settings, requiresSessionRebuild = false)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun setupProWhiteBalanceRow() {
        val row = binding.proWbRow
        row.removeAllViews()
        WhiteBalanceOption.entries.forEach { wb ->
            val tv = TextView(this).apply {
                text = wb.label
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding(14, 10, 14, 10)
                tag = wb
                setOnClickListener {
                    settings = settings.copy(whiteBalance = wb, manualKelvinWb = null)
                    applyActivePreviewFilterAndOverlays()
                    controller?.updateSettings(settings, requiresSessionRebuild = false)
                    syncProControlsUi()
                }
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(tv, lp)
        }
    }

    private fun setupProKelvinSlider() {
        binding.proKelvinSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || isUpdatingSliderProgrammatically) return
                val kelvin = (2500 + progress * 100).coerceIn(2500, 8500)
                settings = settings.copy(manualKelvinWb = kelvin)
                binding.txtProKelvinVal.text = "${kelvin}K"
                updateProChipLabels()
                applyActivePreviewFilterAndOverlays()
                controller?.updateSettings(settings, requiresSessionRebuild = false)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
    }

    private fun resetActiveProControl() {
        settings = when (activeProControl) {
            ProControl.ISO -> settings.copy(manualIso = null)
            ProControl.SHUTTER -> settings.copy(manualExposureNs = null)
            ProControl.FOCUS -> settings.copy(manualFocusDistance = null)
            ProControl.EV -> settings.copy(exposureCompensation = 0)
            ProControl.WB -> settings.copy(whiteBalance = WhiteBalanceOption.AUTO, manualKelvinWb = null)
        }
        controller?.updateSettings(settings, requiresSessionRebuild = false)
        syncProControlsUi()
        syncEvResetPill()
        applyActivePreviewFilterAndOverlays()
    }

    private fun syncProControlsUi() {
        val isPro = settings.mode == CameraMode.PRO
        binding.proPanel.visibility = if (isPro) View.VISIBLE else View.GONE
        binding.telemetryText.visibility = if (isPro || settings.enableHistogram) View.VISIBLE else View.GONE
        if (!isPro) return

        updateProChipLabels()

        val chips = mapOf(
            ProControl.ISO to binding.proChipIso,
            ProControl.SHUTTER to binding.proChipShutter,
            ProControl.FOCUS to binding.proChipFocus,
            ProControl.EV to binding.proChipEv,
            ProControl.WB to binding.proChipWb
        )
        chips.forEach { (ctrl, view) ->
            if (ctrl == activeProControl) {
                view.setBackgroundResource(R.drawable.bg_pill_amber)
                view.setTextColor(ContextCompat.getColor(this, R.color.amber_accent))
            } else {
                view.background = null
                view.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
        }
        if (settings.aebMode != AebMode.OFF) {
            binding.proChipAeb.setBackgroundResource(R.drawable.bg_pill_amber)
            binding.proChipAeb.setTextColor(ContextCompat.getColor(this, R.color.amber_accent))
        } else {
            binding.proChipAeb.background = null
            binding.proChipAeb.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }

        val lens = currentLens ?: return
        isUpdatingSliderProgrammatically = true
        when (activeProControl) {
            ProControl.ISO -> {
                val iso = settings.manualIso
                val range = lens.isoRange
                binding.txtProActiveValue.text = iso?.toString() ?: "AUTO"
                binding.proSeekBar.progress = if (iso != null && range != null) {
                    val minLn = ln(range.lower.coerceAtLeast(1).toDouble())
                    val maxLn = ln(range.upper.coerceAtLeast(range.lower + 1).toDouble())
                    (((ln(iso.toDouble()) - minLn) / (maxLn - minLn)) * 100.0).roundToInt().coerceIn(0, 100)
                } else 25
            }
            ProControl.SHUTTER -> {
                val expNs = settings.manualExposureNs
                val range = lens.exposureTimeRangeNs
                binding.txtProActiveValue.text = expNs?.let { CameraCapabilityInspector.formatShutterSpeed(it) } ?: "AUTO"
                binding.proSeekBar.progress = if (expNs != null && range != null) {
                    val minNs = range.lower.coerceAtLeast(100_000L)
                    val maxNs = range.upper.coerceAtMost(8_000_000_000L).coerceAtLeast(minNs + 1)
                    (((ln(expNs.toDouble()) - ln(minNs.toDouble())) / (ln(maxNs.toDouble()) - ln(minNs.toDouble()))) * 100.0)
                        .roundToInt().coerceIn(0, 100)
                } else 50
            }
            ProControl.FOCUS -> {
                val fd = settings.manualFocusDistance
                binding.txtProActiveValue.text = when {
                    fd == null -> "AUTO"
                    fd < 0.05f -> "∞"
                    else -> String.format(Locale.US, "%.1fD", fd)
                }
                binding.proSeekBar.progress = if (fd != null && lens.minFocusDistance > 0f) {
                    ((fd / lens.minFocusDistance) * 100f).roundToInt().coerceIn(0, 100)
                } else 0
            }
            ProControl.EV -> {
                val stops = settings.exposureCompensation * lens.evStep
                binding.txtProActiveValue.text = String.format(Locale.US, "%+.1f", stops)
                binding.proSeekBar.progress = (evToFraction(settings.exposureCompensation, lens) * 100f).roundToInt()
            }
            ProControl.WB -> {
                val k = settings.manualKelvinWb
                for (i in 0 until binding.proWbRow.childCount) {
                    val tv = binding.proWbRow.getChildAt(i) as? TextView ?: continue
                    val selected = k == null && tv.tag == settings.whiteBalance
                    styleZoomPill(tv, selected)
                }
                binding.proKelvinSeekBar.progress = if (k != null) ((k - 2500) / 100).coerceIn(0, 60) else 30
                binding.txtProKelvinVal.text = k?.let { "${it}K" } ?: "AUTO"
            }
        }
        isUpdatingSliderProgrammatically = false
    }

    private fun updateProChipLabels() {
        val lens = currentLens
        binding.proChipIso.text = "ISO\n${settings.manualIso?.toString() ?: "AUTO"}"
        binding.proChipShutter.text = "S\n${settings.manualExposureNs?.let { CameraCapabilityInspector.formatShutterSpeed(it) } ?: "AUTO"}"
        binding.proChipFocus.text = "MF\n${
            when {
                settings.manualFocusDistance == null -> "AUTO"
                settings.manualFocusDistance!! < 0.05f -> "∞"
                else -> String.format(Locale.US, "%.1f", settings.manualFocusDistance)
            }
        }"
        val evStops = settings.exposureCompensation * (lens?.evStep ?: (1f / 3f))
        binding.proChipEv.text = String.format(Locale.US, "EV\n%+.1f", evStops)
        binding.proChipWb.text = "WB\n${settings.manualKelvinWb?.let { "${it}K" } ?: settings.whiteBalance.label}"
        binding.proChipAeb.text = "AEB\n${settings.aebMode.shortBadge}"
    }

    private fun evToFraction(evIndex: Int, lens: CameraLensInfo): Float {
        val span = (lens.evRange.upper - lens.evRange.lower).coerceAtLeast(1)
        return ((evIndex - lens.evRange.lower).toFloat() / span.toFloat()).coerceIn(0f, 1f)
    }

    // ═══════════════════════════════════════════════════════════════
    // SETTINGS BOTTOM SHEET & HARDWARE DIAGNOSTICS REPORT
    // ═══════════════════════════════════════════════════════════════

    private fun openSettingsSheet() {
        val dialog = BottomSheetDialog(this, R.style.Theme_NoteCamPro_BottomSheet)
        val view = layoutInflater.inflate(R.layout.dialog_settings_sheet, null)
        dialog.setContentView(view)

        val lens = currentLens
        val profile = cameraProfile
        val txtSummary = view.findViewById<TextView>(R.id.txtHardwareSummaryBadge)
        val txtRearBreakdown = view.findViewById<TextView>(R.id.txtRearCamerasBreakdown)
        val autoBest = lens?.autoMaxVideoProfile
        val autoResLabel = autoBest?.let { if (it.size.height >= 2160) "4K" else "${it.size.height}p" } ?: "1080p"
        val autoFpsVal = autoBest?.maxFps ?: 30

        txtSummary.text = if (lens != null) {
            "${Build.MODEL} · Max Photo ${lens.maxPhotoMegapixelsRounded}MP · Auto-Max Video ${autoResLabel} ${autoFpsVal}fps"
        } else {
            Build.MODEL
        }
        txtRearBreakdown.text = if (profile != null) {
            "Rear Array: ${profile.buildRearCameraSummaryLine()}\nTap 'View Full Camera2 Hardware Diagnostics' below for all 3 lens specs."
        } else {
            "Inspecting rear camera array..."
        }

        // Video Resolution (Auto Max + hardware-verified tiers)
        val chipResAuto = view.findViewById<Chip>(R.id.chipResAuto)
        val chipRes4k = view.findViewById<Chip>(R.id.chipRes4k)
        val chipRes2k = view.findViewById<Chip>(R.id.chipRes2k)
        val chipRes1080 = view.findViewById<Chip>(R.id.chipRes1080)
        val chipRes720 = view.findViewById<Chip>(R.id.chipRes720)
        chipResAuto.text = "Auto Max ($autoResLabel)"
        if (lens != null && !lens.supports4kVideo) {
            chipRes4k.text = "4K (Unsupported)"
            chipRes4k.alpha = 0.5f
        }
        if (lens != null && !lens.supports2kVideo) {
            chipRes2k.text = "2K (Unsupported)"
            chipRes2k.alpha = 0.5f
        }
        val groupRes = view.findViewById<ChipGroup>(R.id.chipGroupVideoRes)
        when (settings.videoResolution) {
            VideoResolutionOption.AUTO_MAX -> chipResAuto.isChecked = true
            VideoResolutionOption.UHD_4K -> chipRes4k.isChecked = true
            VideoResolutionOption.QHD_2K -> chipRes2k.isChecked = true
            VideoResolutionOption.FHD_1080P -> chipRes1080.isChecked = true
            VideoResolutionOption.HD_720P -> chipRes720.isChecked = true
        }

        // FPS & Codec & Bitrate
        val chipFpsAuto = view.findViewById<Chip>(R.id.chipFpsAuto)
        val chipFps30 = view.findViewById<Chip>(R.id.chipFps30)
        val chipFps60 = view.findViewById<Chip>(R.id.chipFps60)
        chipFpsAuto.text = "Auto Max (${autoFpsVal}fps)"
        if (lens != null && !lens.supports60FpsVideo) {
            chipFps60.text = "60fps (Unsupported)"
            chipFps60.alpha = 0.5f
        }
        when (settings.videoFps) {
            VideoFpsOption.FPS_AUTO -> chipFpsAuto.isChecked = true
            VideoFpsOption.FPS_60 -> chipFps60.isChecked = true
            VideoFpsOption.FPS_30 -> chipFps30.isChecked = true
        }

        val chipHevc = view.findViewById<Chip>(R.id.chipCodecHevc)
        val chipAvc = view.findViewById<Chip>(R.id.chipCodecAvc)
        if (settings.videoCodec == VideoCodecOption.HEVC_H265) chipHevc.isChecked = true else chipAvc.isChecked = true

        val chipB15 = view.findViewById<Chip>(R.id.chipBitrate15)
        val chipB30 = view.findViewById<Chip>(R.id.chipBitrate30)
        val chipB50 = view.findViewById<Chip>(R.id.chipBitrate50)
        when (settings.videoBitrate) {
            VideoBitrateOption.MBPS_15 -> chipB15.isChecked = true
            VideoBitrateOption.MBPS_30 -> chipB30.isChecked = true
            VideoBitrateOption.MBPS_50 -> chipB50.isChecked = true
        }

        // AI / OpenCV Silky Photonic Engine Controls
        val swAi = view.findViewById<MaterialSwitch>(R.id.switchAiEngine).apply {
            isChecked = settings.enableAiEngine
        }
        val chipSmoothOff = view.findViewById<Chip>(R.id.chipSmoothOff)
        val chipSmoothNatural = view.findViewById<Chip>(R.id.chipSmoothNatural)
        val chipSmoothSilky = view.findViewById<Chip>(R.id.chipSmoothSilky)
        val chipSmoothCreamy = view.findViewById<Chip>(R.id.chipSmoothCreamy)
        when (settings.smoothnessLevel) {
            SmoothnessLevel.OFF -> chipSmoothOff.isChecked = true
            SmoothnessLevel.NATURAL -> chipSmoothNatural.isChecked = true
            SmoothnessLevel.IPHONE_SILKY -> chipSmoothSilky.isChecked = true
            SmoothnessLevel.ULTRA_CREAMY -> chipSmoothCreamy.isChecked = true
        }

        val chipSharpSoft = view.findViewById<Chip>(R.id.chipSharpSoft)
        val chipSharpBalanced = view.findViewById<Chip>(R.id.chipSharpBalanced)
        val chipSharpCrisp = view.findViewById<Chip>(R.id.chipSharpCrisp)
        when (settings.sharpnessProfile) {
            SharpnessProfile.NATURAL_SOFT -> chipSharpSoft.isChecked = true
            SharpnessProfile.BALANCED -> chipSharpBalanced.isChecked = true
            SharpnessProfile.CRISP -> chipSharpCrisp.isChecked = true
        }

        val chipAiNat = view.findViewById<Chip>(R.id.chipAiNatural)
        val chipAiBal = view.findViewById<Chip>(R.id.chipAiBalanced)
        val chipAiUltra = view.findViewById<Chip>(R.id.chipAiUltra)
        when (settings.aiStrength) {
            AiEnhanceStrength.NATURAL -> chipAiNat.isChecked = true
            AiEnhanceStrength.BALANCED -> chipAiBal.isChecked = true
            AiEnhanceStrength.ULTRA -> chipAiUltra.isChecked = true
        }
        val swMfPhoto = view.findViewById<MaterialSwitch>(R.id.switchMultiFramePhoto).apply {
            isChecked = settings.enableMultiFramePhoto
        }

        // JPEG Quality
        val chipJ90 = view.findViewById<Chip>(R.id.chipJpeg90)
        val chipJ95 = view.findViewById<Chip>(R.id.chipJpeg95)
        val chipJ98 = view.findViewById<Chip>(R.id.chipJpeg98)
        val chipJ100 = view.findViewById<Chip>(R.id.chipJpeg100)
        when (settings.jpegQuality) {
            in 0..92 -> chipJ90.isChecked = true
            in 93..96 -> chipJ95.isChecked = true
            in 97..99 -> chipJ98.isChecked = true
            else -> chipJ100.isChecked = true
        }

        // Grid, Cinema Frame Guide, Watermark Frame
        val chipGNone = view.findViewById<Chip>(R.id.chipGridNone)
        val chipGThirds = view.findViewById<Chip>(R.id.chipGridThirds)
        val chipGGolden = view.findViewById<Chip>(R.id.chipGridGolden)
        val chipGCross = view.findViewById<Chip>(R.id.chipGridCross)
        when (settings.gridType) {
            GridType.NONE -> chipGNone.isChecked = true
            GridType.THIRDS -> chipGThirds.isChecked = true
            GridType.GOLDEN -> chipGGolden.isChecked = true
            GridType.CROSSHAIR -> chipGCross.isChecked = true
        }

        val chipGuideNone = view.findViewById<Chip>(R.id.chipGuideNone)
        val chipGuide239 = view.findViewById<Chip>(R.id.chipGuide239)
        val chipGuide185 = view.findViewById<Chip>(R.id.chipGuide185)
        val chipGuide916 = view.findViewById<Chip>(R.id.chipGuide916)
        val chipGuideAction = view.findViewById<Chip>(R.id.chipGuideAction)
        when (settings.cinemaFrameGuide) {
            CinemaFrameGuide.NONE -> chipGuideNone.isChecked = true
            CinemaFrameGuide.SCOPE_239 -> chipGuide239.isChecked = true
            CinemaFrameGuide.FLAT_185 -> chipGuide185.isChecked = true
            CinemaFrameGuide.SOCIAL_916 -> chipGuide916.isChecked = true
            CinemaFrameGuide.ACTION_SAFE -> chipGuideAction.isChecked = true
        }

        val chipWmNone = view.findViewById<Chip>(R.id.chipWmNone)
        val chipWmLeica = view.findViewById<Chip>(R.id.chipWmLeica)
        val chipWmCinema = view.findViewById<Chip>(R.id.chipWmCinema)
        val chipWmMinimal = view.findViewById<Chip>(R.id.chipWmMinimal)
        when (settings.watermarkStyle) {
            WatermarkStyle.NONE -> chipWmNone.isChecked = true
            WatermarkStyle.LEICA_CLASSIC -> chipWmLeica.isChecked = true
            WatermarkStyle.CINEMA_DARK -> chipWmCinema.isChecked = true
            WatermarkStyle.MINIMAL_OVERLAY -> chipWmMinimal.isChecked = true
        }

        val swCinemaGpu = view.findViewById<MaterialSwitch>(R.id.switchCinemaGpuVideo).apply {
            isChecked = settings.enableCinemaGpuVideo
        }
        val swHdr10 = view.findViewById<MaterialSwitch>(R.id.switchHdr10Video).apply {
            isChecked = settings.enableHdr10Video
            if (lens != null && !lens.supportsHdr10Video) text = "10-bit HLG HDR Video (Not exposed by HAL)"
        }
        val swStab = view.findViewById<MaterialSwitch>(R.id.switchStabilization).apply {
            isChecked = settings.enableStabilization
        }
        val swHwHdr = view.findViewById<MaterialSwitch>(R.id.switchHardwareHdr).apply {
            isChecked = settings.enableHardwareHdr
        }
        val swRaw = view.findViewById<MaterialSwitch>(R.id.switchRawDng).apply {
            isChecked = settings.enableRawDng && (lens?.supportsRawDng == true)
            isEnabled = lens?.supportsRawDng == true
            if (lens?.supportsRawDng != true) text = "Save RAW (.DNG) + JPEG (Not exposed by HAL)"
        }
        val swHiRes = view.findViewById<MaterialSwitch>(R.id.switchHiResPhoto).apply {
            isChecked = settings.enableHiResPhoto
            if (lens != null && lens.maxPhotoMegapixelsRounded >= 24) {
                text = if (lens.ultraHiResPhotoSizes.isNotEmpty()) {
                    "Full-Sensor ${lens.maxPhotoMegapixelsRounded}MP Ultra-HD (API 31+ Native, Zero Downscale)"
                } else {
                    "Full-Sensor ${lens.maxPhotoMegapixelsRounded}MP Native HAL Output (Zero Downscale)"
                }
            }
        }
        val swFalseColor = view.findViewById<MaterialSwitch>(R.id.switchFalseColor).apply {
            isChecked = settings.enableFalseColor
        }
        val swAudioMeter = view.findViewById<MaterialSwitch>(R.id.switchAudioMeter).apply {
            isChecked = settings.enableAudioMeter
        }
        val swLevel = view.findViewById<MaterialSwitch>(R.id.switchLevel).apply {
            isChecked = settings.enableLevelIndicator
        }
        val swHist = view.findViewById<MaterialSwitch>(R.id.switchHistogram).apply {
            isChecked = settings.enableHistogram
        }
        val swPeaking = view.findViewById<MaterialSwitch>(R.id.switchFocusPeaking).apply {
            isChecked = settings.enableFocusPeaking
        }
        val swZebra = view.findViewById<MaterialSwitch>(R.id.switchZebraStripes).apply {
            isChecked = settings.enableZebraStripes
        }
        val swMirror = view.findViewById<MaterialSwitch>(R.id.switchMirrorFront).apply {
            isChecked = settings.mirrorFrontCamera
        }
        val swSound = view.findViewById<MaterialSwitch>(R.id.switchShutterSound).apply {
            isChecked = settings.enableShutterSound
        }

        dialog.setOnDismissListener {
            val newVideoRes = when (groupRes.checkedChipId) {
                R.id.chipResAuto -> VideoResolutionOption.AUTO_MAX
                R.id.chipRes4k -> VideoResolutionOption.UHD_4K
                R.id.chipRes2k -> VideoResolutionOption.QHD_2K
                R.id.chipRes720 -> VideoResolutionOption.HD_720P
                else -> VideoResolutionOption.FHD_1080P
            }
            val newFps = when {
                chipFpsAuto.isChecked -> VideoFpsOption.FPS_AUTO
                chipFps60.isChecked -> VideoFpsOption.FPS_60
                else -> VideoFpsOption.FPS_30
            }
            val newCodec = if (chipHevc.isChecked) VideoCodecOption.HEVC_H265 else VideoCodecOption.AVC_H264
            val newBitrate = when {
                chipB50.isChecked -> VideoBitrateOption.MBPS_50
                chipB15.isChecked -> VideoBitrateOption.MBPS_15
                else -> VideoBitrateOption.MBPS_30
            }
            val newSmoothness = when {
                chipSmoothOff.isChecked -> SmoothnessLevel.OFF
                chipSmoothNatural.isChecked -> SmoothnessLevel.NATURAL
                chipSmoothCreamy.isChecked -> SmoothnessLevel.ULTRA_CREAMY
                else -> SmoothnessLevel.IPHONE_SILKY
            }
            val newSharpness = when {
                chipSharpBalanced.isChecked -> SharpnessProfile.BALANCED
                chipSharpCrisp.isChecked -> SharpnessProfile.CRISP
                else -> SharpnessProfile.NATURAL_SOFT
            }
            val newAiStrength = when {
                chipAiNat.isChecked -> AiEnhanceStrength.NATURAL
                chipAiUltra.isChecked -> AiEnhanceStrength.ULTRA
                else -> AiEnhanceStrength.BALANCED
            }
            val newJpeg = when {
                chipJ90.isChecked -> 90
                chipJ95.isChecked -> 95
                chipJ100.isChecked -> 100
                else -> 98
            }
            val newGrid = when {
                chipGNone.isChecked -> GridType.NONE
                chipGGolden.isChecked -> GridType.GOLDEN
                chipGCross.isChecked -> GridType.CROSSHAIR
                else -> GridType.THIRDS
            }
            val newGuide = when {
                chipGuide239.isChecked -> CinemaFrameGuide.SCOPE_239
                chipGuide185.isChecked -> CinemaFrameGuide.FLAT_185
                chipGuide916.isChecked -> CinemaFrameGuide.SOCIAL_916
                chipGuideAction.isChecked -> CinemaFrameGuide.ACTION_SAFE
                else -> CinemaFrameGuide.NONE
            }
            val newWm = when {
                chipWmLeica.isChecked -> WatermarkStyle.LEICA_CLASSIC
                chipWmCinema.isChecked -> WatermarkStyle.CINEMA_DARK
                chipWmMinimal.isChecked -> WatermarkStyle.MINIMAL_OVERLAY
                else -> WatermarkStyle.NONE
            }

            val updated = settings.copy(
                videoResolution = newVideoRes,
                videoFps = newFps,
                videoCodec = newCodec,
                videoBitrate = newBitrate,
                enableAiEngine = swAi.isChecked,
                aiStrength = newAiStrength,
                sharpnessProfile = newSharpness,
                smoothnessLevel = newSmoothness,
                enableMultiFramePhoto = swMfPhoto.isChecked,
                enableCinemaGpuVideo = swCinemaGpu.isChecked,
                jpegQuality = newJpeg,
                gridType = newGrid,
                cinemaFrameGuide = newGuide,
                watermarkStyle = newWm,
                enableFalseColor = swFalseColor.isChecked,
                enableAudioMeter = swAudioMeter.isChecked,
                enableHdr10Video = swHdr10.isChecked,
                enableStabilization = swStab.isChecked,
                enableHardwareHdr = swHwHdr.isChecked,
                enableRawDng = swRaw.isChecked,
                enableHiResPhoto = swHiRes.isChecked,
                enableLevelIndicator = swLevel.isChecked,
                enableHistogram = swHist.isChecked,
                enableFocusPeaking = swPeaking.isChecked,
                enableZebraStripes = swZebra.isChecked,
                mirrorFrontCamera = swMirror.isChecked,
                enableShutterSound = swSound.isChecked
            )

            val needsRebuild = updated.videoResolution != settings.videoResolution ||
                updated.videoFps != settings.videoFps ||
                updated.videoCodec != settings.videoCodec ||
                updated.enableCinemaGpuVideo != settings.enableCinemaGpuVideo ||
                updated.enableHdr10Video != settings.enableHdr10Video ||
                updated.enableRawDng != settings.enableRawDng ||
                updated.enableHiResPhoto != settings.enableHiResPhoto ||
                updated.enableHistogram != settings.enableHistogram ||
                updated.enableAiEngine != settings.enableAiEngine

            settings = updated
            settingsStore.save(settings)

            if (settings.enableLevelIndicator && accelSensor != null) {
                sensorManager?.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_UI)
            } else {
                sensorManager?.unregisterListener(this)
            }

            syncAllUiState()
            controller?.updateSettings(settings, requiresSessionRebuild = needsRebuild)
        }

        view.findViewById<View>(R.id.btnHardwareDiagnostics).setOnClickListener {
            dialog.dismiss()
            showHardwareDiagnosticsDialog()
        }

        dialog.show()
    }

    private fun showHardwareDiagnosticsDialog() {
        val report = cameraProfile?.buildDiagnosticsSummary(openCvLoaded = OpenCvPhotoEngine.isAvailable())
            ?: "Inspecting Camera2 hardware..."
        AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics_title)
            .setMessage(report)
            .setPositiveButton("Close", null)
            .show()
    }

    // ═══════════════════════════════════════════════════════════════
    // UI SYNC & CAMERA CONTROLLER CALLBACKS
    // ═══════════════════════════════════════════════════════════════

    private fun syncAllUiState() {
        val isVideoLike = settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE
        syncTopBarUi()
        syncFilterDrawerUi()
        syncContextualModePanels()
        syncModeStripUi()
        syncShutterUi(isRecording = controller?.isRecording == true, isPaused = controller?.isRecordingPaused == true)
        syncProControlsUi()
        syncEvResetPill()
        applyActivePreviewFilterAndOverlays()
        binding.overlayView.gridType = settings.gridType
        binding.overlayView.showLevel = settings.enableLevelIndicator
        binding.overlayView.showHistogram = settings.enableHistogram
        binding.overlayView.showSquareMask = false
        binding.glPreviewView.setTargetAspectRatio(settings.aspectRatio, isVideoLike)
        updateStatusPillText()
    }

    private fun syncEvResetPill() {
        if (settings.exposureCompensation == 0) {
            binding.btnEvResetPill.visibility = View.GONE
        } else {
            val stops = settings.exposureCompensation * (currentLens?.evStep ?: (1f / 3f))
            binding.btnEvResetPill.text = String.format(Locale.US, "EV %+.1f ✕", stops)
            binding.btnEvResetPill.visibility = View.VISIBLE
        }
    }

    private fun syncTopBarUi() {
        val flashIcon = when (settings.flashMode) {
            FlashMode.AUTO -> R.drawable.ic_flash_auto
            FlashMode.ON -> R.drawable.ic_flash_on
            FlashMode.OFF -> R.drawable.ic_flash_off
            FlashMode.TORCH -> R.drawable.ic_flash_torch
        }
        binding.btnFlash.setImageResource(flashIcon)

        if (settings.enableAiEngine) {
            binding.btnAiToggle.text = "AI"
            binding.btnAiToggle.setBackgroundResource(R.drawable.bg_lens_active_circle)
            binding.btnAiToggle.setTextColor(ContextCompat.getColor(this, R.color.amber_accent))
        } else {
            binding.btnAiToggle.text = "AI"
            binding.btnAiToggle.setBackgroundResource(R.drawable.bg_circle_button)
            binding.btnAiToggle.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        val isFiltered = settings.photoFilter != PhotoStyleFilter.ORIGINAL ||
            !settings.proColorGrade.isNeutral ||
            resolvedActiveLut != null
        val highlightStudio = isFilterDrawerOpen || isFiltered
        binding.btnFilterToggle.setBackgroundResource(
            if (highlightStudio) R.drawable.bg_lens_active_circle else R.drawable.bg_circle_button
        )

        if (settings.timerSeconds > 0) {
            binding.txtTimerValue.visibility = View.VISIBLE
            binding.txtTimerValue.text = "${settings.timerSeconds}s"
        } else {
            binding.txtTimerValue.visibility = View.GONE
        }

        if (settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE) {
            val resLabel = activeVideoSize?.let {
                if (it.height >= 2160) "4K" else "${it.height}p"
            } ?: currentLens?.autoMaxVideoProfile?.let {
                if (it.size.height >= 2160) "4K" else "${it.size.height}p"
            } ?: "1080p"
            val autoPrefix = if (settings.videoResolution == VideoResolutionOption.AUTO_MAX && settings.mode == CameraMode.VIDEO) "AUTO · " else ""
            val suffix = if (settings.mode == CameraMode.TIMELAPSE) settings.timeLapseInterval.shortLabel else "${activeVideoFps}fps"
            binding.btnRatioOrQuality.text = "$autoPrefix$resLabel $suffix"
        } else {
            binding.btnRatioOrQuality.text = settings.aspectRatio.label
        }

        // 1-Tap Full-Res 50MP/108MP Ultra-HD pill in PHOTO / PRO mode
        val lens = currentLens
        val showHiResPill = controller?.isRecording != true && !isLongExpRunning &&
            (settings.mode == CameraMode.PHOTO || settings.mode == CameraMode.PRO) &&
            lens != null &&
            lens.maxPhotoMegapixelsRounded >= 24
        if (showHiResPill && lens != null) {
            binding.btnHiResTogglePill.visibility = View.VISIBLE
            binding.btnHiResTogglePill.text = "${lens.maxPhotoMegapixelsRounded}MP"
            if (settings.enableHiResPhoto) {
                binding.btnHiResTogglePill.setBackgroundResource(R.drawable.bg_pill_amber)
                binding.btnHiResTogglePill.setTextColor(ContextCompat.getColor(this, R.color.amber_accent))
            } else {
                binding.btnHiResTogglePill.setBackgroundResource(R.drawable.bg_pill_glass)
                binding.btnHiResTogglePill.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        } else {
            binding.btnHiResTogglePill.visibility = View.GONE
        }
    }

    private fun syncModeStripUi() {
        val map = mapOf(
            CameraMode.NIGHT to binding.modeNight,
            CameraMode.HDR_PLUS to binding.modeHdr,
            CameraMode.PORTRAIT to binding.modePortrait,
            CameraMode.PHOTO to binding.modePhoto,
            CameraMode.VIDEO to binding.modeVideo,
            CameraMode.TIMELAPSE to binding.modeTimeLapse,
            CameraMode.LONG_EXP to binding.modeLongExp,
            CameraMode.PRO to binding.modePro
        )
        var activeView: TextView? = null
        map.forEach { (mode, tv) ->
            if (mode == settings.mode) {
                activeView = tv
                tv.setBackgroundResource(R.drawable.bg_mode_active_pill)
                tv.setTextColor(ContextCompat.getColor(this, R.color.amber_accent))
                tv.textSize = 12f
            } else {
                tv.background = null
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                tv.textSize = 11.5f
            }
        }
        activeView?.let { target ->
            binding.modeStripScroll.post {
                val scrollX = (target.left + target.width / 2) - (binding.modeStripScroll.width / 2)
                binding.modeStripScroll.smoothScrollTo(scrollX.coerceAtLeast(0), 0)
            }
        }
    }

    private fun syncShutterUi(isRecording: Boolean, isPaused: Boolean) {
        val innerLp = binding.shutterInner.layoutParams
        val density = resources.displayMetrics.density
        val isVideoLike = settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE
        if (isVideoLike) {
            if (isRecording) {
                binding.shutterInner.setBackgroundResource(R.drawable.bg_shutter_inner_recording)
                innerLp.width = (28 * density).roundToInt()
                innerLp.height = (28 * density).roundToInt()
                binding.btnPauseResume.visibility = View.VISIBLE
                binding.btnPauseResume.setImageResource(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause)
                binding.galleryContainer.visibility = View.INVISIBLE
                binding.btnFlipCamera.visibility = View.INVISIBLE
                binding.modeStripScroll.visibility = View.INVISIBLE
                binding.filterDrawer.visibility = View.GONE
                binding.timeLapsePanel.visibility = View.GONE
                binding.btnHiResTogglePill.visibility = View.GONE
                binding.statusPill.setBackgroundResource(R.drawable.bg_pill_record)
                binding.statusPill.setTextColor(Color.WHITE)
            } else {
                binding.shutterInner.setBackgroundResource(R.drawable.bg_shutter_inner_video)
                innerLp.width = (58 * density).roundToInt()
                innerLp.height = (58 * density).roundToInt()
                binding.btnPauseResume.visibility = View.GONE
                binding.galleryContainer.visibility = View.VISIBLE
                binding.btnFlipCamera.visibility = View.VISIBLE
                binding.modeStripScroll.visibility = View.VISIBLE
                binding.statusPill.setBackgroundResource(R.drawable.bg_pill_glass)
                binding.statusPill.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
        } else if (isLongExpRunning) {
            binding.shutterInner.setBackgroundResource(R.drawable.bg_shutter_inner_recording)
            innerLp.width = (28 * density).roundToInt()
            innerLp.height = (28 * density).roundToInt()
            binding.btnPauseResume.visibility = View.GONE
            binding.galleryContainer.visibility = View.INVISIBLE
            binding.btnFlipCamera.visibility = View.INVISIBLE
            binding.modeStripScroll.visibility = View.INVISIBLE
            binding.filterDrawer.visibility = View.GONE
            binding.longExpPanel.visibility = View.GONE
            binding.statusPill.setBackgroundResource(R.drawable.bg_pill_record)
            binding.statusPill.setTextColor(Color.WHITE)
        } else {
            binding.shutterInner.setBackgroundResource(R.drawable.bg_shutter_inner_photo)
            innerLp.width = (60 * density).roundToInt()
            innerLp.height = (60 * density).roundToInt()
            binding.btnPauseResume.visibility = View.GONE
            binding.galleryContainer.visibility = View.VISIBLE
            binding.btnFlipCamera.visibility = View.VISIBLE
            binding.modeStripScroll.visibility = View.VISIBLE
            binding.statusPill.setBackgroundResource(R.drawable.bg_pill_glass)
            binding.statusPill.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
        binding.shutterInner.layoutParams = innerLp
    }

    private fun updateStatusPillText() {
        if (controller?.isRecording == true || isLongExpRunning) return
        val lens = currentLens
        val lensTag = when {
            isSuperMacroAssistActive -> "MACRO · "
            lens?.role == LensRole.ULTRA_WIDE -> "0.6× WIDE · "
            lens?.role == LensRole.MACRO -> "MACRO · "
            lens?.role == LensRole.TELE -> "3× TELE · "
            else -> ""
        }
        val styleTag = if (settings.photoFilter != PhotoStyleFilter.ORIGINAL) " · ${settings.photoFilter.shortBadge}" else ""
        val lutTag = resolvedActiveLut?.let { " · LUT" } ?: ""
        val smoothTag = if (settings.smoothnessLevel != SmoothnessLevel.OFF) " · ${settings.smoothnessLevel.shortBadge}" else ""
        val fcTag = if (settings.enableFalseColor) " · IRE" else ""
        binding.statusPill.text = when (settings.mode) {
            CameraMode.VIDEO -> {
                val res = activeVideoSize?.let { if (it.height >= 2160) "4K" else "${it.height}p" } ?: "1080p"
                val hdr = if (activeHdr10Video) " · HDR10" else ""
                val gpuStyle = if (settings.enableCinemaGpuVideo && !activeHdr10Video) "$styleTag$lutTag" else ""
                val stab = if (settings.enableStabilization && (lens?.supportsOis == true || lens?.supportsEis == true)) " · STAB" else ""
                "${lensTag}$res ${activeVideoFps}fps · ${settings.videoCodec.shortLabel}$gpuStyle$hdr$stab$fcTag"
            }
            CameraMode.TIMELAPSE -> {
                val res = activeVideoSize?.let { if (it.height >= 2160) "4K" else "${it.height}p" } ?: "1080p"
                "TL ${settings.timeLapseInterval.shortLabel} · $res$styleTag$lutTag$fcTag"
            }
            CameraMode.PORTRAIT -> {
                val depthTag = if (cameraProfile?.hasHardwareDepthSensor == true) "DEPTH " else ""
                String.format(Locale.US, "PORTRAIT %sf/%.1f%s%s%s", depthTag, settings.portraitAperture, styleTag, lutTag, fcTag)
            }
            CameraMode.LONG_EXP -> "${settings.longExpStyle.shortBadge} · ${settings.longExpDuration.label}$styleTag$lutTag"
            CameraMode.HDR_PLUS -> "${lensTag}HDR+ MERTENS$styleTag$smoothTag$lutTag"
            CameraMode.NIGHT -> "${lensTag}NIGHT 4F$styleTag$smoothTag"
            CameraMode.PRO -> {
                val aeb = if (settings.aebMode != AebMode.OFF) " · AEB ${settings.aebMode.shortBadge}" else ""
                val raw = if (settings.enableRawDng && !settings.enableHiResPhoto && lens?.supportsRawDng == true) " · RAW" else ""
                "${lensTag}PRO$styleTag$lutTag$aeb$raw$fcTag"
            }
            CameraMode.PHOTO -> {
                val aiTag = if (settings.enableAiEngine) liveAiScene.badge else "PHOTO"
                val mfTag = if (settings.enableAiEngine && settings.enableMultiFramePhoto && !settings.enableHiResPhoto) " · 3F" else ""
                "$lensTag$aiTag$styleTag$smoothTag$lutTag$mfTag$fcTag"
            }
        }
    }

    override fun onLensOpenFailedFallback(failedLens: CameraLensInfo) {
        blockedAuxCameraIds.add(failedLens.cameraId)
        val mainLens = cameraProfile?.primaryBackLens ?: return
        currentLens = mainLens
        isFrontActive = false
        if (failedLens.role == LensRole.MACRO) {
            isSuperMacroAssistActive = true
            controller?.setSuperMacroAssist(true)
            rebuildZoomPills()
            openActiveLens(resetZoom = true)
            mainHandler.postDelayed({
                controller?.setZoomRatio(2.0f.coerceAtMost(mainLens.maxZoom))
                highlightActiveZoom(2.0f.coerceAtMost(mainLens.maxZoom), mainLens.cameraId, macroAssist = true)
            }, 260L)
            showFeedback("Switched to Super Macro Assist (108MP Main Close-Focus)")
        } else {
            isSuperMacroAssistActive = false
            controller?.setSuperMacroAssist(false)
            rebuildZoomPills()
            openActiveLens(resetZoom = true)
            showFeedback("${failedLens.role.label} restricted by HyperOS HAL — using Main ${mainLens.maxPhotoMegapixelsRounded}MP")
        }
    }

    override fun onPreviewSizeChosen(previewSize: Dims, captureSize: Dims) {
        val isVideoLike = settings.mode == CameraMode.VIDEO || settings.mode == CameraMode.TIMELAPSE
        binding.glPreviewView.setTargetAspectRatio(settings.aspectRatio, isVideoLike)
        binding.glPreviewView.requestRender()
    }

    override fun onCameraReady(
        lens: CameraLensInfo,
        activeVideoSize: Dims?,
        activeVideoFps: Int,
        isHdr10Active: Boolean
    ) {
        this.activeVideoSize = activeVideoSize
        this.activeVideoFps = activeVideoFps
        this.activeHdr10Video = isHdr10Active
        syncTopBarUi()
        syncProControlsUi()
        updateStatusPillText()
    }

    override fun onCaptureStarted(mode: CameraMode) {
        binding.overlayView.triggerShutterBlink()
        if (settings.enableShutterSound) {
            try { mediaActionSound?.play(MediaActionSound.SHUTTER_CLICK) } catch (_: Exception) {}
        }
    }

    override fun onProcessingStateChanged(isProcessing: Boolean, statusLabel: String?) {
        if (isProcessing) {
            binding.processingBanner.visibility = View.VISIBLE
            binding.processingText.text = statusLabel ?: "Photonic Studio..."
        } else {
            binding.processingBanner.visibility = View.GONE
        }
    }

    override fun onMediaSaved(uri: Uri, isVideo: Boolean, summary: String) {
        lastSavedUri = uri
        lastSavedIsVideo = isVideo
        showFeedback(summary)
        loadGalleryThumbnail(uri, isVideo)
    }

    override fun onRecordingStateChanged(isRecording: Boolean, isPaused: Boolean) {
        syncShutterUi(isRecording, isPaused)
        if (isRecording) {
            if (!isPaused) {
                recordingBaseElapsedMs = SystemClock.elapsedRealtime()
            } else {
                recordingAccumulatedMs += (SystemClock.elapsedRealtime() - recordingBaseElapsedMs)
            }
            mainHandler.removeCallbacks(recordingClockRunnable)
            mainHandler.post(recordingClockRunnable)
        } else {
            recordingAccumulatedMs = 0L
            mainHandler.removeCallbacks(recordingClockRunnable)
            syncFilterDrawerUi()
            syncContextualModePanels()
            updateStatusPillText()
        }
    }

    override fun onLiveStatsUpdated(iso: Int?, exposureNs: Long?) {
        if (binding.telemetryText.visibility != View.VISIBLE) return
        val isoStr = iso?.let { "ISO $it" } ?: "ISO --"
        val expStr = exposureNs?.let { CameraCapabilityInspector.formatShutterSpeed(it) } ?: "--"
        val apStr = currentLens?.let { String.format(Locale.US, "f/%.1f", it.aperture) } ?: ""
        binding.telemetryText.text = "$isoStr  $expStr  $apStr"
    }

    override fun onHistogramUpdated(bins: FloatArray) {
        binding.overlayView.updateHistogram(bins)
    }

    override fun onRgbHistogramUpdated(rBins: FloatArray, gBins: FloatArray, bBins: FloatArray, lumaBins: FloatArray) {
        binding.overlayView.updateRgbHistogram(rBins, gBins, bBins, lumaBins)
    }

    override fun onAudioLevelUpdated(normLevel: Float, db: Float, isLiveRecording: Boolean) {
        binding.overlayView.updateAudioLevel(normLevel, db, isLiveRecording)
    }

    override fun onTimeLapseProgress(frameCount: Int) {
        liveTimeLapseFrames = frameCount
    }

    override fun onLongExposureProgress(isActive: Boolean, framesCaptured: Int, elapsedSec: Float, totalSec: Int) {
        isLongExpRunning = isActive
        syncShutterUi(isRecording = false, isPaused = false)
        if (isActive) {
            binding.statusPill.text = String.format(Locale.US, "● EXP  %.1fs / %ds  (%dF)", elapsedSec, totalSec, framesCaptured)
        } else {
            syncFilterDrawerUi()
            syncContextualModePanels()
            updateStatusPillText()
        }
    }

    override fun onAiSceneUpdated(scene: AiSceneType) {
        if (scene != liveAiScene) {
            liveAiScene = scene
            updateStatusPillText()
        }
    }

    override fun onStatusMessage(message: String) {
        showFeedback(message)
    }

    override fun onError(message: String) {
        showFeedback(message)
    }

    private fun showFeedback(message: String) {
        mainHandler.removeCallbacks(hideFeedbackRunnable)
        binding.feedbackBanner.text = message
        binding.feedbackBanner.alpha = 1f
        binding.feedbackBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(hideFeedbackRunnable, 2400L)
    }

    private fun loadGalleryThumbnail(uri: Uri, isVideo: Boolean) {
        thumbExecutor.execute {
            val thumb: Bitmap? = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentResolver.loadThumbnail(uri, Size(144, 144), null)
                } else if (isVideo) {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(this, uri)
                        mmr.getFrameAtTime(0)
                    } finally {
                        try { mmr.release() } catch (_: Exception) {}
                    }
                } else {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                        BitmapFactory.decodeStream(stream, null, opts)
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (thumb != null) {
                mainHandler.post {
                    binding.imgGalleryThumb.setImageBitmap(thumb)
                    binding.galleryContainer.scaleX = 0.82f
                    binding.galleryContainer.scaleY = 0.82f
                    binding.galleryContainer.animate().scaleX(1f).scaleY(1f).setDuration(220L).start()
                }
            }
        }
    }

    private fun openLastSavedMedia() {
        val uri = lastSavedUri
        if (uri == null) {
            showFeedback("Take a photo or video first")
            return
        }
        if (!lastSavedIsVideo) {
            // Launch built-in NoteCam Pro Photo Studio Editor & EXIF Inspector!
            val editorIntent = Intent(this, PhotoEditorActivity::class.java).apply {
                putExtra(PhotoEditorActivity.EXTRA_PHOTO_URI, uri.toString())
            }
            startActivity(editorIntent)
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            showFeedback("No video viewer installed")
        }
    }
}
