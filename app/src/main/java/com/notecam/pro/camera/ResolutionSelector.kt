package com.notecam.pro.camera

import kotlin.math.abs

data class Dims(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height.toLong()
    val aspectRatio: Double get() = if (height == 0) 0.0 else width.toDouble() / height.toDouble()
    val megapixels: Double get() = area / 1_000_000.0

    override fun toString(): String = "${width}×${height}"
}

data class PhotoSizeSelection(
    val size: Dims,
    val requiresMaxResPixelMode: Boolean
)

/**
 * Pure, hardware-agnostic resolution & FPS selection rules tuned for low-latency
 * viewfinder preview and maximum capture quality (including API 31+ 108MP Ultra-HiRes)
 * across Redmi Note 14 variants.
 */
object ResolutionSelector {

    /**
     * Picks the sharpest still capture size matching [targetAspect], including Android 12+
     * Ultra-High-Resolution 108MP/200MP streams ([ultraHiResSizes]) when [preferHiRes] is true.
     */
    fun choosePhotoSizeWithMode(
        standardSizes: List<Dims>,
        hiResSizes: List<Dims>,
        ultraHiResSizes: List<Dims> = emptyList(),
        targetAspect: AspectRatioOption,
        preferHiRes: Boolean
    ): PhotoSizeSelection {
        val desiredRatio = when (targetAspect) {
            AspectRatioOption.RATIO_1_1 -> 4.0 / 3.0
            else -> targetAspect.ratio
        }

        if (preferHiRes) {
            val stdBest = pickBestMatchingAspect(hiResSizes + standardSizes, desiredRatio, capFastPool = false)
            val ultraBest = if (ultraHiResSizes.isNotEmpty()) {
                pickBestMatchingAspect(ultraHiResSizes, desiredRatio, capFastPool = false)
            } else {
                null
            }
            if (ultraBest != null && (stdBest == null || ultraBest.area > stdBest.area)) {
                return PhotoSizeSelection(size = ultraBest, requiresMaxResPixelMode = true)
            }
            return PhotoSizeSelection(size = stdBest ?: Dims(1920, 1080), requiresMaxResPixelMode = false)
        }

        val fastBest = pickBestMatchingAspect(standardSizes, desiredRatio, capFastPool = true)
            ?: Dims(1920, 1080)
        return PhotoSizeSelection(size = fastBest, requiresMaxResPixelMode = false)
    }

    fun choosePhotoSize(
        standardSizes: List<Dims>,
        hiResSizes: List<Dims>,
        targetAspect: AspectRatioOption,
        preferHiRes: Boolean
    ): Dims = choosePhotoSizeWithMode(
        standardSizes = standardSizes,
        hiResSizes = hiResSizes,
        ultraHiResSizes = emptyList(),
        targetAspect = targetAspect,
        preferHiRes = preferHiRes
    ).size

    private fun pickBestMatchingAspect(
        candidates: List<Dims>,
        desiredRatio: Double,
        capFastPool: Boolean
    ): Dims? {
        val distinct = candidates.distinct()
        if (distinct.isEmpty()) return null

        val matchingRatio = distinct.filter {
            abs(it.aspectRatio - desiredRatio) <= 0.08
        }
        val pool = if (matchingRatio.isNotEmpty()) matchingRatio else distinct

        if (!capFastPool) {
            return pool.maxBy { it.area }
        }
        val fastPool = pool.filter { it.area <= 20_500_000L }
        return if (fastPool.isNotEmpty()) {
            fastPool.maxBy { it.area }
        } else {
            pool.minBy { it.area }
        }
    }

