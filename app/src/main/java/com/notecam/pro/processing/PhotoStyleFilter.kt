package com.notecam.pro.processing

/**
 * Studio Photographic Styles calibrated after Apple iPhone 16 Pro Photographic Styles,
 * Leica M/SL optical color science, and Kodak Vision3 film stocks.
 *
 * v4.0 Recalibration:
 * - Zero artificial contrast crunch or harsh edge ringing ("border sharp" eliminated).
 * - Smooth ACES-inspired filmic highlight shoulder shared 1:1 across:
 *   1. Live 60fps OpenGL ES 2.0 Viewfinder
 *   2. Hardware-accelerated EGL14 Cinema Video Recording
 *   3. Full-resolution Native OpenCV / Photonic Photo Engine
 */
enum class PhotoStyleFilter(
    val displayName: String,
    val shortBadge: String,
    val contrast: Float,         // 1.0 = neutral, gentle photographic S-curve (capped to stay organic)
    val saturation: Float,       // 1.0 = neutral
    val vibrance: Float,         // Smart skin-protected vibrance
    val warmth: Float,           // -1.0 (cool) .. +1.0 (warm)
    val tint: Float,             // -1.0 (green) .. +1.0 (magenta)
    val shadowLift: Float,       // -0.20 .. +0.20 shadow tone balance
    val highlightRoll: Float,    // -0.25 .. +0.15 filmic highlight shoulder roll-off
    val skyBoost: Float,         // Natural outdoor sky blue depth (non-skin only)
    val clarity: Float,          // Gentle edge-guarded optical micro-texture (zero border halo)
    val vignette: Float,         // 0.0 .. 0.30 organic optical vignette
    val splitTealOrange: Float,  // 0.0 .. 0.60 subtle cinema split-tone
    val filmicShoulder: Float,   // 0.0 .. 1.0 ACES-style soft highlight compression
    val monochrome: Boolean = false
) {
    IPHONE_VIVID(
        displayName = "iPhone Vivid",
        shortBadge = "VIVID",
        contrast = 1.07f,
        saturation = 1.07f,
        vibrance = 0.24f,
        warmth = 0.04f,
        tint = 0.01f,
        shadowLift = 0.11f,
        highlightRoll = -0.10f,
        skyBoost = 0.16f,
        clarity = 0.08f,
        vignette = 0.03f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.65f
    ),
    IPHONE_NATURAL(
        displayName = "iPhone Natural",
        shortBadge = "NATURAL",
        contrast = 1.03f,
        saturation = 1.02f,
        vibrance = 0.10f,
        warmth = 0.02f,
        tint = 0.0f,
        shadowLift = 0.08f,
        highlightRoll = -0.10f,
        skyBoost = 0.06f,
        clarity = 0.05f,
        vignette = 0.02f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.72f
    ),
    VIVID_WARM(
        displayName = "Vivid Warm",
        shortBadge = "WARM",
        contrast = 1.06f,
        saturation = 1.06f,
        vibrance = 0.22f,
        warmth = 0.19f,
        tint = 0.03f,
        shadowLift = 0.10f,
        highlightRoll = -0.09f,
        skyBoost = 0.08f,
        clarity = 0.07f,
        vignette = 0.04f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.68f
    ),
    VIVID_COOL(
        displayName = "Vivid Cool",
        shortBadge = "COOL",
        contrast = 1.07f,
        saturation = 1.05f,
        vibrance = 0.20f,
        warmth = -0.15f,
        tint = -0.01f,
        shadowLift = 0.08f,
        highlightRoll = -0.08f,
        skyBoost = 0.18f,
        clarity = 0.08f,
        vignette = 0.03f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.65f
    ),
    RICH_CONTRAST(
        displayName = "Rich Contrast",
        shortBadge = "RICH",
        contrast = 1.15f,
        saturation = 1.05f,
        vibrance = 0.16f,
        warmth = 0.03f,
        tint = 0.0f,
        shadowLift = -0.06f,
        highlightRoll = -0.08f,
        skyBoost = 0.12f,
        clarity = 0.11f,
        vignette = 0.09f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.75f
    ),
    LEICA_AUTHENTIC(
        displayName = "Leica Authentic",
        shortBadge = "LEICA",
        contrast = 1.12f,
        saturation = 0.98f,
        vibrance = 0.12f,
        warmth = 0.05f,
        tint = 0.02f,
        shadowLift = -0.04f,
        highlightRoll = -0.12f,
        skyBoost = 0.08f,
        clarity = 0.09f,
        vignette = 0.20f,
        splitTealOrange = 0.04f,
        filmicShoulder = 0.85f
    ),
    LEICA_VIBRANT(
        displayName = "Leica Vibrant",
        shortBadge = "LEICA+",
        contrast = 1.11f,
        saturation = 1.08f,
        vibrance = 0.18f,
        warmth = 0.04f,
        tint = 0.02f,
        shadowLift = 0.02f,
        highlightRoll = -0.10f,
        skyBoost = 0.14f,
        clarity = 0.10f,
        vignette = 0.15f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.75f
    ),
    GOLDEN_HOUR(
        displayName = "Golden Hour",
        shortBadge = "GOLDEN",
        contrast = 1.06f,
        saturation = 1.06f,
        vibrance = 0.18f,
        warmth = 0.26f,
        tint = 0.06f,
        shadowLift = 0.12f,
        highlightRoll = -0.10f,
        skyBoost = 0.0f,
        clarity = 0.06f,
        vignette = 0.08f,
        splitTealOrange = 0.12f,
        filmicShoulder = 0.80f
    ),
    CINE_TEAL(
        displayName = "Cinema Film",
        shortBadge = "CINEMA",
        contrast = 1.12f,
        saturation = 1.01f,
        vibrance = 0.12f,
        warmth = 0.02f,
        tint = -0.02f,
        shadowLift = 0.02f,
        highlightRoll = -0.14f,
        skyBoost = 0.08f,
        clarity = 0.07f,
        vignette = 0.16f,
        splitTealOrange = 0.36f,
        filmicShoulder = 0.90f
    ),
    DRAMATIC(
        displayName = "Dramatic",
        shortBadge = "DRAMA",
        contrast = 1.16f,
        saturation = 0.88f,
        vibrance = 0.06f,
        warmth = -0.06f,
        tint = -0.02f,
        shadowLift = -0.08f,
        highlightRoll = -0.14f,
        skyBoost = 0.10f,
        clarity = 0.12f,
        vignette = 0.18f,
        splitTealOrange = 0.10f,
        filmicShoulder = 0.82f
    ),
    NOIR_BW(
        displayName = "Noir B&W",
        shortBadge = "NOIR",
        contrast = 1.24f,
        saturation = 0.0f,
        vibrance = 0.0f,
        warmth = 0.0f,
        tint = 0.0f,
        shadowLift = -0.06f,
        highlightRoll = -0.08f,
        skyBoost = 0.0f,
        clarity = 0.14f,
        vignette = 0.22f,
        splitTealOrange = 0.0f,
        filmicShoulder = 0.80f,
        monochrome = true
    ),
    ORIGINAL(
        displayName = "Original",
        shortBadge = "ORIG",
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
        filmicShoulder = 0.0f
    )
}

