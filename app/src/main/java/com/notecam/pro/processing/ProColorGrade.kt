package com.notecam.pro.processing

import kotlin.math.ln
import kotlin.math.pow

/**
 * Unified Pro Color & Tone Studio parameters applied identically across:
 * 1. Live 60fps OpenGL ES 2.0 Viewfinder
 * 2. Hardware EGL14 Cinema Video & Time-Lapse Recording
 * 3. Saved Photos (AiPhotoEngine & 50MP/108MP Native OpenCV Strips)
 * 4. Built-in NoteCam Pro Photo Editor
 */
data class ProColorGrade(
    val exposure: Float = 0f,     // -1.0 .. +1.0 EV offset
    val contrast: Float = 0f,     // -0.40 .. +0.40 delta
    val highlights: Float = 0f,   // -0.50 .. +0.50 delta
    val shadows: Float = 0f,      // -0.50 .. +0.50 delta
    val saturation: Float = 0f,   // -0.50 .. +0.50 delta
    val warmth: Float = 0f,       // -0.50 .. +0.50 delta
    val tint: Float = 0f,         // -0.50 .. +0.50 delta
    val kelvinWb: Int? = null     // null = Auto/Preset WB; 2500..8500 = Manual Kelvin WB
) {
    val isNeutral: Boolean
        get() = kotlin.math.abs(exposure) < 0.005f &&
            kotlin.math.abs(contrast) < 0.005f &&
            kotlin.math.abs(highlights) < 0.005f &&
            kotlin.math.abs(shadows) < 0.005f &&
            kotlin.math.abs(saturation) < 0.005f &&
            kotlin.math.abs(warmth) < 0.005f &&
            kotlin.math.abs(tint) < 0.005f &&
            kelvinWb == null

    /**
     * Returns normalized (gainR, gainG, gainB) white-balance multipliers relative to D55 daylight (5500K).
     * Higher Kelvin (>5500K) warms the scene (golden sunset / shade compensation);
     * Lower Kelvin (<5500K) cools the scene (tungsten / candle compensation).
     */
    fun computeKelvinRgbGains(): Triple<Float, Float, Float> {
        val k = kelvinWb ?: return Triple(1f, 1f, 1f)
        return KelvinWhiteBalance.kelvinToSceneGains(k)
    }

    companion object {
        val NEUTRAL = ProColorGrade()
    }
}

/**
 * Physically-calibrated Tanner / Planckian blackbody Kelvin White Balance converter (2500K – 8500K).
 * Reference neutral = 5500K daylight -> (1.0, 1.0, 1.0).
 */
object KelvinWhiteBalance {

    private val ref5500 = blackbodyRgb(5500)

    fun blackbodyRgb(kelvin: Int): Triple<Float, Float, Float> {
        val temp = kelvin.coerceIn(2000, 10000) / 100.0
        val r = if (temp <= 66.0) {
            255.0
        } else {
            (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(0.0, 255.0)
        }
        val g = if (temp <= 66.0) {
            (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(0.0, 255.0)
        } else {
            (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(0.0, 255.0)
        }
        val b = when {
            temp >= 66.0 -> 255.0
            temp <= 19.0 -> 0.0
            else -> (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(0.0, 255.0)
        }
        return Triple((r / 255.0).toFloat(), (g / 255.0).toFloat(), (b / 255.0).toFloat())
    }

    /**
     * Computes camera White Balance channel multipliers for [kelvin] (2500K..8500K)
     * normalized to preserve luminance (green = 1.0).
     * Just like a real DSLR/cinema camera:
     * - Dialing 2800K cancels warm tungsten light -> cooler/bluer output.
     * - Dialing 7500K compensates cool shade -> warmer/amber output.
     */
    fun kelvinToSceneGains(kelvin: Int): Triple<Float, Float, Float> {
        val clamped = kelvin.coerceIn(2500, 8500)
        // Camera WB sets the assumed illuminant: dividing by illuminant color relative to 5500K
        // makes low Kelvin (e.g. 3200K warm bulb) cool the image, and high Kelvin (7500K shade) warm it.
        val illum = blackbodyRgb(clamped)
        val rawR = (ref5500.first / illum.first.coerceAtLeast(0.15f))
        val rawG = (ref5500.second / illum.second.coerceAtLeast(0.15f))
        val rawB = (ref5500.third / illum.third.coerceAtLeast(0.15f))

        // Normalize around green channel and blend gracefully so extreme Kelvin never clips channels harshly
        val normR = (rawR / rawG).coerceIn(0.72f, 1.38f)
        val normB = (rawB / rawG).coerceIn(0.68f, 1.42f)
        val blend = 0.72f
        val finalR = 1f + (normR - 1f) * blend
        val finalB = 1f + (normB - 1f) * blend
        return Triple(finalR, 1f, finalB)
    }
}
