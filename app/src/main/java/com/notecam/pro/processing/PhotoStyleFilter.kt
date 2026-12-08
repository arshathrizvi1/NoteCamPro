package com.notecam.pro.processing

/**
 * 21 Curated AI & Studio Photographic Styles + Original (v5.0), calibrated after
 * Apple iPhone 16 Pro Photographic Styles (Vivid, Natural, Amber, Rose Gold, Luminous),
 * Leica M/SL optical color science, and Fuji/Kodak/Pro-Mist cinema film aesthetics.
 *
 * Every filter shares unified parameters 1:1 across:
 * 1. Live 60fps OpenGL ES 2.0 Viewfinder (with live silky bilateral smoothing + soft glow)
 * 2. Hardware-accelerated EGL14 Cinema Video Recording
 * 3. Native OpenCV 4.10.0 Silky Photonic Photo Engine (both 12MP AI & Full 50MP/108MP Ultra-HD!)
 */
enum class PhotoStyleFilter(
    val displayName: String,
    val shortBadge: String,
    val swatchColor: Int,        // Visual color indicator dot in the filter carousel
    val contrast: Float,         // 1.0 = neutral, smooth organic tonal curve
    val saturation: Float,       // 1.0 = neutral
    val vibrance: Float,         // Smart skin-protected vibrance
    val warmth: Float,           // -1.0 (cool) .. +1.0 (warm)
    val tint: Float,             // -1.0 (green) .. +1.0 (magenta/rose)
    val shadowLift: Float,       // -0.20 .. +0.24 shadow tone balance
    val highlightRoll: Float,    // -0.25 .. +0.15 filmic highlight shoulder roll-off
    val skyBoost: Float,         // Natural outdoor sky blue depth (non-skin only)
    val clarity: Float,          // Gentle edge-guarded optical micro-texture (zero border halo)
    val vignette: Float,         // 0.0 .. 0.30 organic optical vignette
    val splitTealOrange: Float,  // 0.0 .. 0.60 subtle cinema split-tone
    val filmicShoulder: Float,   // 0.0 .. 1.0 ACES-style soft highlight compression
    val softGlow: Float,         // 0.0 .. 0.22 velvet optical highlight bloom / Apple glass glow
    val skinGlow: Float,         // 0.0 .. 0.16 warm luminous skin radiance & evenness
    val monochrome: Boolean = false,
    val isAdaptiveAi: Boolean = false
) {
    IPHONE_VIVID(
        displayName = "iPhone Vivid",
        shortBadge = "VIVID",
        swatchColor = 0xFFFFB74D.toInt(),
        contrast = 1.06f,
        saturation = 1.07f,
        vibrance = 0.24f,
        warmth = 0.04f,
        tint = 0.01f,
        shadowLift = 0.12f,
        highlightRoll = -0.10f,
        skyBoost = 0.16f,
        clarity = 0.06f,
        vignette = 0.03f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.70f,
        softGlow = 0.04f,
        skinGlow = 0.06f
    ),
    IPHONE_SILKY(
        displayName = "iPhone Silky",
        shortBadge = "SILKY",
        swatchColor = 0xFFFFE0B2.toInt(),
        contrast = 1.03f,
        saturation = 1.04f,
        vibrance = 0.18f,
        warmth = 0.06f,
        tint = 0.03f,
        shadowLift = 0.15f,
        highlightRoll = -0.12f,
        skyBoost = 0.10f,
        clarity = 0.02f,
        vignette = 0.02f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.80f,
        softGlow = 0.09f,
        skinGlow = 0.13f
    ),
    IPHONE_NATURAL(
        displayName = "iPhone Natural",
        shortBadge = "NATURAL",
        swatchColor = 0xFFE0E0E0.toInt(),
        contrast = 1.02f,
        saturation = 1.02f,
        vibrance = 0.10f,
        warmth = 0.02f,
        tint = 0.0f,
        shadowLift = 0.09f,
        highlightRoll = -0.10f,
        skyBoost = 0.06f,
        clarity = 0.04f,
        vignette = 0.02f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.74f,
        softGlow = 0.03f,
        skinGlow = 0.05f
    ),
    AI_AUTO_MAGIC(
        displayName = "AI Magic",
        shortBadge = "AI MAGIC",
        swatchColor = 0xFF7C4DFF.toInt(),
        contrast = 1.05f,
        saturation = 1.06f,
        vibrance = 0.22f,
        warmth = 0.03f,
        tint = 0.02f,
        shadowLift = 0.14f,
        highlightRoll = -0.12f,
        skyBoost = 0.15f,
        clarity = 0.05f,
        vignette = 0.03f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.76f,
        softGlow = 0.06f,
        skinGlow = 0.10f,
        isAdaptiveAi = true
    ),
    VIVID_WARM(
        displayName = "Vivid Warm",
        shortBadge = "WARM",
        swatchColor = 0xFFFF9800.toInt(),
        contrast = 1.05f,
        saturation = 1.06f,
        vibrance = 0.22f,
        warmth = 0.19f,
        tint = 0.03f,
        shadowLift = 0.11f,
        highlightRoll = -0.09f,
        skyBoost = 0.08f,
        clarity = 0.05f,
        vignette = 0.04f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.70f,
        softGlow = 0.05f,
        skinGlow = 0.08f
    ),
    VIVID_COOL(
        displayName = "Vivid Cool",
        shortBadge = "COOL",
        swatchColor = 0xFF4FC3F7.toInt(),
        contrast = 1.06f,
        saturation = 1.05f,
        vibrance = 0.20f,
        warmth = -0.15f,
        tint = -0.01f,
        shadowLift = 0.09f,
        highlightRoll = -0.08f,
        skyBoost = 0.18f,
        clarity = 0.06f,
        vignette = 0.03f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.68f,
        softGlow = 0.03f,
        skinGlow = 0.04f
    ),
    AMBER_GLOW(
        displayName = "Amber Glow",
        shortBadge = "AMBER",
        swatchColor = 0xFFFFA000.toInt(),
        contrast = 1.06f,
        saturation = 1.05f,
        vibrance = 0.16f,
        warmth = 0.22f,
        tint = 0.04f,
        shadowLift = 0.10f,
        highlightRoll = -0.11f,
        skyBoost = 0.04f,
        clarity = 0.04f,
        vignette = 0.06f,
        splitTealOrange = 0.06f,
        filmicShoulder = 0.80f,
        softGlow = 0.08f,
        skinGlow = 0.12f
    ),
    ROSE_GOLD(
        displayName = "Rose Gold",
        shortBadge = "ROSE",
        swatchColor = 0xFFF48FB1.toInt(),
        contrast = 1.04f,
        saturation = 1.03f,
        vibrance = 0.16f,
        warmth = 0.10f,
        tint = 0.14f,
        shadowLift = 0.14f,
        highlightRoll = -0.11f,
        skyBoost = 0.04f,
        clarity = 0.02f,
        vignette = 0.04f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.82f,
        softGlow = 0.10f,
        skinGlow = 0.14f
    ),
    LUMINOUS_SKIN(
        displayName = "Luminous",
        shortBadge = "GLOW",
        swatchColor = 0xFFFFF59D.toInt(),
        contrast = 1.01f,
        saturation = 1.02f,
        vibrance = 0.14f,
        warmth = 0.05f,
        tint = 0.04f,
        shadowLift = 0.20f,
        highlightRoll = -0.06f,
        skyBoost = 0.06f,
        clarity = 0.01f,
        vignette = 0.0f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.84f,
        softGlow = 0.12f,
        skinGlow = 0.16f
    ),
    SOFT_PEACH(
        displayName = "Soft Peach",
        shortBadge = "PEACH",
        swatchColor = 0xFFFFAB91.toInt(),
        contrast = 1.01f,
        saturation = 1.01f,
        vibrance = 0.15f,
        warmth = 0.15f,
        tint = 0.09f,
        shadowLift = 0.18f,
        highlightRoll = -0.10f,
        skyBoost = 0.02f,
        clarity = 0.01f,
        vignette = 0.03f,
        splitTealOrange = 0.04f,
        filmicShoulder = 0.85f,
        softGlow = 0.11f,
        skinGlow = 0.15f
    ),
    PARIS_CHIC(
        displayName = "Paris Chic",
        shortBadge = "PARIS",
        swatchColor = 0xFFD7CCC8.toInt(),
        contrast = 1.04f,
        saturation = 0.94f,
        vibrance = 0.10f,
        warmth = 0.07f,
        tint = 0.05f,
        shadowLift = 0.15f,
        highlightRoll = -0.08f,
        skyBoost = 0.04f,
        clarity = 0.03f,
        vignette = 0.08f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.86f,
        softGlow = 0.09f,
        skinGlow = 0.11f
    ),
    TOKYO_FILM(
        displayName = "Tokyo Film",
        shortBadge = "TOKYO",
        swatchColor = 0xFF80DEEA.toInt(),
        contrast = 1.07f,
        saturation = 0.96f,
        vibrance = 0.14f,
        warmth = -0.10f,
        tint = -0.06f,
        shadowLift = 0.10f,
        highlightRoll = -0.12f,
        skyBoost = 0.14f,
        clarity = 0.05f,
        vignette = 0.10f,
        splitTealOrange = 0.18f,
        filmicShoulder = 0.84f,
        softGlow = 0.06f,
        skinGlow = 0.05f
    ),
    DREAMY_MIST(
        displayName = "Dreamy Mist",
        shortBadge = "MIST",
        swatchColor = 0xFFCE93D8.toInt(),
        contrast = 1.02f,
        saturation = 1.01f,
        vibrance = 0.14f,
        warmth = 0.06f,
        tint = 0.06f,
        shadowLift = 0.16f,
        highlightRoll = -0.05f,
        skyBoost = 0.05f,
        clarity = 0.0f,
        vignette = 0.06f,
        splitTealOrange = 0.08f,
        filmicShoulder = 0.88f,
        softGlow = 0.18f,
        skinGlow = 0.14f
    ),
    EMERALD_LUSH(
        displayName = "Emerald Lush",
        shortBadge = "EMERALD",
        swatchColor = 0xFF66BB6A.toInt(),
        contrast = 1.08f,
        saturation = 1.08f,
        vibrance = 0.26f,
        warmth = -0.04f,
        tint = -0.08f,
        shadowLift = 0.08f,
        highlightRoll = -0.10f,
        skyBoost = 0.20f,
        clarity = 0.07f,
        vignette = 0.06f,
        splitTealOrange = 0.05f,
        filmicShoulder = 0.72f,
        softGlow = 0.04f,
        skinGlow = 0.04f
    ),
    GOLDEN_HOUR(
        displayName = "Golden Hour",
        shortBadge = "GOLDEN",
        swatchColor = 0xFFFFCA28.toInt(),
        contrast = 1.05f,
        saturation = 1.06f,
        vibrance = 0.18f,
        warmth = 0.26f,
        tint = 0.06f,
        shadowLift = 0.13f,
        highlightRoll = -0.10f,
        skyBoost = 0.0f,
        clarity = 0.04f,
        vignette = 0.08f,
        splitTealOrange = 0.12f,
        filmicShoulder = 0.82f,
        softGlow = 0.10f,
        skinGlow = 0.11f
    ),
    RICH_CONTRAST(
        displayName = "Rich Contrast",
        shortBadge = "RICH",
        swatchColor = 0xFF8D6E63.toInt(),
        contrast = 1.14f,
        saturation = 1.05f,
        vibrance = 0.16f,
        warmth = 0.03f,
        tint = 0.0f,
        shadowLift = -0.05f,
        highlightRoll = -0.08f,
        skyBoost = 0.12f,
        clarity = 0.08f,
        vignette = 0.09f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.76f,
        softGlow = 0.03f,
        skinGlow = 0.05f
    ),
    LEICA_AUTHENTIC(
        displayName = "Leica Auth",
        shortBadge = "LEICA",
        swatchColor = 0xFFE53935.toInt(),
        contrast = 1.11f,
        saturation = 0.98f,
        vibrance = 0.12f,
        warmth = 0.05f,
        tint = 0.02f,
        shadowLift = -0.03f,
        highlightRoll = -0.12f,
        skyBoost = 0.08f,
        clarity = 0.07f,
        vignette = 0.20f,
        splitTealOrange = 0.04f,
        filmicShoulder = 0.86f,
        softGlow = 0.05f,
        skinGlow = 0.05f
    ),
    LEICA_VIBRANT(
        displayName = "Leica Vibrant",
        shortBadge = "LEICA+",
        swatchColor = 0xFFFF5252.toInt(),
        contrast = 1.10f,
        saturation = 1.08f,
        vibrance = 0.18f,
        warmth = 0.04f,
        tint = 0.02f,
        shadowLift = 0.04f,
        highlightRoll = -0.10f,
        skyBoost = 0.14f,
        clarity = 0.07f,
        vignette = 0.14f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.76f,
        softGlow = 0.04f,
        skinGlow = 0.06f
    ),
    CINE_TEAL(
        displayName = "Cinema Film",
        shortBadge = "CINEMA",
        swatchColor = 0xFF26A69A.toInt(),
        contrast = 1.10f,
        saturation = 1.01f,
        vibrance = 0.12f,
        warmth = 0.02f,
        tint = -0.02f,
        shadowLift = 0.04f,
        highlightRoll = -0.14f,
        skyBoost = 0.08f,
        clarity = 0.05f,
        vignette = 0.16f,
        splitTealOrange = 0.36f,
        filmicShoulder = 0.90f,
        softGlow = 0.07f,
        skinGlow = 0.05f
    ),
    DRAMATIC(
        displayName = "Dramatic",
        shortBadge = "DRAMA",
        swatchColor = 0xFF546E7A.toInt(),
        contrast = 1.15f,
        saturation = 0.88f,
        vibrance = 0.06f,
        warmth = -0.06f,
        tint = -0.02f,
        shadowLift = -0.06f,
        highlightRoll = -0.14f,
        skyBoost = 0.10f,
        clarity = 0.09f,
        vignette = 0.18f,
        splitTealOrange = 0.10f,
        filmicShoulder = 0.82f,
        softGlow = 0.04f,
        skinGlow = 0.03f
    ),
    NOIR_BW(
        displayName = "Noir B&W",
        shortBadge = "NOIR",
        swatchColor = 0xFF9E9E9E.toInt(),
        contrast = 1.22f,
        saturation = 0.0f,
        vibrance = 0.0f,
        warmth = 0.0f,
        tint = 0.0f,
        shadowLift = -0.04f,
        highlightRoll = -0.08f,
        skyBoost = 0.0f,
        clarity = 0.10f,
        vignette = 0.22f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.82f,
        softGlow = 0.06f,
        skinGlow = 0.04f,
        monochrome = true
    ),
    ORIGINAL(
        displayName = "Original",
        shortBadge = "ORIG",
        swatchColor = 0xFF616161.toInt(),
        contrast = 1.0f,
        saturation = 1.0f,
        vibrance = 0.0f,
        warmth = 0.0f,
        tint = 0.0f,
        shadowLift = 0.0f,
        highlightRoll = 0.0f,
        skyBoost = 0.0f,
        clarity = 0.0f,
        vignette = 0.0f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.0f,
        softGlow = 0.0f,
        skinGlow = 0.0f
    )
}

