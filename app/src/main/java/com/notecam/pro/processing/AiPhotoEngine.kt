package com.notecam.pro.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.notecam.pro.camera.AspectRatioOption
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class AiSceneType(val badge: String) {
    BALANCED("AI · SMART"),
    PORTRAIT("AI · PORTRAIT"),
    LANDSCAPE("AI · SKY & SCENERY"),
    BACKLIT("AI · SMART HDR"),
    LOW_LIGHT("AI · LOW LIGHT"),
    VIVID_COLOR("AI · VIVID SCENE")
}

data class AiSceneAnalysis(
    val scene: AiSceneType,
    val meanLuma: Float,
    val darkFraction: Float,
    val brightFraction: Float,
    val skinFraction: Float,
    val skyFraction: Float,
    val awbGainR: Float,
    val awbGainG: Float,
    val awbGainB: Float,
    val autoShadowLift: Float,
    val autoHighlightRecover: Float,
    val autoContrastBoost: Float
)

/**
 * On-Device Computational AI Photo Enhancement Engine.
 *
 * Designed to outperform stock single-frame Camera2 JPEGs on Redmi Note 14 (MediaTek):
 * 1. Single-pass upright orientation baking + front mirror + exact aspect-ratio framing
 * 2. Scene Classification (Portrait / Sky Landscape / Backlit Smart HDR / Low Light / Vivid)
 * 3. Gentle Gray-World / Highlight-Safe Auto White Balance cast neutralization
 * 4. Fast Multi-Scale Retinex Local Tone Mapping (lifts murky shadows & rescues bright skies)
 * 5. Soft Semantic Region Masks (Sky depth boost, lush foliage, Skin-tone protection!)
 * 6. Exact iPhone Vivid / Leica / Cinema Photographic Style color grading
 * 7. Parallel Multi-Scale Noise-Gated & Skin-Protected Super-Detail Sharpening
 */
object AiPhotoEngine {

    private val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    private val parallelPool = Executors.newFixedThreadPool(workerCount)

    /**
     * Single-pass full-resolution JPEG pipeline:
     * Bakes exact upright orientation (zero double-rotation), applies optional front mirror
     * and exact aspect-ratio center crop, runs AI Smart HDR + Super-Detail + Photographic Style,
     * and compresses once at high quality.
     */
    fun enhanceJpeg(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean,
        targetAspect: AspectRatioOption,
        enableAi: Boolean,
        aiStrength: AiEnhanceStrength,
        filter: PhotoStyleFilter,
        filterIntensity: Float,
        jpegQuality: Int = 99
    ): Pair<ByteArray, AiSceneType> {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) return Pair(jpegBytes, AiSceneType.BALANCED)

        // Safely cap ultra-high-res 108MP to ~16MP working resolution so peak RAM stays smooth
        var sample = 1
        var longEdge = max(rawW, rawH)
        while (longEdge > 4608) {
            sample *= 2
            longEdge /= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts)
            ?: return Pair(jpegBytes, AiSceneType.BALANCED)

