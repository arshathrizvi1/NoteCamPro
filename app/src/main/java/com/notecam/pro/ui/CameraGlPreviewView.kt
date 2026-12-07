package com.notecam.pro.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Surface
import com.notecam.pro.camera.AspectRatioOption
import com.notecam.pro.camera.PreviewTransformCalculator
import com.notecam.pro.processing.PhotoStyleFilter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Hardware-accelerated OpenGL ES 2.0 camera viewfinder featuring:
 * - Zero-stretch mathematical center-crop UV projection (PreviewTransformCalculator)
 * - Synchronous SurfaceTexture buffer sizing before Camera2 session creation
 * - Live 60fps iPhone Vivid & Photographic Styles fragment shader
 */
class CameraGlPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    interface PreviewSurfaceListener {
        fun onPreviewSurfaceAvailable(surface: Surface)
        fun onPreviewSurfaceDestroyed()
    }

    private var targetAspectRatio: AspectRatioOption = AspectRatioOption.RATIO_4_3
    private var isVideoMode: Boolean = false
    private val renderer: CameraGlRenderer

    var surfaceListener: PreviewSurfaceListener? = null

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = false
        renderer = CameraGlRenderer(
            onRequestRender = { requestRender() },
            onSurfaceReady = { surface ->
                Handler(Looper.getMainLooper()).post {
                    surfaceListener?.onPreviewSurfaceAvailable(surface)
                }
            }
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /**
     * Sizes the viewfinder cleanly to match iPhone Camera framing for 4:3, 1:1, and 16:9 / Video.
     */
    fun setTargetAspectRatio(aspectRatio: AspectRatioOption, videoMode: Boolean) {
        if (targetAspectRatio == aspectRatio && isVideoMode == videoMode) return
        targetAspectRatio = aspectRatio
        isVideoMode = videoMode
        requestLayout()
    }

    /**
     * Thread-safe synchronous buffer configuration called right BEFORE Camera2 creates its
     * capture session so the SurfaceTexture never streams a stale aspect ratio.
     */
    fun setCameraBufferSizeSync(width: Int, height: Int, sensorOrientation: Int) {
        renderer.setCameraBufferInfo(width, height, sensorOrientation)
        requestRender()
    }

    fun setFilter(filter: PhotoStyleFilter, intensity: Float) {
        renderer.setFilter(filter, intensity)
        requestRender()
    }

    fun getActiveSurface(): Surface? = renderer.getActiveSurface()

    override fun onPause() {
        surfaceListener?.onPreviewSurfaceDestroyed()
        renderer.releaseSurface()
        super.onPause()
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
}

private class CameraGlRenderer(
    private val onRequestRender: () -> Unit,
    private val onSurfaceReady: (Surface) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    private var activeFilter: PhotoStyleFilter = PhotoStyleFilter.IPHONE_VIVID

    @Volatile
    private var activeIntensity: Float = 0.85f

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

    private var programId: Int = 0
    private var oesTextureId: Int = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null

    private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var frameAvailable = false

    // Uniform & attribute handles
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uStMatrixLoc = -1
    private var uUvScaleLoc = -1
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
    private var uMonoLoc = -1
    private var uIntensityLoc = -1

    private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(
            floatArrayOf(
                -1f, -1f,
                1f, -1f,
                -1f, 1f,
                1f, 1f
            )
        ).apply { position(0) }

    private val texCoordBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(
            floatArrayOf(
                0f, 0f,
                1f, 0f,
                0f, 1f,
                1f, 1f
            )
        ).apply { position(0) }

    fun setFilter(filter: PhotoStyleFilter, intensity: Float) {
        activeFilter = filter
        activeIntensity = intensity.coerceIn(0f, 1f)
    }

    fun setCameraBufferInfo(width: Int, height: Int, orientation: Int) {
        bufferWidth = width
        bufferHeight = height
        sensorOrientation = orientation
        try {
            surfaceTexture?.setDefaultBufferSize(width, height)
        } catch (_: Exception) {
        }
    }

    fun getActiveSurface(): Surface? {
        val s = surface
        return if (s != null && s.isValid) s else null
    }

    fun releaseSurface() {
        try { surfaceTexture?.setOnFrameAvailableListener(null) } catch (_: Exception) {}
        try { surface?.release() } catch (_: Exception) {}
        try { surfaceTexture?.release() } catch (_: Exception) {}
        surface = null
        surfaceTexture = null
        frameAvailable = false
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (programId == 0) return

        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uStMatrixLoc = GLES20.glGetUniformLocation(programId, "uStMatrix")
        uUvScaleLoc = GLES20.glGetUniformLocation(programId, "uUvScale")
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
        uMonoLoc = GLES20.glGetUniformLocation(programId, "uMonochrome")
        uIntensityLoc = GLES20.glGetUniformLocation(programId, "uIntensity")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        releaseSurface()
        val st = SurfaceTexture(oesTextureId).apply {
            setDefaultBufferSize(bufferWidth, bufferHeight)
            setOnFrameAvailableListener {
                synchronized(this@CameraGlRenderer) {
                    frameAvailable = true
                }
                onRequestRender()
            }
        }
        surfaceTexture = st
        val s = Surface(st)
        surface = s
        onSurfaceReady(s)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val st = surfaceTexture ?: return
        if (programId == 0) return

        synchronized(this) {
            if (frameAvailable) {
                try {
                    st.updateTexImage()
                    st.getTransformMatrix(stMatrix)
                } catch (_: Exception) {
                    return
                }
                frameAvailable = false
            }
        }

        // Compute exact center-crop UV scaling so preview NEVER stretches under any aspect ratio!
        val (uvScaleX, uvScaleY) = PreviewTransformCalculator.computeCenterCropUvScale(
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            sensorOrientation = sensorOrientation,
            viewWidth = viewportWidth,
            viewHeight = viewportHeight
        )

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(uTextureLoc, 0)
        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform2f(uUvScaleLoc, uvScaleX, uvScaleY)

        val f = activeFilter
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
        GLES20.glUniform1f(uMonoLoc, if (f.monochrome) 1.0f else 0.0f)
        GLES20.glUniform1f(uIntensityLoc, activeIntensity)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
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
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            void main() {
                gl_Position = aPosition;
                vec2 croppedUv = (aTexCoord.xy - 0.5) * uUvScale + 0.5;
                vTexCoord = (uStMatrix * vec4(croppedUv, 0.0, 1.0)).xy;
                vScreenUv = aTexCoord.xy;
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
            uniform float uMonochrome;
            uniform float uIntensity;

            void main() {
                vec3 orig = texture2D(uTexture, vTexCoord).rgb;
                vec3 c = orig;

                // Skin-tone protection mask in normalized YCbCr
                float y0 = dot(c, vec3(0.299, 0.587, 0.114));
                float cb = 0.5 - 0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b;
                float cr = 0.5 + 0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b;
                float dCb = (cb - 0.415) / 0.075;
                float dCr = (cr - 0.595) / 0.075;
                float skinProb = clamp(1.0 - (dCb * dCb + dCr * dCr) / 2.2, 0.0, 1.0);
                skinProb *= step(0.12, y0) * step(y0, 0.94);

                // Contrast S-curve first
                vec3 linC = clamp((c - 0.5) * uContrast + 0.5, 0.0, 1.0);
                vec3 sCurve = c * c * (3.0 - 2.0 * c);
                float sBlend = clamp((uContrast - 1.0) * 0.45, 0.0, 0.35);
                c = mix(linC, sCurve, sBlend);

                // Photographic gamma shadow lift & highlight roll-off
                float lumaPre = max(dot(c, vec3(0.299, 0.587, 0.114)), 0.001);
                float shW = (1.0 - y0) * (1.0 - y0);
                float hiW = y0 * y0;
                float gamma = uShadowLift >= 0.0
                    ? 1.0 / (1.0 + uShadowLift * 1.9 * shW)
                    : 1.0 + (-uShadowLift) * 1.3 * shW;
                float targetL = pow(lumaPre, gamma) * clamp(1.0 + uHighlightRoll * 0.40 * hiW, 0.75, 1.18);
                c = clamp(c * clamp(targetL / lumaPre, 0.65, 2.0), 0.0, 1.0);

                // Warmth & Tint
                float midW = clamp(1.0 - abs(y0 - 0.5) * 1.4, 0.25, 1.0);
                c.r = clamp(c.r + uWarmth * 0.14 * midW + uTint * 0.06 * midW, 0.0, 1.0);
                c.g = clamp(c.g + uWarmth * 0.03 * midW - uTint * 0.06 * midW, 0.0, 1.0);
                c.b = clamp(c.b - uWarmth * 0.15 * midW + uTint * 0.05 * midW, 0.0, 1.0);

                // Sky depth enhancement (non-skin)
                float nonSkin = 1.0 - skinProb;
                float skyMask = clamp((c.b - c.r) * 2.4, 0.0, 1.0) * step(c.g * 0.92, c.b) * nonSkin;
                c.b = clamp(c.b + uSkyBoost * 0.16 * skyMask, 0.0, 1.0);
                c.r = clamp(c.r - uSkyBoost * 0.06 * skyMask, 0.0, 1.0);
                c.g = clamp(c.g + uSkyBoost * 0.02 * skyMask, 0.0, 1.0);

                // Cinematic split tone (Teal shadows + Amber highlights)
                float lumaNow = dot(c, vec3(0.299, 0.587, 0.114));
                c.r = clamp(c.r - 0.07 * uSplitTealOrange * (1.0 - lumaNow) + 0.09 * uSplitTealOrange * lumaNow, 0.0, 1.0);
                c.g = clamp(c.g + 0.03 * uSplitTealOrange * (1.0 - lumaNow) + 0.02 * uSplitTealOrange * lumaNow, 0.0, 1.0);
                c.b = clamp(c.b + 0.09 * uSplitTealOrange * (1.0 - lumaNow) - 0.08 * uSplitTealOrange * lumaNow, 0.0, 1.0);

                // Smart Skin-Protected Vibrance + Saturation OR Noir B&W
                float lumaF = dot(c, vec3(0.299, 0.587, 0.114));
                if (uMonochrome > 0.5) {
                    float mono = clamp(dot(c, vec3(0.26, 0.62, 0.12)), 0.0, 1.0);
                    c = vec3(mono);
                } else {
                    float maxC = max(c.r, max(c.g, c.b));
                    float minC = min(c.r, min(c.g, c.b));
                    float sat = maxC - minC;
                    float skinDamp = 1.0 - skinProb * 0.58;
                    float vibFactor = 1.0 + uVibrance * (1.0 - sat) * skinDamp;
                    float satFactor = 1.0 + (uSaturation - 1.0) * skinDamp;
                    float totalChroma = clamp(vibFactor * satFactor, 0.0, 1.65);
                    c = clamp(vec3(lumaF) + (c - vec3(lumaF)) * totalChroma, 0.0, 1.0);
                }

                // Optical Vignette
                vec2 centered = (vScreenUv - 0.5) * 2.0;
                float r2 = dot(centered, centered) * 0.5;
                float vig = clamp(1.0 - uVignette * r2 * r2, 0.55, 1.0);
                c *= vig;

                vec3 finalRgb = mix(orig, c, uIntensity);
                gl_FragColor = vec4(finalRgb, 1.0);
            }
        """
    }
}
