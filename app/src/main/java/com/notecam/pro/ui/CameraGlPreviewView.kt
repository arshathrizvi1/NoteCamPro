package com.notecam.pro.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.AttributeSet
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.notecam.pro.camera.AspectRatioOption
import com.notecam.pro.camera.PreviewTransformCalculator
import com.notecam.pro.processing.PhotoStyleFilter
import com.notecam.pro.processing.SmoothnessLevel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure EGL14 Dual-Surface Cinema Viewfinder & Hardware Video Renderer (v4.0).
 *
 * Engineered to eliminate video stretching, harsh MediaTek border ringing, and record-start lag:
 * 1. Dedicated GL HandlerThread owns ONE EGL14 context with EGL_RECORDABLE_ANDROID.
 * 2. Recreates SurfaceTexture + Surface synchronously whenever Camera2 buffer dimensions change
 *    (eliminates MediaTek HAL stream-reuse aspect-ratio stretching between 4:3 Photo and 16:9 Video!).
 * 3. Renders every incoming camera frame through our calibrated ACES Filmic + iPhone Photographic
 *    Styles fragment shader to BOTH:
 *    - Live Viewfinder Display (exact center-crop UV + optional Focus Peaking & Zebra HUD)
 *    - MediaRecorder Encoder Surface (exact 90° CCW landscape projection + zero stretch + live styles!)
 * 4. Exact nanosecond presentation timestamps via eglPresentationTimeANDROID for locked A/V sync.
 */
class CameraGlPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    interface PreviewSurfaceListener {
        fun onPreviewSurfaceAvailable(surface: Surface)
        fun onPreviewSurfaceDestroyed()
    }

    private var targetAspectRatio: AspectRatioOption = AspectRatioOption.RATIO_4_3
    private var isVideoMode: Boolean = false
    var surfaceListener: PreviewSurfaceListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglCore: CameraEglCore? = null
    private var displayEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // Active render parameters (safe to write from UI thread, read on GL thread)
    @Volatile
    private var activeFilter: PhotoStyleFilter = PhotoStyleFilter.IPHONE_VIVID

    @Volatile
    private var activeIntensity: Float = 0.82f

    @Volatile
    private var activeSmoothness: SmoothnessLevel = SmoothnessLevel.IPHONE_SILKY

    @Volatile
    private var focusPeakingEnabled: Boolean = false

    @Volatile
    private var zebraEnabled: Boolean = false

    @Volatile
    private var bufferWidth: Int = 1440

    @Volatile
    private var bufferHeight: Int = 1080

    @Volatile
    private var sensorOrientation: Int = 90

    @Volatile
    private var viewportWidth: Int = 1080

    @Volatile
    private var viewportHeight: Int = 1440

    // Dual-surface EGL video encoder state
    @Volatile
    private var encoderActive: Boolean = false

    @Volatile
    private var encoderPaused: Boolean = false

    @Volatile
    private var encoderWidth: Int = 1920

    @Volatile
    private var encoderHeight: Int = 1080

    @Volatile
    private var encoderFlipHorizontal: Boolean = false

    // GL resources (strictly accessed on glThread)
    private var programId: Int = 0
    private var oesTextureId: Int = 0
    private var surfaceTexture: SurfaceTexture? = null
    @Volatile
    private var cameraInputSurface: Surface? = null

    private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var hasReceivedFrame = false

    // Attribute & uniform handles
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uStMatrixLoc = -1
    private var uUvScaleLoc = -1
    private var uEncodeRotateLoc = -1
    private var uFlipXLoc = -1
    private var uTextureLoc = -1
    private var uContrastLoc = -1
    private var uSaturationLoc = -1
    private var uVibranceLoc = -1
    private var uWarmthLoc = -1
    private var uTintLoc = -1
    private var uShadowLiftLoc = -1
    private var uHighlightRollLoc = -1
    private var uSkyBoostLoc = -1
    private var uVignetteLoc = -1
    private var uSplitLoc = -1
    private var uFilmicShoulderLoc = -1
    private var uSoftGlowLoc = -1
    private var uSkinGlowLoc = -1
    private var uSmoothStrengthLoc = -1
    private var uMonoLoc = -1
    private var uIntensityLoc = -1
    private var uFocusPeakingLoc = -1
    private var uZebraLoc = -1
    private var uTexelStepLoc = -1

    private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        .apply { position(0) }

    private val texCoordBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
        .apply { position(0) }

    init {
        holder.addCallback(this)
    }

    fun onResume() {
        ensureGlThreadStarted()
    }

    fun onPause() {
        stopVideoEncoder()
    }

    private fun ensureGlThreadStarted(): Handler {
        val existing = glHandler
        if (existing != null && glThread?.isAlive == true) return existing
        val t = HandlerThread("NoteCamEgl").apply { start() }
        val h = Handler(t.looper)
        glThread = t
        glHandler = h
        return h
    }

    fun setTargetAspectRatio(aspectRatio: AspectRatioOption, videoMode: Boolean) {
        if (targetAspectRatio == aspectRatio && isVideoMode == videoMode) return
        targetAspectRatio = aspectRatio
        isVideoMode = videoMode
        requestLayout()
    }

    fun setFilter(filter: PhotoStyleFilter, intensity: Float) {
        activeFilter = filter
        activeIntensity = intensity.coerceIn(0f, 1f)
        requestRender()
    }

    fun setSmoothness(level: SmoothnessLevel) {
        activeSmoothness = level
        requestRender()
    }

    fun setProOverlays(focusPeaking: Boolean, zebraStripes: Boolean) {
        focusPeakingEnabled = focusPeaking
        zebraEnabled = zebraStripes
        requestRender()
    }

    fun requestRender() {
        glHandler?.post { renderCurrentFrame(updateTex = false) }
    }

    fun getActiveSurface(): Surface? {
        val s = cameraInputSurface
        return if (s != null && s.isValid) s else null
    }

    /**
     * Returns a size-matched Camera2 input Surface.
     * Whenever [width] x [height] changes (e.g. Photo 4:3 -> Video 16:9), recreates a brand-new
     * SurfaceTexture + Surface synchronously on the GL thread so MediaTek HAL can NEVER reuse
     * a mismatched stream buffer!
     */
    fun acquireSurfaceForSize(width: Int, height: Int, sensorOrientation: Int): Surface? {
        val existing = cameraInputSurface
        if (existing != null && existing.isValid && bufferWidth == width && bufferHeight == height) {
            this.sensorOrientation = sensorOrientation
            requestRender()
            return existing
        }

        val handler = glHandler ?: return existing
        val latch = CountDownLatch(1)
        val result = AtomicReference<Surface?>(null)
        handler.post {
            try {
                result.set(recreateCameraSurfaceOnGlThread(width, height, sensorOrientation))
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(800, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        return result.get() ?: cameraInputSurface
    }

    /**
     * Attaches a MediaRecorder input Surface as a secondary EGL14 render target so recorded MP4
     * video receives exact zero-stretch GPU center-crop + live iPhone Photographic Styles +
     * ACES filmic roll-off at 30/60fps with ZERO Camera2 session restart!
     */
    fun startVideoEncoder(
        recorderSurface: Surface,
        videoWidth: Int,
        videoHeight: Int,
        sensorOrientation: Int,
        flipHorizontal: Boolean
    ): Boolean {
        val handler = glHandler ?: return false
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        handler.post {
            try {
                val core = eglCore
                if (core != null && core.isReady && recorderSurface.isValid) {
                    destroyEncoderSurfaceOnGlThread()
                    encoderEglSurface = core.createWindowSurface(recorderSurface)
                    encoderWidth = videoWidth
                    encoderHeight = videoHeight
                    this.sensorOrientation = sensorOrientation
                    encoderFlipHorizontal = flipHorizontal
                    encoderPaused = false
                    encoderActive = true
                    ok.set(true)
                }
            } catch (_: Exception) {
                destroyEncoderSurfaceOnGlThread()
                ok.set(false)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(800, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        return ok.get()
    }

    fun setVideoEncoderPaused(paused: Boolean) {
        encoderPaused = paused
    }

    fun stopVideoEncoder() {
        encoderActive = false
        encoderPaused = false
        val handler = glHandler ?: return
        if (Thread.currentThread() === glThread) {
            destroyEncoderSurfaceOnGlThread()
            return
        }
        val latch = CountDownLatch(1)
        handler.post {
            try {
                destroyEncoderSurfaceOnGlThread()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(800, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availWidth = MeasureSpec.getSize(widthMeasureSpec)
        val availHeight = MeasureSpec.getSize(heightMeasureSpec)
        val sized = PreviewTransformCalculator.computeViewfinderSize(
            availWidth = availWidth,
            availHeight = availHeight,
            aspectRatio = targetAspectRatio,
            isVideoMode = isVideoMode
        )
        setMeasuredDimension(sized.width, sized.height)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val handler = ensureGlThreadStarted()
        val displaySurface = holder.surface
        handler.post {
            initEglAndGlOnThread(displaySurface)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        glHandler?.post {
            renderCurrentFrame(updateTex = false)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceListener?.onPreviewSurfaceDestroyed()
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                releaseAllGlResourcesOnThread()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(900, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        glThread?.quitSafely()
        glThread = null
        glHandler = null
    }

    // ═══════════════════════════════════════════════════════════════
    // GL THREAD RENDERING & RESOURCE LIFECYCLE
    // ═══════════════════════════════════════════════════════════════

    private fun initEglAndGlOnThread(displaySurface: Surface) {
        releaseAllGlResourcesOnThread()
        try {
            val core = CameraEglCore()
            val dispSurf = core.createWindowSurface(displaySurface)
            core.makeCurrent(dispSurf)
            eglCore = core
            displayEglSurface = dispSurf

            GLES20.glClearColor(0f, 0f, 0f, 1f)
            programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (programId == 0) return

            aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
            aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
            uStMatrixLoc = GLES20.glGetUniformLocation(programId, "uStMatrix")
            uUvScaleLoc = GLES20.glGetUniformLocation(programId, "uUvScale")
            uEncodeRotateLoc = GLES20.glGetUniformLocation(programId, "uEncodeRotate")
            uFlipXLoc = GLES20.glGetUniformLocation(programId, "uFlipX")
            uTextureLoc = GLES20.glGetUniformLocation(programId, "uTexture")
            uContrastLoc = GLES20.glGetUniformLocation(programId, "uContrast")
            uSaturationLoc = GLES20.glGetUniformLocation(programId, "uSaturation")
            uVibranceLoc = GLES20.glGetUniformLocation(programId, "uVibrance")
            uWarmthLoc = GLES20.glGetUniformLocation(programId, "uWarmth")
            uTintLoc = GLES20.glGetUniformLocation(programId, "uTint")
            uShadowLiftLoc = GLES20.glGetUniformLocation(programId, "uShadowLift")
            uHighlightRollLoc = GLES20.glGetUniformLocation(programId, "uHighlightRoll")
            uSkyBoostLoc = GLES20.glGetUniformLocation(programId, "uSkyBoost")
            uVignetteLoc = GLES20.glGetUniformLocation(programId, "uVignette")
            uSplitLoc = GLES20.glGetUniformLocation(programId, "uSplitTealOrange")
            uFilmicShoulderLoc = GLES20.glGetUniformLocation(programId, "uFilmicShoulder")
            uSoftGlowLoc = GLES20.glGetUniformLocation(programId, "uSoftGlow")
            uSkinGlowLoc = GLES20.glGetUniformLocation(programId, "uSkinGlow")
            uSmoothStrengthLoc = GLES20.glGetUniformLocation(programId, "uSmoothStrength")
            uMonoLoc = GLES20.glGetUniformLocation(programId, "uMonochrome")
            uIntensityLoc = GLES20.glGetUniformLocation(programId, "uIntensity")
            uFocusPeakingLoc = GLES20.glGetUniformLocation(programId, "uFocusPeaking")
            uZebraLoc = GLES20.glGetUniformLocation(programId, "uZebraEnabled")
            uTexelStepLoc = GLES20.glGetUniformLocation(programId, "uTexelStep")

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            oesTextureId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val readySurface = recreateCameraSurfaceOnGlThread(bufferWidth, bufferHeight, sensorOrientation)
            if (readySurface != null) {
                mainHandler.post { surfaceListener?.onPreviewSurfaceAvailable(readySurface) }
            }
        } catch (_: Exception) {
            releaseAllGlResourcesOnThread()
        }
    }

    private fun recreateCameraSurfaceOnGlThread(width: Int, height: Int, orientation: Int): Surface? {
        bufferWidth = width
        bufferHeight = height
        sensorOrientation = orientation
        if (oesTextureId == 0) return null

        releaseCameraInputSurfaceOnGlThread()
        val handler = glHandler
        val st = SurfaceTexture(oesTextureId).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ renderCurrentFrame(updateTex = true) }, handler)
        }
        surfaceTexture = st
        val newSurface = Surface(st)
        cameraInputSurface = newSurface
        hasReceivedFrame = false
        Matrix.setIdentityM(stMatrix, 0)
        return newSurface
    }

    private fun renderCurrentFrame(updateTex: Boolean) {
        val core = eglCore ?: return
        val st = surfaceTexture ?: return
        if (!core.isReady || displayEglSurface === EGL14.EGL_NO_SURFACE || programId == 0) return

        if (!core.makeCurrent(displayEglSurface)) return

        var frameTimestampNs = 0L
        if (updateTex) {
            try {
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
                frameTimestampNs = st.timestamp
                hasReceivedFrame = true
            } catch (_: Exception) {
                return
            }
        }
        if (!hasReceivedFrame) {
            GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            core.swapBuffers(displayEglSurface)
            return
        }

        // Pass 1: Live Viewfinder Display (with exact center-crop & optional Pro HUD overlays)
        val (dispUvX, dispUvY) = PreviewTransformCalculator.computeCenterCropUvScale(
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            sensorOrientation = sensorOrientation,
            viewWidth = viewportWidth,
            viewHeight = viewportHeight
        )
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        drawQuad(
            uvScaleX = dispUvX,
            uvScaleY = dispUvY,
            encodeRotate = false,
            flipX = false,
            allowProOverlays = true
        )
        core.swapBuffers(displayEglSurface)

        // Pass 2: Hardware MediaRecorder Encoder Surface (zero-stretch + live iPhone style + exact PTS!)
        if (updateTex && encoderActive && !encoderPaused && encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
            if (core.makeCurrent(encoderEglSurface)) {
                val (encUvX, encUvY) = PreviewTransformCalculator.computeEglEncoderUvScale(
                    bufferWidth = bufferWidth,
                    bufferHeight = bufferHeight,
                    sensorOrientation = sensorOrientation,
                    videoWidth = encoderWidth,
                    videoHeight = encoderHeight
                )
                GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
                drawQuad(
                    uvScaleX = encUvX,
                    uvScaleY = encUvY,
                    encodeRotate = true,
                    flipX = encoderFlipHorizontal,
                    allowProOverlays = false
                )
                if (frameTimestampNs > 0L) {
                    core.setPresentationTime(encoderEglSurface, frameTimestampNs)
                }
                core.swapBuffers(encoderEglSurface)
                core.makeCurrent(displayEglSurface)
            }
        }
    }

    private fun drawQuad(
        uvScaleX: Float,
        uvScaleY: Float,
        encodeRotate: Boolean,
        flipX: Boolean,
        allowProOverlays: Boolean
    ) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(uTextureLoc, 0)
        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform2f(uUvScaleLoc, uvScaleX, uvScaleY)
        GLES20.glUniform1f(uEncodeRotateLoc, if (encodeRotate) 1.0f else 0.0f)
        GLES20.glUniform1f(uFlipXLoc, if (flipX) 1.0f else 0.0f)

        val f = activeFilter
        val sm = activeSmoothness
        GLES20.glUniform1f(uContrastLoc, f.contrast)
        GLES20.glUniform1f(uSaturationLoc, f.saturation)
        GLES20.glUniform1f(uVibranceLoc, f.vibrance)
        GLES20.glUniform1f(uWarmthLoc, f.warmth)
        GLES20.glUniform1f(uTintLoc, f.tint)
        GLES20.glUniform1f(uShadowLiftLoc, f.shadowLift)
        GLES20.glUniform1f(uHighlightRollLoc, f.highlightRoll)
        GLES20.glUniform1f(uSkyBoostLoc, f.skyBoost)
        GLES20.glUniform1f(uVignetteLoc, f.vignette)
        GLES20.glUniform1f(uSplitLoc, f.splitTealOrange)
        GLES20.glUniform1f(uFilmicShoulderLoc, f.filmicShoulder)
        GLES20.glUniform1f(uSoftGlowLoc, (f.softGlow + sm.baseVelvetGlow).coerceIn(0f, 0.24f))
        GLES20.glUniform1f(uSkinGlowLoc, (f.skinGlow + sm.skinSilkyStrength * 0.05f).coerceIn(0f, 0.22f))
        GLES20.glUniform1f(uSmoothStrengthLoc, sm.liveVideoSmooth)
        GLES20.glUniform1f(uMonoLoc, if (f.monochrome) 1.0f else 0.0f)
        GLES20.glUniform1f(uIntensityLoc, activeIntensity)

        val showPeaking = allowProOverlays && focusPeakingEnabled
        val showZebra = allowProOverlays && zebraEnabled
        GLES20.glUniform1f(uFocusPeakingLoc, if (showPeaking) 1.0f else 0.0f)
        GLES20.glUniform1f(uZebraLoc, if (showZebra) 1.0f else 0.0f)
        GLES20.glUniform2f(
            uTexelStepLoc,
            1.5f / bufferWidth.coerceAtLeast(320).toFloat(),
            1.5f / bufferHeight.coerceAtLeast(240).toFloat()
        )

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
    }

    private fun destroyEncoderSurfaceOnGlThread() {
        encoderActive = false
        encoderPaused = false
        val core = eglCore
        if (core != null && encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
            if (displayEglSurface !== EGL14.EGL_NO_SURFACE) {
                core.makeCurrent(displayEglSurface)
            } else {
                core.makeNothingCurrent()
            }
            core.destroySurface(encoderEglSurface)
        }
        encoderEglSurface = EGL14.EGL_NO_SURFACE
    }

    private fun releaseCameraInputSurfaceOnGlThread() {
        try { surfaceTexture?.setOnFrameAvailableListener(null) } catch (_: Exception) {}
        try { cameraInputSurface?.release() } catch (_: Exception) {}
        try { surfaceTexture?.release() } catch (_: Exception) {}
        cameraInputSurface = null
        surfaceTexture = null
        hasReceivedFrame = false
    }

    private fun releaseAllGlResourcesOnThread() {
        destroyEncoderSurfaceOnGlThread()
        releaseCameraInputSurfaceOnGlThread()
        if (oesTextureId != 0) {
            try { GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0) } catch (_: Exception) {}
            oesTextureId = 0
        }
        if (programId != 0) {
            try { GLES20.glDeleteProgram(programId) } catch (_: Exception) {}
            programId = 0
        }
        val core = eglCore
        if (core != null) {
            core.makeNothingCurrent()
            if (displayEglSurface !== EGL14.EGL_NO_SURFACE) {
                core.destroySurface(displayEglSurface)
                displayEglSurface = EGL14.EGL_NO_SURFACE
            }
            core.release()
            eglCore = null
        }
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        if (vShader == 0) return 0
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (fShader == 0) {
            GLES20.glDeleteShader(vShader)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vShader)
        GLES20.glAttachShader(prog, fShader)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)
        if (status[0] == 0) {
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uStMatrix;
            uniform vec2 uUvScale;
            uniform float uEncodeRotate;
            uniform float uFlipX;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            void main() {
                gl_Position = aPosition;
                vec2 uv = aTexCoord.xy;
                if (uEncodeRotate > 0.5) {
                    // Rotate portrait display space 90 deg CCW into hardware landscape encoder buffer
                    uv = vec2(aTexCoord.y, 1.0 - aTexCoord.x);
                    if (uFlipX > 0.5) {
                        uv.x = 1.0 - uv.x;
                    }
                }
                vec2 croppedUv = (uv - 0.5) * uUvScale + 0.5;
                vTexCoord = (uStMatrix * vec4(croppedUv, 0.0, 1.0)).xy;
                vScreenUv = uv;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            uniform samplerExternalOES uTexture;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uVibrance;
            uniform float uWarmth;
            uniform float uTint;
            uniform float uShadowLift;
            uniform float uHighlightRoll;
            uniform float uSkyBoost;
            uniform float uVignette;
            uniform float uSplitTealOrange;
            uniform float uFilmicShoulder;
            uniform float uSoftGlow;
            uniform float uSkinGlow;
            uniform float uSmoothStrength;
            uniform float uMonochrome;
            uniform float uIntensity;
            uniform float uFocusPeaking;
            uniform float uZebraEnabled;
            uniform vec2 uTexelStep;

            vec3 applyFilmicShoulder(vec3 col, float strength) {
                if (strength <= 0.01) return col;
                float knee = 0.76;
                vec3 t = max(col - vec3(knee), vec3(0.0)) / (1.0 - knee);
                vec3 comp = vec3(knee) + (1.0 - knee) * (t / (vec3(1.0) + 0.42 * t));
                vec3 mask = step(vec3(knee), col);
                vec3 rolled = mix(col, comp, mask);
                return mix(col, rolled, strength);
            }

            void main() {
                vec3 orig = texture2D(uTexture, vTexCoord).rgb;
                vec3 c = orig;

                // Skin-tone protection mask in normalized YCbCr (keeps portraits silky & radiant)
                float y0 = dot(c, vec3(0.299, 0.587, 0.114));
                float cb = 0.5 - 0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b;
                float cr = 0.5 + 0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b;
                float dCb = (cb - 0.415) / 0.075;
                float dCr = (cr - 0.595) / 0.075;
                float skinProb = clamp(1.0 - (dCb * dCb + dCr * dCr) / 2.2, 0.0, 1.0);
                skinProb *= step(0.12, y0) * step(y0, 0.94);

                // Real-time 60fps 5-tap Edge-Preserving Bilateral Silky Smoother + Soft Highlight Bloom!
                vec3 bloomAccum = vec3(0.0);
                if (uSmoothStrength > 0.02 || uSoftGlow > 0.015) {
                    vec2 stepA = uTexelStep * 1.15;
                    vec3 s1 = texture2D(uTexture, vTexCoord + vec2( stepA.x,  stepA.y)).rgb;
                    vec3 s2 = texture2D(uTexture, vTexCoord + vec2(-stepA.x,  stepA.y)).rgb;
                    vec3 s3 = texture2D(uTexture, vTexCoord + vec2( stepA.x, -stepA.y)).rgb;
                    vec3 s4 = texture2D(uTexture, vTexCoord + vec2(-stepA.x, -stepA.y)).rgb;

                    if (uSmoothStrength > 0.02) {
                        // Tight Gaussian range kernel preserves sharp edges (eyes, hair, text) while wiping out grain!
                        float invSigma = -1.0 / (2.0 * (0.075 + skinProb * 0.045) * (0.075 + skinProb * 0.045));
                        vec3 d1 = s1 - c; float w1 = exp(dot(d1, d1) * invSigma);
                        vec3 d2 = s2 - c; float w2 = exp(dot(d2, d2) * invSigma);
                        vec3 d3 = s3 - c; float w3 = exp(dot(d3, d3) * invSigma);
                        vec3 d4 = s4 - c; float w4 = exp(dot(d4, d4) * invSigma);
                        float wSum = 1.0 + w1 + w2 + w3 + w4;
                        vec3 smoothRgb = (c + s1 * w1 + s2 * w2 + s3 * w3 + s4 * w4) / wSum;
                        float localBlend = clamp(uSmoothStrength * (0.58 + skinProb * 0.34), 0.0, 0.85);
                        c = mix(c, smoothRgb, localBlend);
                    }
                    if (uSoftGlow > 0.015) {
                        vec3 avgN = (s1 + s2 + s3 + s4) * 0.25;
                        bloomAccum = max(avgN - vec3(0.68), vec3(0.0)) * 2.2;
                    }
                }
                vec3 baseClean = c;

                // Smooth photographic contrast + ACES highlight shoulder (matches AiPhotoEngine 1:1)
                vec3 linC = clamp((c - 0.5) * uContrast + 0.5, 0.0, 1.0);
                vec3 sCurve = c * c * (3.0 - 2.0 * c);
                float sBlend = clamp((uContrast - 1.0) * 0.42, 0.0, 0.25);
                c = mix(linC, sCurve, sBlend);
                c = applyFilmicShoulder(c, uFilmicShoulder);

                // Photographic gamma shadow lift & highlight roll-off
                float lumaPre = max(dot(c, vec3(0.299, 0.587, 0.114)), 0.001);
                float shW = (1.0 - y0) * (1.0 - y0);
                float hiW = y0 * y0;
                float gamma = uShadowLift >= 0.0
                    ? 1.0 / (1.0 + uShadowLift * 1.95 * shW)
                    : 1.0 + (-uShadowLift) * 1.25 * shW;
                float targetL = pow(lumaPre, gamma) * clamp(1.0 + uHighlightRoll * 0.36 * hiW, 0.78, 1.14);
                c = clamp(c * clamp(targetL / lumaPre, 0.70, 2.0), 0.0, 1.0);

                // Radiant Silky Skin Luminosity Lift (iPhone Portrait Glow)
                if (uSkinGlow > 0.005 && skinProb > 0.05) {
                    float lift = uSkinGlow * skinProb * (1.0 - y0 * 0.65);
                    c = clamp(c + vec3(lift * 0.24, lift * 0.21, lift * 0.18), 0.0, 1.0);
                }

                // Midtone-weighted Warmth & Tint
                float midW = clamp(1.0 - abs(y0 - 0.5) * 1.5, 0.20, 1.0);
                c.r = clamp(c.r + uWarmth * 0.13 * midW + uTint * 0.055 * midW, 0.0, 1.0);
                c.g = clamp(c.g + uWarmth * 0.025 * midW - uTint * 0.045 * midW, 0.0, 1.0);
                c.b = clamp(c.b - uWarmth * 0.14 * midW + uTint * 0.045 * midW, 0.0, 1.0);

                // Semantic Sky depth (protected away from skin)
                float nonSkin = 1.0 - skinProb;
                float skyMask = clamp((c.b - c.r) * 2.2, 0.0, 1.0) * step(c.g * 0.92, c.b) * nonSkin;
                c.b = clamp(c.b + uSkyBoost * 0.13 * skyMask, 0.0, 1.0);
                c.r = clamp(c.r - uSkyBoost * 0.05 * skyMask, 0.0, 1.0);
                c.g = clamp(c.g + uSkyBoost * 0.015 * skyMask, 0.0, 1.0);

                // Cinema split-tone (Teal shadows + Warm highlights)
                float lumaNow = dot(c, vec3(0.299, 0.587, 0.114));
                c.r = clamp(c.r - 0.06 * uSplitTealOrange * (1.0 - lumaNow) + 0.075 * uSplitTealOrange * lumaNow, 0.0, 1.0);
                c.g = clamp(c.g + 0.025 * uSplitTealOrange * (1.0 - lumaNow) + 0.015 * uSplitTealOrange * lumaNow, 0.0, 1.0);
                c.b = clamp(c.b + 0.075 * uSplitTealOrange * (1.0 - lumaNow) - 0.065 * uSplitTealOrange * lumaNow, 0.0, 1.0);

                // Skin-protected Vibrance + Saturation OR Silver-Gelatin Noir B&W
                float lumaF = dot(c, vec3(0.299, 0.587, 0.114));
                if (uMonochrome > 0.5) {
                    float mono = clamp(dot(c, vec3(0.26, 0.62, 0.12)), 0.0, 1.0);
                    c = vec3(mono);
                } else {
                    float maxC = max(c.r, max(c.g, c.b));
                    float minC = min(c.r, min(c.g, c.b));
                    float sat = maxC - minC;
                    float skinDamp = 1.0 - skinProb * 0.68;
                    float vibFactor = 1.0 + uVibrance * (1.0 - sat) * skinDamp;
                    float satFactor = 1.0 + (uSaturation - 1.0) * skinDamp;
                    float totalChroma = clamp(vibFactor * satFactor, 0.0, 1.48);
                    c = clamp(vec3(lumaF) + (c - vec3(lumaF)) * totalChroma, 0.0, 1.0);
                }

                // Soft Velvet Optical Highlight Glow
                if (uSoftGlow > 0.015) {
                    c = clamp(c + bloomAccum * uSoftGlow * 0.55, 0.0, 1.0);
                }

                // Gentle Optical Vignette
                vec2 centered = (vScreenUv - 0.5) * 2.0;
                float r2 = dot(centered, centered) * 0.5;
                float vig = clamp(1.0 - uVignette * r2 * r2, 0.62, 1.0);
                c *= vig;

                vec3 finalRgb = mix(baseClean, c, uIntensity);

                // Display-only Pro Cinema Overlays (always 0.0 during video recording!)
                if (uFocusPeaking > 0.5) {
                    float lL = dot(texture2D(uTexture, vTexCoord - vec2(uTexelStep.x, 0.0)).rgb, vec3(0.299, 0.587, 0.114));
                    float lR = dot(texture2D(uTexture, vTexCoord + vec2(uTexelStep.x, 0.0)).rgb, vec3(0.299, 0.587, 0.114));
                    float lT = dot(texture2D(uTexture, vTexCoord - vec2(0.0, uTexelStep.y)).rgb, vec3(0.299, 0.587, 0.114));
                    float lB = dot(texture2D(uTexture, vTexCoord + vec2(0.0, uTexelStep.y)).rgb, vec3(0.299, 0.587, 0.114));
                    float edge = abs(lL - lR) + abs(lT - lB);
                    if (edge > 0.18) {
                        finalRgb = mix(finalRgb, vec3(1.0, 0.78, 0.05), clamp((edge - 0.18) * 3.2, 0.0, 0.85));
                    }
                }
                if (uZebraEnabled > 0.5) {
                    float clipLuma = dot(orig, vec3(0.299, 0.587, 0.114));
                    if (clipLuma > 0.96) {
                        float stripe = mod(floor((vScreenUv.x + vScreenUv.y) * 90.0), 2.0);
                        finalRgb = mix(finalRgb, vec3(stripe), 0.55);
                    }
                }

                gl_FragColor = vec4(finalRgb, 1.0);
            }
        """
    }
}
