package com.notecam.pro.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.notecam.pro.camera.AspectRatioOption
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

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
 * On-Device Silky Photonic AI Photo Engine v5.0 (iPhone 16 Pro Grade + Full 50MP/108MP Support).
 *
 * 1. Full 50MP / 108MP Native Strip Support: when [preserveFullResolution] is enabled on
 *    Hi-Res photos (>4608px), routes through OpenCvPhotoEngine.enhanceFullResJpegInNativeStrips
 *    so 100% of native 50MP/108MP pixels are preserved with ZERO downsampling & ZERO OOM!
 * 2. Silky Smoothness Engine: pairs OpenCV's Gastal-Oliveira Domain-Transform filter +
 *    Frequency-Separation Skin Polish + Velvet Highlight Bloom (plus pure-Kotlin bilateral
 *    silky fallback for JVM testing) so faces, skies & shadows look creamy like an iPhone.
 * 3. Scene-Adaptive AI Auto Magic filter + 21 Studio/iPhone/Leica/Film styles.
 * 4. Directional Perpendicular-to-Edge Halo Ridge Suppressor (mathematically zero border ringing).
 */
object AiPhotoEngine {

    private val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    private val parallelPool = Executors.newFixedThreadPool(workerCount)

    fun enhanceJpeg(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean,
        targetAspect: AspectRatioOption,
        enableAi: Boolean,
        aiStrength: AiEnhanceStrength,
        sharpnessProfile: SharpnessProfile = SharpnessProfile.NATURAL_SOFT,
        smoothnessLevel: SmoothnessLevel = SmoothnessLevel.IPHONE_SILKY,
        filter: PhotoStyleFilter,
        filterIntensity: Float,
        jpegQuality: Int = 98,
        preserveFullResolution: Boolean = false,
        proColorGrade: ProColorGrade = ProColorGrade.NEUTRAL,
        cubeLut: CubeLut3D? = null,
        lutIntensity: Float = 0.80f,
        portraitAperture: Float? = null,
        portraitFocusX: Float = 0.5f,
        portraitFocusY: Float = 0.44f,
        watermarkStyle: WatermarkStyle = WatermarkStyle.NONE,
        exifInfo: PhotoExifInfo = PhotoExifInfo()
    ): Pair<ByteArray, AiSceneType> {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) return Pair(jpegBytes, AiSceneType.BALANCED)

        val longEdgeRaw = max(rawW, rawH)

        // FULL 50MP / 108MP ULTRA-HD PATH: process natively in C++ strips without downsampling to 12MP!
        if (preserveFullResolution && portraitAperture == null && longEdgeRaw > 4608) {
            OpenCvPhotoEngine.enhanceFullResJpegInNativeStrips(
                jpegBytes = jpegBytes,
                rotationDegrees = rotationDegrees,
                mirrorHorizontally = mirrorHorizontally,
                targetAspect = targetAspect,
                enableAi = enableAi,
                aiStrength = aiStrength,
                sharpnessProfile = sharpnessProfile,
                smoothnessLevel = smoothnessLevel,
                filter = filter,
                filterIntensity = filterIntensity,
                jpegQuality = jpegQuality,
                proColorGrade = proColorGrade,
                cubeLut = cubeLut,
                lutIntensity = lutIntensity
            )?.let { return it }
        }

        // Standard fast 12MP–16MP working resolution (bounded safely for Java Bitmap heap)
        var sample = 1
        var longEdge = longEdgeRaw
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

            val cropped = cropToAspectIfNeeded(working, targetAspect)
            if (cropped !== working) {
                working.recycle()
                working = cropped
            }

            if (!working.isMutable) {
                val mutableCopy = working.copy(Bitmap.Config.ARGB_8888, true)
                working.recycle()
                working = mutableCopy
            }

            // Optional AI Computational Portrait Bokeh (applied cleanly before tonal color grade!)
            if (portraitAperture != null) {
                PortraitBokehProcessor.applyPortraitBokehInPlace(
                    bitmap = working,
                    fNumber = portraitAperture,
                    focusNormX = portraitFocusX,
                    focusNormY = portraitFocusY
                )
            }

            val hasLut = cubeLut != null && lutIntensity > 0.01f
            val needsEnhancement = enableAi ||
                (filter != PhotoStyleFilter.ORIGINAL && filterIntensity > 0.01f) ||
                smoothnessLevel != SmoothnessLevel.OFF ||
                !proColorGrade.isNeutral ||
                hasLut