enum class AiEnhanceStrength(val label: String, val scale: Float) {
    NATURAL("Natural", 0.60f),
    BALANCED("Balanced", 0.88f),
    ULTRA("Studio HDR", 1.12f)
}

/**
 * Controls hardware ISP edge enhancement & optical micro-texture refinement.
 */
enum class SharpnessProfile(
    val label: String,
    val shortBadge: String,
    val disableIspEdgeInVideo: Boolean,
    val disableIspEdgeInPhoto: Boolean,
    val opticalMicroTexture: Float,
    val haloDampStrength: Float
) {
    NATURAL_SOFT(
        label = "iPhone Soft",
        shortBadge = "SOFT",
        disableIspEdgeInVideo = true,
        disableIspEdgeInPhoto = true,
        opticalMicroTexture = 0.05f,
        haloDampStrength = 0.48f
    ),
    BALANCED(
        label = "Balanced Optical",
        shortBadge = "BAL",
        disableIspEdgeInVideo = true,
        disableIspEdgeInPhoto = true,
        opticalMicroTexture = 0.12f,
        haloDampStrength = 0.25f
    ),
    CRISP(
        label = "Crisp Detail",
        shortBadge = "CRISP",
        disableIspEdgeInVideo = true,
        disableIspEdgeInPhoto = false,
        opticalMicroTexture = 0.18f,
        haloDampStrength = 0.12f
    )
}