enum class AiEnhanceStrength(val label: String, val scale: Float) {
    NATURAL("Natural", 0.60f),
    BALANCED("Balanced", 0.88f),
    ULTRA("Studio HDR", 1.12f)
}

/**
 * Controls hardware ISP edge enhancement & optical micro-texture refinement.
 *
 * - NATURAL_SOFT (default): Disables harsh MediaTek ISP edge ringing (EDGE_MODE_OFF) on
 *   BOTH video & photo, applying only ultra-gentle edge-guarded optical micro-texture so
 *   images look organic and halo-free like an iPhone 16 Pro / Leica camera.
 * - BALANCED: Keeps video halo-free (EDGE_MODE_OFF) with clean balanced optical photo texture.
 * - CRISP: Higher fine-texture clarity for architecture/landscapes while still clamping border halos.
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
        label = "iPhone Natural (Soft)",
        shortBadge = "SOFT",
        disableIspEdgeInVideo = true,
        disableIspEdgeInPhoto = true,
        opticalMicroTexture = 0.09f,
        haloDampStrength = 0.40f
    ),
    BALANCED(
        label = "Balanced Optical",
        shortBadge = "BAL",
        disableIspEdgeInVideo = true,
        disableIspEdgeInPhoto = true,
        opticalMicroTexture = 0.16f,
        haloDampStrength = 0.22f
    ),
    CRISP(
        label = "Crisp Detail",
        shortBadge = "CRISP",
        disableIspEdgeInVideo = true,
        disableIspEdgeInPhoto = false,
        opticalMicroTexture = 0.22f,
        haloDampStrength = 0.10f
    )
}