            val scene = if (needsEnhancement) {
                val w = working.width
                val h = working.height
                val prePixels = IntArray(w * h)
                working.getPixels(prePixels, 0, w, 0, 0, w, h)
                val quickAnalysis = analyzeScene(prePixels, w, h)

                val totalGlow = (smoothnessLevel.baseVelvetGlow + filter.softGlow * filterIntensity.coerceIn(0f, 1f))
                    .coerceIn(0f, 0.22f)

                // Native OpenCV Silky Domain-Transform + Skin Frequency Separation + Guided Base Map
                val nativeGuided = if (enableAi || smoothnessLevel != SmoothnessLevel.OFF) {
                    OpenCvPhotoEngine.preConditionAndBuildGuidedBase(
                        bitmap = working,
                        lowLightDenoise = quickAnalysis.scene == AiSceneType.LOW_LIGHT,
                        sharpnessProfile = sharpnessProfile,
                        smoothnessLevel = smoothnessLevel,
                        velvetGlow = totalGlow
                    )
                } else {
                    null
                }

                if (nativeGuided != null) {
                    working.getPixels(prePixels, 0, w, 0, 0, w, h)
                }

                val analysis = enhancePixelsInPlace(
                    pixels = prePixels,
                    width = w,
                    height = h,
                    enableAi = enableAi,
                    aiStrength = aiStrength,
                    filter = filter,
                    filterIntensity = filterIntensity,
                    sharpnessProfile = sharpnessProfile,
                    smoothnessLevel = smoothnessLevel,
                    precomputedGuidedBase = nativeGuided,
                    alreadyNativeSmoothed = nativeGuided != null,
                    proColorGrade = proColorGrade,
                    cubeLut = cubeLut,
                    lutIntensity = lutIntensity
                )
                working.setPixels(prePixels, 0, w, 0, 0, w, h)
                analysis.scene
            } else {
                AiSceneType.BALANCED
            }