/**
 * Controls iPhone-grade velvety surface smoothness & frequency-separation skin polish
 * across BOTH photos (OpenCV Domain-Transform / Bilateral + Skin Frequency Separation)
 * AND live preview / recorded Cinema Video (60fps GPU edge-preserving bilateral smooth).
 */
enum class SmoothnessLevel(
    val label: String,
    val shortBadge: String,
    val photoLumaSmooth: Float,     // 0..1 edge-preserving global grain & surface smoothness
    val skinSilkyStrength: Float,   // 0..1 frequency-separation portrait skin silky polish
    val liveVideoSmooth: Float,     // 0..1 real-time 60fps GLSL bilateral video smooth
    val baseVelvetGlow: Float       // 0..0.10 creamy optical highlight diffusion
) {
    OFF(
        label = "Off (Raw Grain)",
        shortBadge = "RAW",
        photoLumaSmooth = 0.0f,
        skinSilkyStrength = 0.0f,
        liveVideoSmooth = 0.0f,
        baseVelvetGlow = 0.0f
    ),
    NATURAL(
        label = "Natural Smooth",
        shortBadge = "NAT",
        photoLumaSmooth = 0.38f,
        skinSilkyStrength = 0.36f,
        liveVideoSmooth = 0.30f,
        baseVelvetGlow = 0.02f
    ),
    IPHONE_SILKY(
        label = "iPhone Silky",
        shortBadge = "SILKY",
        photoLumaSmooth = 0.68f,
        skinSilkyStrength = 0.66f,
        liveVideoSmooth = 0.55f,
        baseVelvetGlow = 0.045f
    ),
    ULTRA_CREAMY(
        label = "Ultra Creamy",
        shortBadge = "CREAM",
        photoLumaSmooth = 0.90f,
        skinSilkyStrength = 0.86f,
        liveVideoSmooth = 0.78f,
        baseVelvetGlow = 0.08f
    )
}