        var working = decoded
        try {
            // 1. Bake exact upright rotation + optional horizontal mirror once
            val normRot = ((rotationDegrees % 360) + 360) % 360
            if (normRot != 0 || mirrorHorizontally) {
                val matrix = Matrix()
                if (normRot != 0) matrix.postRotate(normRot.toFloat())
                if (mirrorHorizontally) matrix.postScale(-1f, 1f)
                val transformed = Bitmap.createBitmap(working, 0, 0, working.width, working.height, matrix, true)
                if (transformed !== working) {
                    working.recycle()
                    working = transformed
                }
            }

            // 2. Center-crop to exact target aspect ratio so saved photo matches viewfinder 1:1
            val cropped = cropToAspectIfNeeded(working, targetAspect)
            if (cropped !== working) {
                working.recycle()
                working = cropped
            }

            // Ensure mutable bitmap for pixel writeback
            if (!working.isMutable) {
                val mutableCopy = working.copy(Bitmap.Config.ARGB_8888, true)
                working.recycle()
                working = mutableCopy
            }

            val needsEnhancement = enableAi || (filter != PhotoStyleFilter.ORIGINAL && filterIntensity > 0.01f)
            val scene = if (needsEnhancement) {
                val w = working.width
                val h = working.height
                val pixels = IntArray(w * h)
                working.getPixels(pixels, 0, w, 0, 0, w, h)
                val analysis = enhancePixelsInPlace(
                    pixels = pixels,
                    width = w,
                    height = h,
                    enableAi = enableAi,
                    aiStrength = aiStrength,
                    filter = filter,
                    filterIntensity = filterIntensity
                )
                working.setPixels(pixels, 0, w, 0, 0, w, h)
                analysis.scene
            } else {
                AiSceneType.BALANCED
            }

            val baos = ByteArrayOutputStream(jpegBytes.size)
            working.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(88, 100), baos)
            return Pair(baos.toByteArray(), scene)
        } finally {
            if (!working.isRecycled) working.recycle()
        }
    }

    private fun cropToAspectIfNeeded(src: Bitmap, targetAspect: AspectRatioOption): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src

        val currentRatio = w.toDouble() / h.toDouble()
        val desiredRatio = when (targetAspect) {
            AspectRatioOption.RATIO_1_1 -> 1.0
            else -> if (h >= w) (1.0 / targetAspect.ratio) else targetAspect.ratio
        }
        if (abs(currentRatio - desiredRatio) <= 0.03) return src

        val cropW: Int
        val cropH: Int
        if (currentRatio > desiredRatio) {
            cropH = h
            cropW = (h * desiredRatio).roundToInt().coerceIn(1, w)
        } else {
            cropW = w
            cropH = (w / desiredRatio).roundToInt().coerceIn(1, h)
        }
        val left = ((w - cropW) / 2).coerceAtLeast(0)
        val top = ((h - cropH) / 2).coerceAtLeast(0)
        return Bitmap.createBitmap(src, left, top, cropW, cropH)
    }

    /**
     * Pure JVM-testable pixel enhancement pipeline operating in-place on ARGB_8888 [pixels].
     */
    fun enhancePixelsInPlace(
        pixels: IntArray,
        width: Int,
        height: Int,
        enableAi: Boolean,
        aiStrength: AiEnhanceStrength,
        filter: PhotoStyleFilter,
        filterIntensity: Float
    ): AiSceneAnalysis {
        val clampedIntensity = filterIntensity.coerceIn(0f, 1f)
        val analysis = analyzeScene(pixels, width, height)

        // Build smooth low-res local illumination map (Retinex/CLAHE-like local tone mapper)
        val mapW = min(width, 96).coerceAtLeast(1)
        val mapH = min(height, 96).coerceAtLeast(1)
        val localIllum = buildSmoothIlluminationMap(pixels, width, height, mapW, mapH)

        // Effective combined tuning parameters (AI Smart HDR + User Selected Filter)
        val aiScale = if (enableAi) aiStrength.scale else 0f
        val effShadowLift = (if (enableAi) analysis.autoShadowLift * aiScale else 0f) +
            filter.shadowLift * clampedIntensity
        val effHighlightRoll = (if (enableAi) -analysis.autoHighlightRecover * aiScale else 0f) +
            filter.highlightRoll * clampedIntensity
        val effContrast = 1f +
            (if (enableAi) analysis.autoContrastBoost * aiScale else 0f) +
            (filter.contrast - 1f) * clampedIntensity
        val effSaturation = 1f + (filter.saturation - 1f) * clampedIntensity
        val effVibrance = (if (enableAi) 0.14f * aiScale else 0f) + filter.vibrance * clampedIntensity
        val effWarmth = filter.warmth * clampedIntensity
        val effTint = filter.tint * clampedIntensity
        val effSkyBoost = (if (enableAi && analysis.scene == AiSceneType.LANDSCAPE) 0.14f * aiScale else 0f) +
            filter.skyBoost * clampedIntensity
        val effVignette = filter.vignette * clampedIntensity
        val effSplit = filter.splitTealOrange * clampedIntensity
        val effClarity = (if (enableAi) 0.34f * aiScale else 0f) + filter.clarity * clampedIntensity
        val applyMono = filter.monochrome && clampedIntensity > 0.01f

        val awbR = if (enableAi) analysis.awbGainR else 1f
        val awbG = if (enableAi) analysis.awbGainG else 1f
        val awbB = if (enableAi) analysis.awbGainB else 1f

        // Precompute 256-entry contrast S-curve LUT for ultra-fast inner loop
        val contrastLut = FloatArray(256) { idx ->
            val x = idx / 255f
            val centered = (x - 0.5f) * effContrast + 0.5f
            val smooth = x * x * (3f - 2f * x)
            val sCurveBlend = ((effContrast - 1f) * 0.45f).coerceIn(0f, 0.35f)
            (centered * (1f - sCurveBlend) + smooth * sCurveBlend).coerceIn(0f, 1f)
        }

        val lumaPlane = FloatArray(width * height)
        val skinMask = FloatArray(width * height)

        // Pass 1 (Parallel across CPU cores): AWB + Local Retinex Tone Mapping + Semantic Color + iPhone Filter
        runParallelRows(height) { startY, endY ->
            val inv255 = 1f / 255f
            val invW = 1f / max(1, width - 1).toFloat()
            val invH = 1f / max(1, height - 1).toFloat()

            for (y in startY until endY) {
                val rowOffset = y * width
                val vNorm = y * invH
                val dyCenter = (vNorm - 0.5f) * 2f
                val fyMap = vNorm * (mapH - 1)
                val my0 = fyMap.toInt().coerceIn(0, mapH - 1)
                val my1 = (my0 + 1).coerceAtMost(mapH - 1)
                val wy = fyMap - my0

                for (x in 0 until width) {
                    val idx = rowOffset + x
                    val px = pixels[idx]
                    var r = ((px shr 16) and 0xFF) * inv255
                    var g = ((px shr 8) and 0xFF) * inv255
                    var b = (px and 0xFF) * inv255

                    // 1. Intelligent Auto White Balance (neutralizes MediaTek indoor cast)
                    r = (r * awbR).coerceIn(0f, 1f)
                    g = (g * awbG).coerceIn(0f, 1f)
                    b = (b * awbB).coerceIn(0f, 1f)

                    // Soft skin-tone detector (YCbCr ellipse) so faces stay natural & silky!
                    val yVal = 0.299f * r + 0.587f * g + 0.114f * b
                    val cb = 0.5f - 0.168736f * r - 0.331264f * g + 0.5f * b
                    val cr = 0.5f + 0.5f * r - 0.418688f * g - 0.081312f * b
                    val skinProb = computeSkinProbability(yVal, cb, cr)
                    skinMask[idx] = skinProb

                    // 2. Contrast S-curve via LUT first (gives crisp midtone punch before local Smart HDR)
                    r = contrastLut[(r * 255f).toInt().coerceIn(0, 255)]
                    g = contrastLut[(g * 255f).toInt().coerceIn(0, 255)]
                    b = contrastLut[(b * 255f).toInt().coerceIn(0, 255)]

                    // 3. Local Retinex Smart HDR: True Gamma Shadow Lift & Highlight Recovery
                    val uNorm = x * invW
                    val fxMap = uNorm * (mapW - 1)
                    val mx0 = fxMap.toInt().coerceIn(0, mapW - 1)
                    val mx1 = (mx0 + 1).coerceAtMost(mapW - 1)
                    val wx = fxMap - mx0

                    val ill00 = localIllum[my0 * mapW + mx0]
                    val ill10 = localIllum[my0 * mapW + mx1]
                    val ill01 = localIllum[my1 * mapW + mx0]
                    val ill11 = localIllum[my1 * mapW + mx1]
                    val localL = (ill00 * (1f - wx) + ill10 * wx) * (1f - wy) +
                        (ill01 * (1f - wx) + ill11 * wx) * wy

                    if (abs(effShadowLift) > 0.005f || abs(effHighlightRoll) > 0.005f) {
                        val lumaPre = (0.299f * r + 0.587f * g + 0.114f * b).coerceAtLeast(1e-4f)
                        val shadowWeight = (1f - localL).coerceIn(0f, 1f).let { it * it }
                        val highWeight = localL.coerceIn(0f, 1f).let { it * it }

                        var targetLuma = lumaPre
                        if (effShadowLift > 0f && lumaPre < 0.75f) {
                            // True gamma shadow lift: opens dark detail while keeping true 0 black clean
                            val gamma = 1f / (1f + effShadowLift * 2.15f * shadowWeight)
                            targetLuma = targetLuma.pow(gamma)
                        } else if (effShadowLift < 0f && lumaPre < 0.65f) {
                            // Deepen shadows for Rich Contrast / Dramatic styles
                            val gamma = 1f + (-effShadowLift) * 1.4f * shadowWeight
                            targetLuma = targetLuma.pow(gamma)
                        }
                        if (abs(effHighlightRoll) > 0.005f && localL > 0.45f) {
                            val hiFactor = (1f + effHighlightRoll * 0.42f * highWeight).coerceIn(0.74f, 1.18f)
                            targetLuma *= hiFactor
                        }

                        val ratio = (targetLuma / lumaPre).coerceIn(0.65f, 2.25f)
                        r = softClip(r * ratio)
                        g = softClip(g * ratio)
                        b = softClip(b * ratio)
                    }

                    // 4. Warmth & Tint (iPhone Vivid Warm / Vivid Cool / Golden Hour)
                    if (abs(effWarmth) > 0.004f || abs(effTint) > 0.004f) {
                        val midWeight = 1f - abs(yVal - 0.5f) * 1.4f
                        val wScale = midWeight.coerceIn(0.25f, 1f)
                        r = (r + effWarmth * 0.14f * wScale + effTint * 0.06f * wScale).coerceIn(0f, 1f)
                        g = (g + effWarmth * 0.03f * wScale - effTint * 0.06f * wScale).coerceIn(0f, 1f)
                        b = (b - effWarmth * 0.15f * wScale + effTint * 0.05f * wScale).coerceIn(0f, 1f)
                    }

                    // 5. Semantic Sky & Lush Foliage Pop (protected away from skin!)
                    val nonSkin = 1f - skinProb
                    if (effSkyBoost > 0.01f && nonSkin > 0.2f && b > r + 0.04f && b > g * 0.92f) {
                        val skyMask = ((b - r) * 2.4f).coerceIn(0f, 1f) * nonSkin
                        // Deepen sky blues slightly while adding airy luminance clarity
                        b = (b + effSkyBoost * 0.16f * skyMask).coerceIn(0f, 1f)
                        r = (r - effSkyBoost * 0.06f * skyMask).coerceIn(0f, 1f)
                        g = (g + effSkyBoost * 0.02f * skyMask).coerceIn(0f, 1f)
                    }
                    if (enableAi && nonSkin > 0.3f && g > r + 0.03f && g > b + 0.03f) {
                        // Subtle lush emerald foliage boost
                        val greenMask = ((g - max(r, b)) * 2.5f).coerceIn(0f, 1f) * nonSkin
                        g = (g + 0.06f * aiScale * greenMask).coerceIn(0f, 1f)
                        r = (r - 0.02f * aiScale * greenMask).coerceIn(0f, 1f)
                    }

                    // 6. Cinematic Split-Tone (Teal Shadows + Amber Highlights)
                    if (effSplit > 0.01f) {
                        val lumaNow = 0.299f * r + 0.587f * g + 0.114f * b
                        val sh = (1f - lumaNow).coerceIn(0f, 1f)
                        val hi = lumaNow.coerceIn(0f, 1f)
                        r = (r - 0.07f * effSplit * sh + 0.09f * effSplit * hi).coerceIn(0f, 1f)
                        g = (g + 0.03f * effSplit * sh + 0.02f * effSplit * hi).coerceIn(0f, 1f)
                        b = (b + 0.09f * effSplit * sh - 0.08f * effSplit * hi).coerceIn(0f, 1f)
                    }

                    // 7. Smart Skin-Protected Vibrance + Saturation
                    val lumaFinal = 0.299f * r + 0.587f * g + 0.114f * b
                    if (applyMono) {
                        val mono = (0.26f * r + 0.62f * g + 0.12f * b).coerceIn(0f, 1f)
                        r = r * (1f - clampedIntensity) + mono * clampedIntensity
                        g = g * (1f - clampedIntensity) + mono * clampedIntensity
                        b = b * (1f - clampedIntensity) + mono * clampedIntensity
                    } else {
                        val maxC = max(r, max(g, b))
                        val minC = min(r, min(g, b))
                        val sat = maxC - minC
                        // Protect human skin tones from looking orange/sunburned when Vivid is strong!
                        val skinDamp = 1f - skinProb * 0.58f
                        val vibFactor = 1f + effVibrance * (1f - sat) * skinDamp
                        val satFactor = 1f + (effSaturation - 1f) * skinDamp
                        val totalChroma = (vibFactor * satFactor).coerceIn(0f, 1.65f)
                        r = (lumaFinal + (r - lumaFinal) * totalChroma).coerceIn(0f, 1f)
                        g = (lumaFinal + (g - lumaFinal) * totalChroma).coerceIn(0f, 1f)
                        b = (lumaFinal + (b - lumaFinal) * totalChroma).coerceIn(0f, 1f)
                    }

                    // 8. Subtle Leica / Dramatic Optical Vignette
                    if (effVignette > 0.005f) {
                        val dxCenter = (uNorm - 0.5f) * 2f
                        val r2 = (dxCenter * dxCenter + dyCenter * dyCenter) * 0.5f
                        val vig = (1f - effVignette * r2 * r2).coerceIn(0.55f, 1f)
                        r *= vig
                        g *= vig
                        b *= vig
                    }

                    lumaPlane[idx] = 0.299f * r + 0.587f * g + 0.114f * b
                    val rr = (r * 255f).roundToInt().coerceIn(0, 255)
                    val gg = (g * 255f).roundToInt().coerceIn(0, 255)
                    val bb = (b * 255f).roundToInt().coerceIn(0, 255)
                    pixels[idx] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
            }
        }

        // Pass 2 (Parallel): Multi-Scale Noise-Gated & Skin-Protected Super-Detail Sharpening
        if (effClarity > 0.02f && width >= 5 && height >= 5) {
            val fineAmount = (effClarity * 0.95f).coerceIn(0f, 0.90f)
            val mediumAmount = (effClarity * 0.32f).coerceIn(0f, 0.30f)
            val noiseGate = if (analysis.scene == AiSceneType.LOW_LIGHT) 0.024f else 0.012f

            runParallelRows(height) { startY, endY ->
                for (y in startY until endY) {
                    val r0 = y * width
                    val rm1 = max(0, y - 1) * width
                    val rp1 = min(height - 1, y + 1) * width
                    val rm2 = max(0, y - 2) * width
                    val rp2 = min(height - 1, y + 2) * width

                    for (x in 0 until width) {
                        val idx = r0 + x
                        val xm1 = max(0, x - 1)
                        val xp1 = min(width - 1, x + 1)
                        val xm2 = max(0, x - 2)
                        val xp2 = min(width - 1, x + 2)

                        val c = lumaPlane[idx]
                        // Fine 3x3 detail
                        val blurFine = (
                            lumaPlane[rm1 + x] + lumaPlane[rp1 + x] +
                                lumaPlane[r0 + xm1] + lumaPlane[r0 + xp1]
                            ) * 0.25f
                        val fineDetail = c - blurFine

                        // Medium 5x5 local clarity
                        val blurMed = (
                            lumaPlane[rm2 + x] + lumaPlane[rp2 + x] +
                                lumaPlane[r0 + xm2] + lumaPlane[r0 + xp2] +
                                lumaPlane[rm1 + xm1] + lumaPlane[rm1 + xp1] +
                                lumaPlane[rp1 + xm1] + lumaPlane[rp1 + xp1]
                            ) * 0.125f
                        val medDetail = c - blurMed

                        val absFine = abs(fineDetail)
                        if (absFine <= noiseGate && abs(medDetail) <= noiseGate * 1.4f) continue

                        // Smooth noise gate ramp + skin softness protection
                        val gateRamp = ((absFine - noiseGate) / (noiseGate * 2f)).coerceIn(0f, 1f)
                        val skinDamp = 1f - skinMask[idx] * 0.65f
                        val rawDelta = (fineDetail * fineAmount * gateRamp + medDetail * mediumAmount) * skinDamp
                        // Clamp halo overshoot cleanly
                        val deltaInt = (rawDelta.coerceIn(-0.14f, 0.14f) * 255f).roundToInt()
                        if (deltaInt == 0) continue

                        val px = pixels[idx]
                        val rr = (((px shr 16) and 0xFF) + deltaInt).coerceIn(0, 255)
                        val gg = (((px shr 8) and 0xFF) + deltaInt).coerceIn(0, 255)
                        val bb = ((px and 0xFF) + deltaInt).coerceIn(0, 255)
                        pixels[idx] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                    }
                }
            }
        }

        return analysis
    }

    /**
     * Fast scene analysis on strided samples (< 3ms on 12MP) to drive adaptive AI HDR,
     * white balance cast correction, and semantic scene tagging.
     */
    fun analyzeScene(pixels: IntArray, width: Int, height: Int): AiSceneAnalysis {
        val stepX = max(1, width / 96)
        val stepY = max(1, height / 96)
        val inv255 = 1f / 255f

        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumLuma = 0.0
        var darkCount = 0
        var brightCount = 0
        var skinCount = 0
        var skyCount = 0
        var vividCount = 0
        var total = 0

        var y = 0
        while (y < height) {
            val row = y * width
            var x = 0
            while (x < width) {
                val px = pixels[row + x]
                val r = ((px shr 16) and 0xFF) * inv255
                val g = ((px shr 8) and 0xFF) * inv255
                val b = (px and 0xFF) * inv255

                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                sumR += r
                sumG += g
                sumB += b
                sumLuma += luma

                if (luma < 0.18f) darkCount++
                if (luma > 0.85f) brightCount++

                val cb = 0.5f - 0.168736f * r - 0.331264f * g + 0.5f * b
                val cr = 0.5f + 0.5f * r - 0.418688f * g - 0.081312f * b
                if (computeSkinProbability(luma, cb, cr) > 0.55f) skinCount++

                if (luma > 0.40f && b > r + 0.07f && b >= g * 0.94f) skyCount++
                val sat = max(r, max(g, b)) - min(r, min(g, b))
                if (sat > 0.32f) vividCount++

                total++
                x += stepX
            }
            y += stepY
        }

        val n = total.coerceAtLeast(1).toFloat()
        val meanLuma = (sumLuma / n).toFloat()
        val darkFrac = darkCount / n
        val brightFrac = brightCount / n
        val skinFrac = skinCount / n
        val skyFrac = skyCount / n
        val vividFrac = vividCount / n

        // Gentle Gray-World AWB (blended only 30% and clamped to [0.90, 1.10] so sunsets stay golden!)
        val avgR = (sumR / n).toFloat().coerceAtLeast(0.05f)
        val avgG = (sumG / n).toFloat().coerceAtLeast(0.05f)
        val avgB = (sumB / n).toFloat().coerceAtLeast(0.05f)
        val gray = (avgR + avgG + avgB) / 3f
        val awbBlend = if (vividFrac > 0.35f) 0.14f else 0.30f
        val gainR = (1f + ((gray / avgR) - 1f) * awbBlend).coerceIn(0.91f, 1.09f)
        val gainG = (1f + ((gray / avgG) - 1f) * awbBlend).coerceIn(0.93f, 1.07f)
        val gainB = (1f + ((gray / avgB) - 1f) * awbBlend).coerceIn(0.91f, 1.09f)

        val scene = when {
            darkFrac > 0.22f && brightFrac > 0.14f -> AiSceneType.BACKLIT
            meanLuma < 0.24f || darkFrac > 0.48f -> AiSceneType.LOW_LIGHT
            skinFrac > 0.12f -> AiSceneType.PORTRAIT
            skyFrac > 0.10f -> AiSceneType.LANDSCAPE
            vividFrac > 0.28f -> AiSceneType.VIVID_COLOR
            else -> AiSceneType.BALANCED
        }

        val autoShadowLift = when (scene) {
            AiSceneType.LOW_LIGHT -> 0.24f
            AiSceneType.BACKLIT -> 0.22f
            AiSceneType.PORTRAIT -> 0.12f
            else -> if (darkFrac > 0.25f) 0.14f else 0.08f
        }
        val autoHighlightRecover = when (scene) {
            AiSceneType.BACKLIT -> 0.22f
            AiSceneType.LANDSCAPE -> 0.15f
            else -> if (brightFrac > 0.15f) 0.14f else 0.06f
        }
        val autoContrast = when (scene) {
            AiSceneType.LOW_LIGHT -> 0.06f
            AiSceneType.PORTRAIT -> 0.08f
            else -> 0.12f
        }

        return AiSceneAnalysis(
            scene = scene,
            meanLuma = meanLuma,
            darkFraction = darkFrac,
            brightFraction = brightFrac,
            skinFraction = skinFrac,
            skyFraction = skyFrac,
            awbGainR = gainR,
            awbGainG = gainG,
            awbGainB = gainB,
            autoShadowLift = autoShadowLift,
            autoHighlightRecover = autoHighlightRecover,
            autoContrastBoost = autoContrast
        )
    }

    /**
     * Ultra-fast live scene classification directly from a 64-bin viewfinder luminance histogram.
     */
    fun classifyLiveHistogram(bins: FloatArray): AiSceneType {
        if (bins.size < 64) return AiSceneType.BALANCED
        var total = 0f
        var dark = 0f
        var bright = 0f
        var weightedSum = 0f
        for (i in 0 until 64) {
            val v = bins[i]
            total += v
            weightedSum += v * (i / 63f)
            if (i < 12) dark += v
            if (i >= 54) bright += v
        }
        if (total <= 1e-4f) return AiSceneType.BALANCED
        val mean = weightedSum / total
        val darkFrac = dark / total
        val brightFrac = bright / total
        return when {
            darkFrac > 0.22f && brightFrac > 0.14f -> AiSceneType.BACKLIT
            mean < 0.24f || darkFrac > 0.48f -> AiSceneType.LOW_LIGHT
            else -> AiSceneType.BALANCED
        }
    }

    private fun buildSmoothIlluminationMap(
        pixels: IntArray,
        width: Int,
        height: Int,
        mapW: Int,
        mapH: Int
    ): FloatArray {
        val map = FloatArray(mapW * mapH)
        val inv255 = 1f / 255f
        for (my in 0 until mapH) {
            val sy = ((my + 0.5f) * height / mapH).toInt().coerceIn(0, height - 1)
            val row = sy * width
            for (mx in 0 until mapW) {
                val sx = ((mx + 0.5f) * width / mapW).toInt().coerceIn(0, width - 1)
                val px = pixels[row + sx]
                val r = ((px shr 16) and 0xFF) * inv255
                val g = ((px shr 8) and 0xFF) * inv255
                val b = (px and 0xFF) * inv255
                map[my * mapW + mx] = 0.299f * r + 0.587f * g + 0.114f * b
            }
        }
        // Two fast separable 5-tap box blur passes give a wide smooth Retinex illumination field
        val temp = FloatArray(mapW * mapH)
        repeat(2) {
            // Horizontal
            for (y in 0 until mapH) {
                val r = y * mapW
                for (x in 0 until mapW) {
                    var sum = 0f
                    var cnt = 0
                    for (dx in -2..2) {
                        val xx = x + dx
                        if (xx in 0 until mapW) {
                            sum += map[r + xx]
                            cnt++
                        }
                    }
                    temp[r + x] = sum / cnt
                }
            }
            // Vertical
            for (y in 0 until mapH) {
                for (x in 0 until mapW) {
                    var sum = 0f
                    var cnt = 0
                    for (dy in -2..2) {
                        val yy = y + dy
                        if (yy in 0 until mapH) {
                            sum += temp[yy * mapW + x]
                            cnt++
                        }
                    }
                    map[y * mapW + x] = sum / cnt
                }
            }
        }
        return map
    }

    /**
     * Soft skin-tone membership [0..1] in normalized YCbCr space (Cb ~ 0.30..0.49, Cr ~ 0.52..0.68).
     */
    private fun computeSkinProbability(y: Float, cb: Float, cr: Float): Float {
        if (y < 0.12f || y > 0.94f) return 0f
        // Center of human skin chrominance across skin tones
        val dCb = (cb - 0.415f) / 0.075f
        val dCr = (cr - 0.595f) / 0.075f
        val distSq = dCb * dCb + dCr * dCr
        return if (distSq >= 2.2f) 0f else (1f - distSq / 2.2f).coerceIn(0f, 1f)
    }

    private fun softClip(v: Float): Float {
        if (v <= 0f) return 0f
        if (v <= 0.85f) return v
        // Smooth shoulder compression above 0.85 prevents harsh highlight clipping
        val excess = v - 0.85f
        return (0.85f + 0.15f * (excess / (excess + 0.15f))).coerceIn(0f, 1f)
    }

    private fun runParallelRows(height: Int, task: (startY: Int, endY: Int) -> Unit) {
        if (height < 64) {
            task(0, height)
            return
        }
        val chunks = workerCount.coerceAtMost(height)
        val latch = CountDownLatch(chunks)
        val rowsPerChunk = (height + chunks - 1) / chunks
        for (c in 0 until chunks) {
            val startY = c * rowsPerChunk
            val endY = min(height, startY + rowsPerChunk)
            if (startY >= endY) {
                latch.countDown()
                continue
            }
            parallelPool.execute {
                try {
                    task(startY, endY)
                } finally {
                    latch.countDown()
                }
            }
        }
        try {
            latch.await()
        } catch (_: InterruptedException) {
        }
    }
}
