package com.notecam.pro.ui

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface

/**
 * Clean, leak-free pure EGL14 context manager with EGL_RECORDABLE_ANDROID support.
 *
 * Powers dual-surface zero-stretch GPU rendering:
 * - Surface 1: Live 60fps Viewfinder Display
 * - Surface 2: Hardware MediaRecorder Video Encoder Surface (with exact nanosecond PTS sync)
 */
class CameraEglCore {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null

    val isReady: Boolean
        get() = eglDisplay !== EGL14.EGL_NO_DISPLAY &&
            eglContext !== EGL14.EGL_NO_CONTEXT &&
            eglConfig != null

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay === EGL14.EGL_NO_DISPLAY) {
            throw RuntimeException("Unable to obtain EGL14 display")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY
            throw RuntimeException("Unable to initialize EGL14")
        }

        val config = chooseConfig(recordable = true) ?: chooseConfig(recordable = false)
            ?: throw RuntimeException("Unable to find compatible RGBA8888 ES2 EGLConfig")
        eglConfig = config

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext === EGL14.EGL_NO_CONTEXT || EGL14.eglGetError() != EGL14.EGL_SUCCESS) {
            release()
            throw RuntimeException("Failed to create EGL14 ES2 context")
        }
    }

    private fun chooseConfig(recordable: Boolean): EGLConfig? {
        val attribList = mutableListOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT
        )
        if (recordable) {
            attribList.add(EGL_RECORDABLE_ANDROID)
            attribList.add(1)
        }
        attribList.add(EGL14.EGL_NONE)

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val ok = EGL14.eglChooseConfig(
            eglDisplay,
            attribList.toIntArray(),
            0,
            configs,
            0,
            configs.size,
            numConfigs,
            0
        )
        return if (ok && numConfigs[0] > 0) configs[0] else null
    }

    fun createWindowSurface(surface: Any): EGLSurface {
        val cfg = eglConfig ?: throw IllegalStateException("EGLConfig not initialized")
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, surfaceAttribs, 0)
        if (eglSurface == null || eglSurface === EGL14.EGL_NO_SURFACE || EGL14.eglGetError() != EGL14.EGL_SUCCESS) {
            throw RuntimeException("eglCreateWindowSurface failed")
        }
        return eglSurface
    }

    fun makeCurrent(eglSurface: EGLSurface): Boolean {
        if (!isReady || eglSurface === EGL14.EGL_NO_SURFACE) return false
        return EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    fun makeNothingCurrent() {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
        }
    }

    fun setPresentationTime(eglSurface: EGLSurface, nsecs: Long) {
        if (isReady && eglSurface !== EGL14.EGL_NO_SURFACE) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
        }
    }

    fun swapBuffers(eglSurface: EGLSurface): Boolean {
        if (!isReady || eglSurface === EGL14.EGL_NO_SURFACE) return false
        return EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    fun destroySurface(eglSurface: EGLSurface?) {
        if (eglSurface != null && eglSurface !== EGL14.EGL_NO_SURFACE && eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
        }
    }

    fun release() {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
            }
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglConfig = null
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}