    /**
     * Picks the best preview size matching [targetSize]'s aspect ratio while capping
     * at 1080p long-edge (1920×1080 / 1440×1080) to eliminate viewfinder lag on MediaTek GPUs.
     */
    fun choosePreviewSize(
        previewSizes: List<Dims>,
        targetSize: Dims,
        maxLongEdge: Int = 1920,
        maxShortEdge: Int = 1080
    ): Dims {
        if (previewSizes.isEmpty()) return Dims(1440, 1080)
        val targetRatio = targetSize.aspectRatio

        val bounded = previewSizes.filter {
            maxOf(it.width, it.height) <= maxLongEdge && minOf(it.width, it.height) <= maxShortEdge
        }.ifEmpty { previewSizes }

        val aspectMatches = bounded.filter {
            abs(it.aspectRatio - targetRatio) <= 0.04
        }
        if (aspectMatches.isNotEmpty()) {
            val notLargerThanTarget = aspectMatches.filter {
                it.width <= targetSize.width && it.height <= targetSize.height
            }
            return (notLargerThanTarget.ifEmpty { aspectMatches }).maxBy { it.area }
        }

        // Closest aspect ratio first, then largest area within cap
        return bounded.minWith(
            compareBy<Dims> { abs(it.aspectRatio - targetRatio) }
                .thenByDescending { it.area }
        )
    }

    /**
     * Resolves the best supported video size at or below [requested].
     * Guarantees zero crashes when a user selects 4K on a 1080p-capped Redmi Note 14 chipset.
     */
    fun chooseVideoSize(
        supportedVideoSizes: List<Dims>,
        requested: VideoResolutionOption
    ): Pair<Dims, Boolean> {
        if (supportedVideoSizes.isEmpty()) {
            return Pair(Dims(1920, 1080), requested == VideoResolutionOption.FHD_1080P)
        }

        // Exact match first
        val exact = supportedVideoSizes.firstOrNull {
            it.width == requested.width && it.height == requested.height
        }
        if (exact != null) return Pair(exact, true)

        // Otherwise pick highest 16:9 size whose width <= requested.width
        val sixteenByNine = supportedVideoSizes.filter {
            abs(it.aspectRatio - (16.0 / 9.0)) <= 0.08 && it.width <= requested.width
        }
        if (sixteenByNine.isNotEmpty()) {
            val best = sixteenByNine.maxBy { it.area }
            return Pair(best, best.width >= requested.width)
        }

        // Fallback to best 16:9 <= 1920x1080 or largest supported
        val fhdFallback = supportedVideoSizes
            .filter { it.width <= 1920 && it.height <= 1080 }
            .maxByOrNull { it.area }
            ?: supportedVideoSizes.maxBy { it.area }
        return Pair(fhdFallback, false)
    }

    /**
     * Picks the closest AE FPS range for video recording (e.g. [60,60] or [30,30]).
     */
    fun chooseVideoFpsRange(
        availableRanges: List<Pair<Int, Int>>,
        requestedFps: Int
    ): Pair<Int, Int> {
        if (availableRanges.isEmpty()) return Pair(30, 30)

        // Exact fixed FPS range first (best for smooth, constant-frame-rate video)
        availableRanges.firstOrNull { it.first == requestedFps && it.second == requestedFps }
            ?.let { return it }

        // Variable range peaking at requestedFps with highest floor
        availableRanges.filter { it.second == requestedFps }
            .maxByOrNull { it.first }
            ?.let { return it }

        // Fallback to fixed 30fps, then highest available peak <= 60
        availableRanges.firstOrNull { it.first == 30 && it.second == 30 }?.let { return it }
        return availableRanges.filter { it.second <= 60 }
            .maxWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
            ?: availableRanges.first()
    }

    /**
     * Computes exact JPEG orientation degrees from sensor orientation, device rotation, and lens facing.
     */
    fun computeJpegOrientation(
        sensorOrientation: Int,
        deviceOrientationDegrees: Int,
        isFrontFacing: Boolean
    ): Int {
        val roundedDevice = ((deviceOrientationDegrees + 45) / 90 * 90) % 360
        return if (isFrontFacing) {
            (sensorOrientation - roundedDevice + 360) % 360
        } else {
            (sensorOrientation + roundedDevice) % 360
        }
    }
}
