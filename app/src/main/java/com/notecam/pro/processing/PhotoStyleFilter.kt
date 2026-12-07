package com.notecam.pro.processing

/**
 * Shared Photographic Style / Filter definitions modeled after iPhone Photographic Styles
 * and flagship Leica/Cinema color grades.
 *
 * Every preset provides exact parameters consumed identically by BOTH:
 * 1. The live 60fps OpenGL ES 2.0 viewfinder shader (CameraGlPreviewView)
 * 2. The full-resolution CPU AiPhotoEngine post-processor
 */
enum class PhotoStyleFilter(
    val displayName: String,
    val shortBadge: String,
    val contrast: Float,         // 1.0 = neutral, >1.0 = punchier S-curve
    val saturation: Float,       // 1.0 = neutral
    val vibrance: Float,         // 0.0 = neutral, +0.35 = lush smart vibrance
    val warmth: Float,           // -1.0 (cool blue) .. +1.0 (warm golden)
    val tint: Float,             // -1.0 (green) .. +1.0 (magenta)
    val shadowLift: Float,       // -0.25 (crush blacks) .. +0.25 (open shadows)
    val highlightRoll: Float,    // -0.25 (recover/soften) .. +0.25 (brighten highs)
    val skyBoost: Float,         // Extra blue/cyan depth for outdoor skies
    val clarity: Float,          // Local micro-contrast boost
    val vignette: Float,         // 0.0 .. 0.40 optical edge darkening
    val splitTealOrange: Float,  // 0.0 .. 1.0 cinematic teal shadows + amber highs
    val monochrome: Boolean = false
) {
    IPHONE_VIVID(
        displayName = "iPhone Vivid",
        shortBadge = "VIVID",
        contrast = 1.16f,
        saturation = 1.12f,
        vibrance = 0.36f,
        warmth = 0.06f,
        tint = 0.02f,
        shadowLift = 0.14f,
        highlightRoll = -0.08f,
        skyBoost = 0.22f,
        clarity = 0.28f,
        vignette = 0.04f,
        splitTealOrange = 0.0f
    ),
    VIVID_WARM(
        displayName = "Vivid Warm",
        shortBadge = "VIVID WARM",
        contrast = 1.14f,
        saturation = 1.10f,
        vibrance = 0.32f,
        warmth = 0.24f,
        tint = 0.04f,
        shadowLift = 0.12f,
        highlightRoll = -0.06f,
        skyBoost = 0.10f,
        clarity = 0.22f,
        vignette = 0.05f,
        splitTealOrange = 0.0f
    ),
    VIVID_COOL(
        displayName = "Vivid Cool",
        shortBadge = "VIVID COOL",
        contrast = 1.15f,
        saturation = 1.08f,
        vibrance = 0.30f,
        warmth = -0.18f,
        tint = -0.02f,
        shadowLift = 0.10f,
        highlightRoll = -0.04f,
        skyBoost = 0.26f,
        clarity = 0.25f,
        vignette = 0.04f,
        splitTealOrange = 0.0f
    ),
    RICH_CONTRAST(
        displayName = "Rich Contrast",
        shortBadge = "RICH",
        contrast = 1.28f,
        saturation = 1.08f,
        vibrance = 0.22f,
        warmth = 0.04f,
        tint = 0.0f,
        shadowLift = -0.10f,
        highlightRoll = -0.05f,
        skyBoost = 0.18f,
        clarity = 0.34f,
        vignette = 0.10f,
        splitTealOrange = 0.0f
    ),
    DRAMATIC(
        displayName = "Dramatic",
        shortBadge = "DRAMATIC",
        contrast = 1.26f,
        saturation = 0.86f,
        vibrance = 0.08f,
        warmth = -0.08f,
        tint = -0.03f,
        shadowLift = -0.12f,
        highlightRoll = -0.14f,
        skyBoost = 0.14f,
        clarity = 0.42f,
        vignette = 0.20f,
        splitTealOrange = 0.12f
    ),
    LEICA_VIBRANT(
        displayName = "Leica Vibrant",
        shortBadge = "LEICA",
        contrast = 1.22f,
        saturation = 1.14f,
        vibrance = 0.26f,
        warmth = 0.05f,
        tint = 0.03f,
        shadowLift = -0.04f,
        highlightRoll = -0.10f,
        skyBoost = 0.20f,
        clarity = 0.36f,
        vignette = 0.22f,
        splitTealOrange = 0.0f
    ),
    GOLDEN_HOUR(
        displayName = "Golden Hour",
        shortBadge = "GOLDEN",
        contrast = 1.12f,
        saturation = 1.12f,
        vibrance = 0.26f,
        warmth = 0.32f,
        tint = 0.08f,
        shadowLift = 0.16f,
        highlightRoll = -0.06f,
        skyBoost = 0.0f,
        clarity = 0.18f,
        vignette = 0.10f,
        splitTealOrange = 0.15f
    ),
    CINE_TEAL(
        displayName = "Cine Teal",
        shortBadge = "CINEMA",
        contrast = 1.20f,
        saturation = 1.04f,
        vibrance = 0.16f,
        warmth = 0.02f,
        tint = -0.02f,
        shadowLift = -0.04f,
        highlightRoll = -0.12f,
        skyBoost = 0.12f,
        clarity = 0.30f,
        vignette = 0.18f,
        splitTealOrange = 0.55f
    ),
    NOIR_BW(
        displayName = "Noir B&W",
        shortBadge = "NOIR",
        contrast = 1.36f,
        saturation = 0.0f,
        vibrance = 0.0f,
        warmth = 0.0f,
        tint = 0.0f,
        shadowLift = -0.10f,
        highlightRoll = -0.06f,
        skyBoost = 0.0f,
        clarity = 0.44f,
        vignette = 0.24f,
        splitTealOrange = 0.0f,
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
        splitTealOrange = 0.0f
    )
}

enum class AiEnhanceStrength(val label: String, val scale: Float) {
    NATURAL("Natural", 0.65f),
    BALANCED("Balanced", 1.0f),
    ULTRA("Ultra Crisp", 1.35f)
}
