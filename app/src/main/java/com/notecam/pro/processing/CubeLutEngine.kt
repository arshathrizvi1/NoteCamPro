package com.notecam.pro.processing

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Industry-standard Adobe / DaVinci Resolve 3D `.cube` LUT container.
 * Stores [size]^3 RGB float entries in standard .cube R-fastest, G-middle, B-slowest order.
 */
data class CubeLut3D(
    val id: String,
    val title: String,
    val size: Int,
    val data: FloatArray, // length = size * size * size * 3, values in 0..1
    val isCustom: Boolean = false
) {
    /**
     * Exact trilinear 3D LUT lookup for CPU photo rendering & unit verification.
     */
    fun lookupRgb(rIn: Float, gIn: Float, bIn: Float, out: FloatArray) {
        val n = size
        val maxIdx = (n - 1).toFloat()
        val rPos = rIn.coerceIn(0f, 1f) * maxIdx
        val gPos = gIn.coerceIn(0f, 1f) * maxIdx
        val bPos = bIn.coerceIn(0f, 1f) * maxIdx

        val r0 = floor(rPos).toInt().coerceIn(0, n - 1)
        val g0 = floor(gPos).toInt().coerceIn(0, n - 1)
        val b0 = floor(bPos).toInt().coerceIn(0, n - 1)
        val r1 = min(r0 + 1, n - 1)
        val g1 = min(g0 + 1, n - 1)
        val b1 = min(b0 + 1, n - 1)

        val fr = rPos - r0
        val fg = gPos - g0
        val fb = bPos - b0

        val n2 = n * n
        val i000 = (b0 * n2 + g0 * n + r0) * 3
        val i100 = (b0 * n2 + g0 * n + r1) * 3
        val i010 = (b0 * n2 + g1 * n + r0) * 3
        val i110 = (b0 * n2 + g1 * n + r1) * 3
        val i001 = (b1 * n2 + g0 * n + r0) * 3
        val i101 = (b1 * n2 + g0 * n + r1) * 3
        val i011 = (b1 * n2 + g1 * n + r0) * 3
        val i111 = (b1 * n2 + g1 * n + r1) * 3

        for (c in 0 until 3) {
            val c00 = data[i000 + c] * (1f - fr) + data[i100 + c] * fr
            val c10 = data[i010 + c] * (1f - fr) + data[i110 + c] * fr
            val c01 = data[i001 + c] * (1f - fr) + data[i101 + c] * fr
            val c11 = data[i011 + c] * (1f - fr) + data[i111 + c] * fr
            val c0 = c00 * (1f - fg) + c10 * fg
            val c1 = c01 * (1f - fg) + c11 * fg
            out[c] = (c0 * (1f - fb) + c1 * fb).coerceIn(0f, 1f)
        }
    }

    /**
     * Packs this 3D LUT into a 2D RGB8 byte buffer of dimensions `(size * size) x size`
     * (horizontal blue slices: `x = b * size + r`, `y = g`) for zero-overhead OpenGL ES 2.0
     * hardware `GL_TEXTURE_2D` sampling at 60fps on every Android GPU!
     */
    fun packTo2dRgbBytes(): ByteArray {
        val n = size
        val width = n * n
        val height = n
        val bytes = ByteArray(width * height * 3)
        val n2 = n * n
        for (b in 0 until n) {
            for (g in 0 until n) {
                for (r in 0 until n) {
                    val srcIdx = (b * n2 + g * n + r) * 3
                    val dstX = b * n + r
                    val dstIdx = (g * width + dstX) * 3
                    bytes[dstIdx] = (data[srcIdx].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    bytes[dstIdx + 1] = (data[srcIdx + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    bytes[dstIdx + 2] = (data[srcIdx + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                }
            }
        }
        return bytes
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CubeLut3D) return false
        return id == other.id && size == other.size
    }

    override fun hashCode(): Int = id.hashCode() * 31 + size
}

/**
 * Full Adobe/DaVinci `.cube` 3D LUT parser, built-in cinema LUT library, and persistent local store.
 */
object CubeLutEngine {

    const val LUT_NONE_ID = "none"
    const val LUT_KODAK_2383 = "builtin_kodak_2383"
    const val LUT_FUJI_ETERNA = "builtin_fuji_eterna"
    const val LUT_BLOCKBUSTER = "builtin_blockbuster"
    const val LUT_NORDIC_MOOD = "builtin_nordic_mood"

    private val lutCache = mutableMapOf<String, CubeLut3D>()

    fun getBuiltinLuts(): List<CubeLut3D> = listOf(
        getOrBuildBuiltin(LUT_KODAK_2383),
        getOrBuildBuiltin(LUT_FUJI_ETERNA),
        getOrBuildBuiltin(LUT_BLOCKBUSTER),
        getOrBuildBuiltin(LUT_NORDIC_MOOD)
    )

    fun listAvailableLuts(context: Context): List<CubeLut3D> {
        val result = mutableListOf<CubeLut3D>()
        result.addAll(getBuiltinLuts())
        val dir = File(context.filesDir, "luts")
        if (dir.exists()) {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".cube", ignoreCase = true) }
                ?.sortedBy { it.name.lowercase() }
                ?.forEach { file ->
                    val id = "custom_${file.name}"
                    val cached = lutCache[id]
                    if (cached != null) {
                        result.add(cached)
                    } else {
                        try {
                            file.inputStream().use { stream ->
                                parseCubeStream(stream, id = id, fallbackTitle = file.nameWithoutExtension, isCustom = true)
                            }?.let { parsed ->
                                lutCache[id] = parsed
                                result.add(parsed)
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
        }
        return result
    }

    fun resolveLutById(context: Context, id: String?): CubeLut3D? {
        if (id.isNullOrBlank() || id == LUT_NONE_ID) return null
        lutCache[id]?.let { return it }
        return listAvailableLuts(context).firstOrNull { it.id == id }
    }

    /**
     * Imports a user `.cube` 3D LUT file from Android SAF [inputStream], validates it,
     * saves a persistent copy in `filesDir/luts/`, and returns the loaded [CubeLut3D].
     */
    fun importCustomCubeLut(context: Context, displayName: String, inputStream: InputStream): CubeLut3D? {
        val rawText = inputStream.bufferedReader().use { it.readText() }
        val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .let { if (it.endsWith(".cube", ignoreCase = true)) it else "$it.cube" }
        val id = "custom_$safeName"
        val parsed = parseCubeText(rawText, id = id, fallbackTitle = safeName.removeSuffix(".cube"), isCustom = true)
            ?: return null
        val dir = File(context.filesDir, "luts").apply { if (!exists()) mkdirs() }
        File(dir, safeName).writeText(rawText)
        lutCache[id] = parsed
        return parsed
    }

    fun parseCubeStream(
        stream: InputStream,
        id: String,
        fallbackTitle: String,
        isCustom: Boolean = false
    ): CubeLut3D? {
        val text = BufferedReader(InputStreamReader(stream)).use { it.readText() }
        return parseCubeText(text, id = id, fallbackTitle = fallbackTitle, isCustom = isCustom)
    }

    /**
     * Parses an Adobe/Resolve `.cube` 3D LUT file (supports 17x17x17, 33x33x33, 65x65x65,
     * downsampling >33 cubes automatically to 33^3 so GPU 2D texture stays <= 1089x33!).
     */
    fun parseCubeText(
        content: String,
        id: String,
        fallbackTitle: String,
        isCustom: Boolean = false
    ): CubeLut3D? {
        var title = fallbackTitle
        var lutSize = 0
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        val values = ArrayList<Float>(17 * 17 * 17 * 3)

        content.lineSequence().forEach { rawLine ->
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) return@forEach
            when {
                line.startsWith("TITLE", ignoreCase = true) -> {
                    val extracted = line.substringAfter(' ', "").trim().trim('"')
                    if (extracted.isNotEmpty()) title = extracted
                }
                line.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                    lutSize = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
                }
                line.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 4) {
                        domainMin = floatArrayOf(
                            parts[1].toFloatOrNull() ?: 0f,
                            parts[2].toFloatOrNull() ?: 0f,
                            parts[3].toFloatOrNull() ?: 0f
                        )
                    }
                }
                line.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 4) {
                        domainMax = floatArrayOf(
                            parts[1].toFloatOrNull() ?: 1f,
                            parts[2].toFloatOrNull() ?: 1f,
                            parts[3].toFloatOrNull() ?: 1f
                        )
                    }
                }
                line[0].isDigit() || line[0] == '-' || line[0] == '.' -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 3) {
                        val r = parts[0].toFloatOrNull()
                        val g = parts[1].toFloatOrNull()
                        val b = parts[2].toFloatOrNull()
                        if (r != null && g != null && b != null) {
                            val spanR = (domainMax[0] - domainMin[0]).takeIf { it > 1e-4f } ?: 1f
                            val spanG = (domainMax[1] - domainMin[1]).takeIf { it > 1e-4f } ?: 1f
                            val spanB = (domainMax[2] - domainMin[2]).takeIf { it > 1e-4f } ?: 1f
                            values.add(((r - domainMin[0]) / spanR).coerceIn(0f, 1f))
                            values.add(((g - domainMin[1]) / spanG).coerceIn(0f, 1f))
                            values.add(((b - domainMin[2]) / spanB).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }

        if (lutSize < 2 || lutSize > 128) return null
        val expectedFloats = lutSize * lutSize * lutSize * 3
        if (values.size < expectedFloats) return null

        val fullLut = CubeLut3D(
            id = id,
            title = title,
            size = lutSize,
            data = FloatArray(expectedFloats) { i -> values[i] },
            isCustom = isCustom
        )
        // Downsample 65^3 LUTs cleanly to 33^3 so 2D packed texture fits safely under GL_MAX_TEXTURE_SIZE (1089x33)!
        return if (lutSize > 33) resampleLut(fullLut, targetSize = 33) else fullLut
    }

    private fun resampleLut(src: CubeLut3D, targetSize: Int): CubeLut3D {
        val out = FloatArray(targetSize * targetSize * targetSize * 3)
        val tmp = FloatArray(3)
        val denom = (targetSize - 1).toFloat()
        var idx = 0
        for (b in 0 until targetSize) {
            val bf = b / denom
            for (g in 0 until targetSize) {
                val gf = g / denom
                for (r in 0 until targetSize) {
                    val rf = r / denom
                    src.lookupRgb(rf, gf, bf, tmp)
                    out[idx++] = tmp[0]
                    out[idx++] = tmp[1]
                    out[idx++] = tmp[2]
                }
            }
        }
        return CubeLut3D(id = src.id, title = src.title, size = targetSize, data = out, isCustom = src.isCustom)
    }

    private fun getOrBuildBuiltin(id: String): CubeLut3D {
        lutCache[id]?.let { return it }
        val built = when (id) {
            LUT_KODAK_2383 -> generateAnalyticLut(id, "Kodak 2383", 17) { r, g, b ->
                // Classic Hollywood 2383 print stock: deep clean cyan-teal shadows, rich golden highlights
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val sR = filmS(r, 1.12f)
                val sG = filmS(g, 1.10f)
                val sB = filmS(b, 1.08f)
                val sh = (1f - luma).pow(1.6f)
                val hi = luma.pow(1.5f)
                val oR = (sR - 0.04f * sh + 0.06f * hi).coerceIn(0f, 1f)
                val oG = (sG + 0.01f * sh + 0.015f * hi).coerceIn(0f, 1f)
                val oB = (sB + 0.055f * sh - 0.06f * hi).coerceIn(0f, 1f)
                Triple(oR, oG, oB)
            }
            LUT_FUJI_ETERNA -> generateAnalyticLut(id, "Fuji Eterna", 17) { r, g, b ->
                // Soft lifted cinema shadows, creamy highlights, refined muted emerald greens
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val oR = (0.03f + r * 0.92f + 0.02f * luma).coerceIn(0f, 1f)
                val oG = (0.035f + g * 0.93f + 0.015f * (1f - luma)).coerceIn(0f, 1f)
                val oB = (0.04f + b * 0.90f - 0.01f * luma).coerceIn(0f, 1f)
                val mL = 0.299f * oR + 0.587f * oG + 0.114f * oB
                val sat = 0.88f
                Triple(
                    (mL + (oR - mL) * sat).coerceIn(0f, 1f),
                    (mL + (oG - mL) * sat).coerceIn(0f, 1f),
                    (mL + (oB - mL) * sat).coerceIn(0f, 1f)
                )
            }
            LUT_BLOCKBUSTER -> generateAnalyticLut(id, "Teal & Gold", 17) { r, g, b ->
                // Vibrant cinema teal shadows + warm amber skin/highlights
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val sh = (1f - luma)
                val hi = luma
                val sR = filmS(r, 1.14f)
                val sG = filmS(g, 1.10f)
                val sB = filmS(b, 1.12f)
                Triple(
                    (sR - 0.08f * sh + 0.09f * hi).coerceIn(0f, 1f),
                    (sG + 0.02f * sh + 0.02f * hi).coerceIn(0f, 1f),
                    (sB + 0.10f * sh - 0.09f * hi).coerceIn(0f, 1f)
                )
            }
            else -> generateAnalyticLut(LUT_NORDIC_MOOD, "Nordic Mood", 17) { r, g, b ->
                // Cool Scandinavian editorial matte blues & silver shadows
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val sR = filmS(r, 1.08f) * 0.95f
                val sG = filmS(g, 1.08f) * 0.98f
                val sB = (filmS(b, 1.06f) * 1.04f + 0.03f * (1f - luma)).coerceIn(0f, 1f)
                val mL = 0.299f * sR + 0.587f * sG + 0.114f * sB
                val sat = 0.78f
                Triple(
                    (0.025f + (mL + (sR - mL) * sat) * 0.95f).coerceIn(0f, 1f),
                    (0.028f + (mL + (sG - mL) * sat) * 0.95f).coerceIn(0f, 1f),
                    (0.038f + (mL + (sB - mL) * sat) * 0.95f).coerceIn(0f, 1f)
                )
            }
        }
        lutCache[built.id] = built
        return built
    }

    private fun filmS(v: Float, strength: Float): Float {
        val lin = ((v - 0.5f) * strength + 0.5f).coerceIn(0f, 1f)
        val sc = v * v * (3f - 2f * v)
        return (lin * 0.65f + sc * 0.35f).coerceIn(0f, 1f)
    }

    private fun generateAnalyticLut(
        id: String,
        title: String,
        size: Int,
        transform: (Float, Float, Float) -> Triple<Float, Float, Float>
    ): CubeLut3D {
        val data = FloatArray(size * size * size * 3)
        val denom = (size - 1).toFloat()
        var idx = 0
        for (b in 0 until size) {
            val bf = b / denom
            for (g in 0 until size) {
                val gf = g / denom
                for (r in 0 until size) {
                    val rf = r / denom
                    val (or, og, ob) = transform(rf, gf, bf)
                    data[idx++] = max(0f, min(1f, or))
                    data[idx++] = max(0f, min(1f, og))
                    data[idx++] = max(0f, min(1f, ob))
                }
            }
        }
        return CubeLut3D(id = id, title = title, size = size, data = data, isCustom = false)
    }
}