            // Optional Pro Leica / Cinema Dark / Minimal EXIF Watermark Frame
            if (watermarkStyle != WatermarkStyle.NONE) {
                val framed = WatermarkRenderer.applyToBitmap(working, watermarkStyle, exifInfo)
                if (framed !== working) {
                    working.recycle()
                    working = framed
                }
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
     * Pure JVM-testable Photonic Silky enhancement pipeline operating in-place on ARGB_8888 [pixels].
     */
    fun enhancePixelsInPlace(
        pixels: IntArray,
        width: Int,
        height: Int,
        enableAi: Boolean,
        aiStrength: AiEnhanceStrength,
        filter: PhotoStyleFilter,
        filterIntensity: Float,
        sharpnessProfile: SharpnessProfile = SharpnessProfile.NATURAL_SOFT,
        smoothnessLevel: SmoothnessLevel = SmoothnessLevel.IPHONE_SILKY,
        precomputedGuidedBase: Triple<FloatArray, Int, Int>? = null,
        alreadyNativeSmoothed: Boolean = false,
        proColorGrade: ProColorGrade = ProColorGrade.NEUTRAL,
        cubeLut: CubeLut3D? = null,
        lutIntensity: Float = 0.80f
    ): AiSceneAnalysis {
        val analysis = analyzeScene(pixels, width, height)
        val (guidedIllum, mapW, mapH) = precomputedGuidedBase ?: run {
            val mw = min(width, 128).coerceAtLeast(1)
            val mh = min(height, 128).coerceAtLeast(1)
            Triple(buildGuidedIlluminationMap(pixels, width, height, mw, mh), mw, mh)
        }
        enhanceStripInPlace(
            pixels = pixels,
            width = width,
            stripHeight = height,
            stripStartY = 0,
            fullHeight = height,
            globalAnalysis = analysis,
            guidedIllum = guidedIllum,
            mapW = mapW,
            mapH = mapH,
            enableAi = enableAi,
            aiStrength = aiStrength,
            sharpnessProfile = sharpnessProfile,
            smoothnessLevel = smoothnessLevel,
            filter = filter,
            filterIntensity = filterIntensity,
            alreadyNativeSmoothed = alreadyNativeSmoothed,
            proColorGrade = proColorGrade,
            cubeLut = cubeLut,
            lutIntensity = lutIntensity
        )
        return analysis
    }

    /**
     * Strip-capable Photonic Silky kernel shared by BOTH standard 12MP path AND Full 50MP/108MP Native Strips!
     */
    fun enhanceStripInPlace(
        pixels: IntArray,
        width: Int,
        stripHeight: Int,
        stripStartY: Int,
        fullHeight: Int,
        globalAnalysis: AiSceneAnalysis,
        guidedIllum: FloatArray,
        mapW: Int,
        mapH: Int,
        enableAi: Boolean,
        aiStrength: AiEnhanceStrength,
        sharpnessProfile: SharpnessProfile,
        smoothnessLevel: SmoothnessLevel,
        filter: PhotoStyleFilter,
        filterIntensity: Float,
        alreadyNativeSmoothed: Boolean,
        proColorGrade: ProColorGrade = ProColorGrade.NEUTRAL,
        cubeLut: CubeLut3D? = null,
        lutIntensity: Float = 0.80f
    ) {
        val clampedIntensity = filterIntensity.coerceIn(0f, 1f)
        val clampedLutIntensity = if (cubeLut != null) lutIntensity.coerceIn(0f, 1f) else 0f
        val aiScale = if (enableAi) aiStrength.scale else 0f

        // Pure-Kotlin Edge-Preserving Silky Surface Smoother fallback (when OpenCV native not run)
        if (!alreadyNativeSmoothed && smoothnessLevel.photoLumaSmooth > 0.05f && width >= 5 && stripHeight >= 5) {
            applyPureKotlinBilateralSmooth(pixels, width, stripHeight, smoothnessLevel)
        }

        // Scene-Adaptive AI Auto Magic boost when user picks AI_AUTO_MAGIC
        val adaptiveWarmth = if (filter.isAdaptiveAi) {
            when (globalAnalysis.scene) {
                AiSceneType.PORTRAIT -> 0.07f
                AiSceneType.LOW_LIGHT -> 0.06f
                AiSceneType.LANDSCAPE -> -0.02f
                else -> 0.03f
            }
        } else 0f
        val adaptiveSky = if (filter.isAdaptiveAi && globalAnalysis.scene == AiSceneType.LANDSCAPE) 0.10f else 0f
        val adaptiveSkinGlow = if (filter.isAdaptiveAi && globalAnalysis.scene == AiSceneType.PORTRAIT) 0.08f else 0f

        val effExposureMul = if (abs(proColorGrade.exposure) > 0.005f) {
            2.0.pow(proColorGrade.exposure.toDouble()).toFloat().coerceIn(0.45f, 2.2f)
        } else 1f

        val effShadowLift = (
            (if (enableAi) globalAnalysis.autoShadowLift * aiScale else 0f) +
                filter.shadowLift * clampedIntensity +
                proColorGrade.shadows * 0.48f
            ).coerceIn(-0.35f, 0.45f)

        val effHighlightRoll = (
            (if (enableAi) -globalAnalysis.autoHighlightRecover * aiScale else 0f) +
                filter.highlightRoll * clampedIntensity +
                proColorGrade.highlights * 0.50f
            ).coerceIn(-0.42f, 0.30f)

        val aiContrastDelta = if (enableAi) globalAnalysis.autoContrastBoost * aiScale * 0.50f else 0f
        val filterContrastDelta = (filter.contrast - 1f) * clampedIntensity
        val effContrast = (1f + aiContrastDelta + filterContrastDelta + proColorGrade.contrast).coerceIn(0.65f, 1.45f)

        val effSaturation = (1f + (filter.saturation - 1f) * clampedIntensity + proColorGrade.saturation).coerceIn(0f, 1.75f)
        val effVibrance = (
            (if (enableAi) 0.07f * aiScale else 0f) + filter.vibrance * clampedIntensity
            ).coerceIn(0f, 0.34f)
        val effWarmth = ((filter.warmth + adaptiveWarmth) * clampedIntensity + proColorGrade.warmth).coerceIn(-0.85f, 0.85f)
        val effTint = (filter.tint * clampedIntensity + proColorGrade.tint).coerceIn(-0.85f, 0.85f)
        val effSkyBoost = (
            (if (enableAi && globalAnalysis.scene == AiSceneType.LANDSCAPE) 0.10f * aiScale else 0f) +
                (filter.skyBoost + adaptiveSky) * clampedIntensity
            ).coerceIn(0f, 0.26f)
        val effVignette = filter.vignette * clampedIntensity
        val effSplit = filter.splitTealOrange * clampedIntensity
        val effFilmic = max(
            if (enableAi) 0.68f * aiScale else 0f,
            filter.filmicShoulder * clampedIntensity
        ).coerceIn(0f, 0.92f)
        val effSkinGlow = (
            (filter.skinGlow + adaptiveSkinGlow) * clampedIntensity +
                smoothnessLevel.skinSilkyStrength * 0.05f
            ).coerceIn(0f, 0.20f)
        val applyMono = filter.monochrome && clampedIntensity > 0.01f

        // Smooth optical micro-texture (zero border halo; softened automatically when Silky is high)
        val silkyDamp = 1f - smoothnessLevel.photoLumaSmooth * 0.45f
        val effOpticalTexture = (
            if (enableAi) sharpnessProfile.opticalMicroTexture * (0.75f + 0.25f * aiScale) * silkyDamp
            else filter.clarity * clampedIntensity * 0.55f * silkyDamp
            ).coerceIn(0f, 0.22f)

        // Manual Kelvin WB (2500K-8500K) overrides auto-AWB cast when set in Pro mode!
        val (kR, kG, kB) = proColorGrade.computeKelvinRgbGains()
        val hasManualKelvin = proColorGrade.kelvinWb != null
        val awbR = if (hasManualKelvin) kR else if (enableAi) globalAnalysis.awbGainR else 1f
        val awbG = if (hasManualKelvin) kG else if (enableAi) globalAnalysis.awbGainG else 1f
        val awbB = if (hasManualKelvin) kB else if (enableAi) globalAnalysis.awbGainB else 1f

        val contrastLut = FloatArray(256) { idx ->
            val x = idx / 255f
            val centered = (x - 0.5f) * effContrast + 0.5f
            val smooth = x * x * (3f - 2f * x)
            val sBlend = ((effContrast - 1f) * 0.42f).coerceIn(0f, 0.25f)
            val curved = (centered * (1f - sBlend) + smooth * sBlend).coerceIn(0f, 1f)
            applyFilmicShoulder(curved, effFilmic)
        }

        val lumaPlane = FloatArray(width * stripHeight)
        val skinMask = FloatArray(width * stripHeight)

        // Pass 1 (Parallel): Exposure + Kelvin/AWB + Guided Smart HDR + Filmic + Skin Radiance + 22 Styles + 3D LUT
        runParallelRows(stripHeight) { startY, endY ->
            val inv255 = 1f / 255f
            val invW = 1f / max(1, width - 1).toFloat()
            val invFullH = 1f / max(1, fullHeight - 1).toFloat()
            val lutOut = FloatArray(3)

            for (y in startY until endY) {
                val globalY = stripStartY + y
                val rowOffset = y * width
                val vNorm = (globalY * invFullH).coerceIn(0f, 1f)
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

                    // 1. Pro Studio Exposure + Kelvin WB / Gentle AWB cast removal
                    r = softClip(r * awbR * effExposureMul)
                    g = softClip(g * awbG * effExposureMul)
                    b = softClip(b * awbB * effExposureMul)

                    // Soft YCbCr human skin probability mask
                    val yVal = 0.299f * r + 0.587f * g + 0.114f * b
                    val cb = 0.5f - 0.168736f * r - 0.331264f * g + 0.5f * b
                    val cr = 0.5f + 0.5f * r - 0.418688f * g - 0.081312f * b
                    val skinProb = computeSkinProbability(yVal, cb, cr)
                    skinMask[idx] = skinProb

                    // 2. Smooth photographic contrast + ACES highlight shoulder
                    r = contrastLut[(r * 255f).toInt().coerceIn(0, 255)]
                    g = contrastLut[(g * 255f).toInt().coerceIn(0, 255)]
                    b = contrastLut[(b * 255f).toInt().coerceIn(0, 255)]

                    // 3. Edge-Preserving Guided Local Smart HDR (zero haloing across borders!)
                    val uNorm = x * invW
                    val fxMap = uNorm * (mapW - 1)
                    val mx0 = fxMap.toInt().coerceIn(0, mapW - 1)
                    val mx1 = (mx0 + 1).coerceAtMost(mapW - 1)
                    val wx = fxMap - mx0

                    val ill00 = guidedIllum[my0 * mapW + mx0]
                    val ill10 = guidedIllum[my0 * mapW + mx1]
                    val ill01 = guidedIllum[my1 * mapW + mx0]
                    val ill11 = guidedIllum[my1 * mapW + mx1]
                    val guidedBase = (ill00 * (1f - wx) + ill10 * wx) * (1f - wy) +
                        (ill01 * (1f - wx) + ill11 * wx) * wy

                    val lumaPre = (0.299f * r + 0.587f * g + 0.114f * b).coerceAtLeast(1e-4f)
                    val edgeBlend = (abs(lumaPre - guidedBase) * 2.5f).coerceIn(0f, 0.70f)
                    val localL = guidedBase * (1f - edgeBlend) + lumaPre * edgeBlend

                    if (abs(effShadowLift) > 0.005f || abs(effHighlightRoll) > 0.005f) {
                        val shadowWeight = (1f - localL).coerceIn(0f, 1f).let { it * it }
                        val highWeight = localL.coerceIn(0f, 1f).let { it * it }

                        var targetLuma = lumaPre
                        if (effShadowLift > 0f && lumaPre < 0.72f) {
                            val gamma = 1f / (1f + effShadowLift * 1.95f * shadowWeight)
                            targetLuma = targetLuma.pow(gamma)
                        } else if (effShadowLift < 0f && lumaPre < 0.62f) {
                            val gamma = 1f + (-effShadowLift) * 1.25f * shadowWeight
                            targetLuma = targetLuma.pow(gamma)
                        }
                        if (abs(effHighlightRoll) > 0.005f && localL > 0.48f) {
                            val hiFactor = (1f + effHighlightRoll * 0.36f * highWeight).coerceIn(0.74f, 1.22f)
                            targetLuma *= hiFactor
                        }

                        val ratio = (targetLuma / lumaPre).coerceIn(0.65f, 2.15f)
                        r = softClip(r * ratio)
                        g = softClip(g * ratio)
                        b = softClip(b * ratio)
                    }

                    // 4. Radiant Silky Skin Luminosity Lift (iPhone Portrait Glow!)
                    if (effSkinGlow > 0.005f && skinProb > 0.05f) {
                        val lift = effSkinGlow * skinProb * (1f - yVal * 0.65f)
                        r = softClip(r + lift * 0.24f)
                        g = softClip(g + lift * 0.21f)
                        b = softClip(b + lift * 0.18f)
                    }

                    // 5. Warmth & Tint (midtone-weighted so blacks & whites stay pure!)
                    if (abs(effWarmth) > 0.004f || abs(effTint) > 0.004f) {
                        val midWeight = (1f - abs(yVal - 0.5f) * 1.5f).coerceIn(0.20f, 1f)
                        r = (r + effWarmth * 0.13f * midWeight + effTint * 0.055f * midWeight).coerceIn(0f, 1f)
                        g = (g + effWarmth * 0.025f * midWeight - effTint * 0.045f * midWeight).coerceIn(0f, 1f)
                        b = (b - effWarmth * 0.14f * midWeight + effTint * 0.045f * midWeight).coerceIn(0f, 1f)
                    }

                    // 6. Semantic Sky & Lush Foliage Pop (strictly protected away from human skin!)
                    val nonSkin = 1f - skinProb
                    if (effSkyBoost > 0.01f && nonSkin > 0.25f && b > r + 0.04f && b > g * 0.92f) {
                        val skyMask = ((b - r) * 2.2f).coerceIn(0f, 1f) * nonSkin
                        b = (b + effSkyBoost * 0.13f * skyMask).coerceIn(0f, 1f)
                        r = (r - effSkyBoost * 0.05f * skyMask).coerceIn(0f, 1f)
                        g = (g + effSkyBoost * 0.015f * skyMask).coerceIn(0f, 1f)
                    }
                    if (enableAi && nonSkin > 0.35f && g > r + 0.03f && g > b + 0.03f) {
                        val greenBoost = if (filter == PhotoStyleFilter.EMERALD_LUSH) 0.09f else 0.045f
                        val greenMask = ((g - max(r, b)) * 2.2f).coerceIn(0f, 1f) * nonSkin
                        g = (g + greenBoost * aiScale * greenMask).coerceIn(0f, 1f)
                        r = (r - 0.015f * aiScale * greenMask).coerceIn(0f, 1f)
                    }

                    // 7. Cinema Split-Tone (Teal Shadows + Warm Highlights)
                    if (effSplit > 0.01f) {
                        val lumaNow = 0.299f * r + 0.587f * g + 0.114f * b
                        val sh = (1f - lumaNow).coerceIn(0f, 1f)
                        val hi = lumaNow.coerceIn(0f, 1f)
                        r = (r - 0.06f * effSplit * sh + 0.075f * effSplit * hi).coerceIn(0f, 1f)
                        g = (g + 0.025f * effSplit * sh + 0.015f * effSplit * hi).coerceIn(0f, 1f)
                        b = (b + 0.075f * effSplit * sh - 0.065f * effSplit * hi).coerceIn(0f, 1f)
                    }

                    // 8. Smart Skin-Protected Vibrance + Saturation OR Silver-Gelatin Noir B&W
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
                        val skinDamp = 1f - skinProb * 0.68f
                        val vibFactor = 1f + effVibrance * (1f - sat) * skinDamp
                        val satFactor = 1f + (effSaturation - 1f) * skinDamp
                        val totalChroma = (vibFactor * satFactor).coerceIn(0f, 1.55f)
                        r = (lumaFinal + (r - lumaFinal) * totalChroma).coerceIn(0f, 1f)
                        g = (lumaFinal + (g - lumaFinal) * totalChroma).coerceIn(0f, 1f)
                        b = (lumaFinal + (b - lumaFinal) * totalChroma).coerceIn(0f, 1f)
                    }

                    // 9. Custom / Built-In 3D .cube LUT Grading (Trilinear Interpolation!)
                    if (cubeLut != null && clampedLutIntensity > 0.01f) {
                        cubeLut.lookupRgb(r, g, b, lutOut)
                        r = r * (1f - clampedLutIntensity) + lutOut[0] * clampedLutIntensity
                        g = g * (1f - clampedLutIntensity) + lutOut[1] * clampedLutIntensity
                        b = b * (1f - clampedLutIntensity) + lutOut[2] * clampedLutIntensity
                    }

                    // 10. Gentle Optical Leica/Cinema Vignette
                    if (effVignette > 0.005f) {
                        val dxCenter = (uNorm - 0.5f) * 2f
                        val r2 = (dxCenter * dxCenter + dyCenter * dyCenter) * 0.5f
                        val vig = (1f - effVignette * r2 * r2).coerceIn(0.62f, 1f)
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

        // Pass 2 (Parallel): Directional Perpendicular-to-Edge Halo Ridge Suppressor & Soft Micro-Texture
        if ((effOpticalTexture > 0.01f || sharpnessProfile.haloDampStrength > 0.05f) && width >= 5 && stripHeight >= 5) {
            val noiseGate = if (globalAnalysis.scene == AiSceneType.LOW_LIGHT) 0.022f else 0.014f
            val haloDamp = sharpnessProfile.haloDampStrength

            runParallelRows(stripHeight) { startY, endY ->
                for (y in startY until endY) {
                    val r0 = y * width
                    val rm1 = max(0, y - 1) * width
                    val rp1 = min(stripHeight - 1, y + 1) * width

                    for (x in 0 until width) {
                        val idx = r0 + x
                        val xm1 = max(0, x - 1)
                        val xp1 = min(width - 1, x + 1)

                        val c = lumaPlane[idx]
                        val top = lumaPlane[rm1 + x]
                        val bot = lumaPlane[rp1 + x]
                        val lft = lumaPlane[r0 + xm1]
                        val rgt = lumaPlane[r0 + xp1]

                        val tl = lumaPlane[rm1 + xm1]
                        val tr = lumaPlane[rm1 + xp1]
                        val bl = lumaPlane[rp1 + xm1]
                        val br = lumaPlane[rp1 + xp1]

                        val minN = min(min(min(top, bot), min(lft, rgt)), min(min(tl, tr), min(bl, br)))
                        val maxN = max(max(max(top, bot), max(lft, rgt)), max(max(tl, tr), max(bl, br)))

                        val gx = (tr + 2f * rgt + br) - (tl + 2f * lft + bl)
                        val gy = (bl + 2f * bot + br) - (tl + 2f * top + tr)
                        val absGx = abs(gx)
                        val absGy = abs(gy)
                        val gradMag = sqrt(gx * gx + gy * gy) * 0.25f

                        val blur3 = (
                            4f * c + 2f * (top + bot + lft + rgt) + (tl + tr + bl + br)
                            ) * 0.0625f
                        val fineDetail = c - blur3

                        val edgeGuard = exp(-(gradMag * gradMag) / (2f * 0.085f * 0.085f))

                        var sharpDelta = 0f
                        val absFine = abs(fineDetail)
                        if (effOpticalTexture > 0.01f && absFine > noiseGate && edgeGuard > 0.05f) {
                            val gateRamp = ((absFine - noiseGate) / (noiseGate * 2f)).coerceIn(0f, 1f)
                            val skinDamp = 1f - skinMask[idx] * 0.85f
                            sharpDelta = (fineDetail * effOpticalTexture * gateRamp * edgeGuard * skinDamp)
                                .coerceIn(-0.028f, 0.028f)
                        }

                        var deRingDelta = 0f
                        if (haloDamp > 0.05f && gradMag > 0.12f) {
                            val crossA: Float
                            val crossB: Float
                            when {
                                absGx > absGy * 1.4f -> {
                                    crossA = lft; crossB = rgt
                                }
                                absGy > absGx * 1.4f -> {
                                    crossA = top; crossB = bot
                                }
                                gx * gy > 0f -> {
                                    crossA = tl; crossB = br
                                }
                                else -> {
                                    crossA = tr; crossB = bl
                                }
                            }
                            val crossMax = max(crossA, crossB)
                            val crossMin = min(crossA, crossB)
                            if (c > crossMax + 0.015f) {
                                deRingDelta = -((c - crossMax) * haloDamp).coerceIn(0f, 0.14f)
                            } else if (c < crossMin - 0.015f) {
                                deRingDelta = ((crossMin - c) * haloDamp).coerceIn(0f, 0.14f)
                            }
                        }

                        val finalDelta = if (deRingDelta != 0f) {
                            deRingDelta
                        } else {
                            val proposed = c + sharpDelta
                            when {
                                sharpDelta > 0f && proposed > maxN -> max(c, maxN) - c
                                sharpDelta < 0f && proposed < minN -> min(c, minN) - c
                                else -> sharpDelta
                            }
                        }
                        val finalDeltaInt = (finalDelta * 255f).roundToInt()
                        if (finalDeltaInt == 0) continue

                        val px = pixels[idx]
                        val rr = (((px shr 16) and 0xFF) + finalDeltaInt).coerceIn(0, 255)
                        val gg = (((px shr 8) and 0xFF) + finalDeltaInt).coerceIn(0, 255)
                        val bb = ((px and 0xFF) + finalDeltaInt).coerceIn(0, 255)
                        pixels[idx] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                    }
                }
            }
        }
    }

    /**
     * Pure-Kotlin Edge-Preserving 5x5 Bilateral Silky Surface Smoother (fallback & JVM-testable).
     * Smooths grainy flat surfaces & skin while keeping strong object borders razor-sharp!
     */
    private fun applyPureKotlinBilateralSmooth(
        pixels: IntArray,
        width: Int,
        height: Int,
        smoothnessLevel: SmoothnessLevel
    ) {
        val src = pixels.copyOf()
        val strength = smoothnessLevel.photoLumaSmooth.coerceIn(0f, 1f)
        val sigmaR = 22f + strength * 22f // ~37 RGB range sigma: melts sensor grain while preserving real borders (>80 diff)
        val invTwoSigmaSq = -1f / (2f * sigmaR * sigmaR)
        val blend = (strength * 1.15f).coerceIn(0f, 0.94f)
        val offsets = intArrayOf(-2, -1, 0, 1, 2)

        runParallelRows(height) { startY, endY ->
            for (y in startY until endY) {
                val row = y * width
                for (x in 0 until width) {
                    val idx = row + x
                    val cPx = src[idx]
                    val cr = (cPx shr 16) and 0xFF
                    val cg = (cPx shr 8) and 0xFF
                    val cb = cPx and 0xFF

                    var accR = cr * 0.85f
                    var accG = cg * 0.85f
                    var accB = cb * 0.85f
                    var accW = 0.85f

                    for (dy in offsets) {
                        val ny = (y + dy).coerceIn(0, height - 1)
                        val nRow = ny * width
                        for (dx in offsets) {
                            if (dx == 0 && dy == 0) continue
                            val nx = (x + dx).coerceIn(0, width - 1)
                            val nPx = src[nRow + nx]
                            val nr = (nPx shr 16) and 0xFF
                            val ng = (nPx shr 8) and 0xFF
                            val nb = nPx and 0xFF

                            val dr = nr - cr
                            val dg = ng - cg
                            val db = nb - cb
                            val distSq = (dr * dr + dg * dg + db * db) / 3f
                            val spatialW = if (abs(dx) + abs(dy) <= 2) 0.90f else 0.55f
                            val w = spatialW * exp(distSq * invTwoSigmaSq)
                            accR += nr * w
                            accG += ng * w
                            accB += nb * w
                            accW += w
                        }
                    }

                    val smR = accR / accW
                    val smG = accG / accW
                    val smB = accB / accW
                    val outR = (cr * (1f - blend) + smR * blend).roundToInt().coerceIn(0, 255)
                    val outG = (cg * (1f - blend) + smG * blend).roundToInt().coerceIn(0, 255)
                    val outB = (cb * (1f - blend) + smB * blend).roundToInt().coerceIn(0, 255)
                    pixels[idx] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
                }
            }
        }
    }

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

        val avgR = (sumR / n).toFloat().coerceAtLeast(0.05f)
        val avgG = (sumG / n).toFloat().coerceAtLeast(0.05f)
        val avgB = (sumB / n).toFloat().coerceAtLeast(0.05f)
        val gray = (avgR + avgG + avgB) / 3f
        val awbBlend = if (vividFrac > 0.35f) 0.12f else 0.24f
        val gainR = (1f + ((gray / avgR) - 1f) * awbBlend).coerceIn(0.92f, 1.08f)
        val gainG = (1f + ((gray / avgG) - 1f) * awbBlend).coerceIn(0.94f, 1.06f)
        val gainB = (1f + ((gray / avgB) - 1f) * awbBlend).coerceIn(0.92f, 1.08f)

        val scene = when {
            darkFrac > 0.22f && brightFrac > 0.14f -> AiSceneType.BACKLIT
            meanLuma < 0.24f || darkFrac > 0.48f -> AiSceneType.LOW_LIGHT
            skinFrac > 0.12f -> AiSceneType.PORTRAIT
            skyFrac > 0.10f -> AiSceneType.LANDSCAPE
            vividFrac > 0.28f -> AiSceneType.VIVID_COLOR
            else -> AiSceneType.BALANCED
        }

        val autoShadowLift = when (scene) {
            AiSceneType.LOW_LIGHT -> 0.22f
            AiSceneType.BACKLIT -> 0.20f
            AiSceneType.PORTRAIT -> 0.12f
            else -> if (darkFrac > 0.25f) 0.12f else 0.06f
        }
        val autoHighlightRecover = when (scene) {
            AiSceneType.BACKLIT -> 0.20f
            AiSceneType.LANDSCAPE -> 0.14f
            else -> if (brightFrac > 0.15f) 0.12f else 0.05f
        }
        val autoContrast = when (scene) {
            AiSceneType.LOW_LIGHT -> 0.04f
            AiSceneType.PORTRAIT -> 0.04f
            else -> 0.06f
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

    fun buildGuidedIlluminationMap(
        pixels: IntArray,
        width: Int,
        height: Int,
        mapW: Int,
        mapH: Int
    ): FloatArray {
        val luma = FloatArray(mapW * mapH)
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
                luma[my * mapW + mx] = 0.299f * r + 0.587f * g + 0.114f * b
            }
        }
        val radius = max(2, min(mapW, mapH) / 10)
        val eps = 0.018f
        val meanI = fastBoxMean(luma, mapW, mapH, radius)
        val sqI = FloatArray(mapW * mapH) { i -> luma[i] * luma[i] }
        val corrI = fastBoxMean(sqI, mapW, mapH, radius)

        val a = FloatArray(mapW * mapH)
        val b = FloatArray(mapW * mapH)
        for (i in 0 until mapW * mapH) {
            val varI = (corrI[i] - meanI[i] * meanI[i]).coerceAtLeast(0f)
            val ai = varI / (varI + eps)
            a[i] = ai
            b[i] = meanI[i] - ai * meanI[i]
        }
        val meanA = fastBoxMean(a, mapW, mapH, radius)
        val meanB = fastBoxMean(b, mapW, mapH, radius)

        return FloatArray(mapW * mapH) { i ->
            (meanA[i] * luma[i] + meanB[i]).coerceIn(0f, 1f)
        }
    }

    private fun fastBoxMean(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val satW = w + 1
        val sat = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0.0
            val srcOff = y * w
            val satOff = (y + 1) * satW
            val prevSatOff = y * satW
            for (x in 0 until w) {
                rowSum += src[srcOff + x].toDouble()
                sat[satOff + x + 1] = sat[prevSatOff + x + 1] + rowSum
            }
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = min(h - 1, y + radius)
            val r0 = y0 * satW
            val r1 = (y1 + 1) * satW
            val rowOut = y * w
            for (x in 0 until w) {
                val x0 = max(0, x - radius)
                val x1 = min(w - 1, x + radius)
                val sum = sat[r1 + x1 + 1] - sat[r0 + x1 + 1] - sat[r1 + x0] + sat[r0 + x0]
                val area = (x1 - x0 + 1) * (y1 - y0 + 1)
                out[rowOut + x] = (sum / area).toFloat()
            }
        }
        return out
    }

    fun applyFilmicShoulder(x: Float, strength: Float): Float {
        if (strength <= 0.01f) return x.coerceIn(0f, 1f)
        val clamped = x.coerceIn(0f, 1f)
        val knee = 0.76f
        if (clamped <= knee) return clamped
        val t = (clamped - knee) / (1f - knee)
        val compressed = knee + (1f - knee) * (t / (1f + 0.42f * t))
        return (clamped * (1f - strength) + compressed * strength).coerceIn(0f, 1f)
    }

    private fun computeSkinProbability(y: Float, cb: Float, cr: Float): Float {
        if (y < 0.12f || y > 0.94f) return 0f
        val dCb = (cb - 0.415f) / 0.075f
        val dCr = (cr - 0.595f) / 0.075f
        val distSq = dCb * dCb + dCr * dCr
        return if (distSq >= 2.2f) 0f else (1f - distSq / 2.2f).coerceIn(0f, 1f)
    }

    private fun softClip(v: Float): Float {
        if (v <= 0f) return 0f
        if (v <= 0.84f) return v
        val excess = v - 0.84f
        return (0.84f + 0.16f * (excess / (excess + 0.16f))).coerceIn(0f, 1f)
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
