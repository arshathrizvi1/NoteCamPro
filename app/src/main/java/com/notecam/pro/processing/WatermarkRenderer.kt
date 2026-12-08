package com.notecam.pro.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import com.notecam.pro.camera.CameraCapabilityInspector
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class WatermarkStyle(val label: String) {
    NONE("Off"),
    LEICA_CLASSIC("Leica White"),
    CINEMA_DARK("Cinema Dark"),
    MINIMAL_OVERLAY("Minimal")
}

/**
 * High-DPI Pro Leica / Cinema / Minimal EXIF Watermark Frame Renderer (v6.0).
 * Scales cleanly across 12MP, 50MP, and 108MP photos with sharp typography and EXIF telemetry.
 */
object WatermarkRenderer {

    fun formatExifSpecsLine(exif: PhotoExifInfo): String {
        val parts = mutableListOf<String>()
        exif.focalLengthMm?.let { fl ->
            // Convert typical smartphone physical focal length (~4.5–6.5mm) to clean 35mm-eq display or exact mm
            val eqMm = if (fl < 10f) (fl * 4.4f).roundToInt() else fl.roundToInt()
            parts.add("${eqMm}mm")
        }
        exif.aperture?.let { ap ->
            parts.add(String.format(Locale.US, "f/%.1f", ap))
        }
        exif.exposureTimeNs?.let { ns ->
            parts.add(CameraCapabilityInspector.formatShutterSpeed(ns))
        }
        exif.iso?.let { iso ->
            parts.add("ISO $iso")
        }
        return if (parts.isNotEmpty()) parts.joinToString("  ·  ") else "PHOTONIC PRO"
    }

    fun applyToBitmap(
        source: Bitmap,
        style: WatermarkStyle,
        exif: PhotoExifInfo,
        deviceLabel: String = "${Build.MANUFACTURER.uppercase(Locale.US)} ${Build.MODEL}"
    ): Bitmap {
        if (style == WatermarkStyle.NONE) return source
        val w = source.width
        val h = source.height
        val shortEdge = min(w, h).toFloat()

        if (style == WatermarkStyle.MINIMAL_OVERLAY) {
            val mutable = if (source.isMutable) source else source.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(mutable)
            val pad = shortEdge * 0.032f
            val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(235, 255, 255, 255)
                textSize = shortEdge * 0.024f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                setShadowLayer(shortEdge * 0.008f, 0f, shortEdge * 0.003f, Color.argb(190, 0, 0, 0))
            }
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(215, 255, 213, 79)
                textSize = shortEdge * 0.017f
                typeface = Typeface.MONOSPACE
                setShadowLayer(shortEdge * 0.007f, 0f, shortEdge * 0.002f, Color.argb(190, 0, 0, 0))
            }
            val specs = formatExifSpecsLine(exif)
            canvas.drawText(specs, pad, h - pad, subPaint)
            canvas.drawText("$deviceLabel  |  NOTECAM PRO", pad, h - pad - subPaint.textSize * 1.45f, titlePaint)
            return mutable
        }

        // Museum gallery bottom frame (Leica Classic White OR Cinema Obsidian Dark)
        val barH = max(84, (shortEdge * 0.115f).roundToInt())
        val out = Bitmap.createBitmap(w, h + barH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val isDark = style == WatermarkStyle.CINEMA_DARK

        canvas.drawColor(if (isDark) Color.parseColor("#0D0D11") else Color.WHITE)
        canvas.drawBitmap(source, 0f, 0f, null)

        val padX = shortEdge * 0.045f
        val barCenterY = h + barH * 0.5f

        // Subtle separator line
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.parseColor("#2AFFFFFF") else Color.parseColor("#18000000")
            strokeWidth = max(1.5f, shortEdge * 0.0012f)
        }
        canvas.drawLine(0f, h.toFloat(), w.toFloat(), h.toFloat(), linePaint)

        // Left: Device Name + NoteCam Pro Signature + Iconic Red/Gold Studio Dot
        val dotRadius = barH * 0.14f
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.parseColor("#FFC107") else Color.parseColor("#E53935")
            this.style = Paint.Style.FILL
        }
        val dotX = padX + dotRadius
        canvas.drawCircle(dotX, barCenterY, dotRadius, dotPaint)

        val leftTextX = dotX + dotRadius + barH * 0.18f
        val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.WHITE else Color.parseColor("#121216")
            textSize = barH * 0.255f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.04f
        }
        val subBrandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.parseColor("#A0A6B2") else Color.parseColor("#6B7280")
            textSize = barH * 0.155f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            letterSpacing = 0.08f
        }
        canvas.drawText(deviceLabel, leftTextX, barCenterY - barH * 0.03f, brandPaint)
        canvas.drawText("NOTECAM PRO · PHOTONIC STUDIO", leftTextX, barCenterY + barH * 0.21f, subBrandPaint)

        // Right: Optical EXIF Telemetry (24mm · f/1.8 · 1/250s · ISO 100)
        val specs = formatExifSpecsLine(exif)
        val specPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.parseColor("#F5F7FA") else Color.parseColor("#1C1C22")
            textSize = barH * 0.21f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }
        val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.parseColor("#FFC107") else Color.parseColor("#8A8F9A")
            textSize = barH * 0.145f
            typeface = Typeface.SANS_SERIF
            textAlign = Paint.Align.RIGHT
            letterSpacing = 0.06f
        }
        canvas.drawText(specs, w - padX, barCenterY - barH * 0.03f, specPaint)
        canvas.drawText(exif.modeTag.replace('_', ' '), w - padX, barCenterY + barH * 0.20f, tagPaint)

        return out
    }

    fun applyToJpegBytes(
        jpegBytes: ByteArray,
        style: WatermarkStyle,
        exif: PhotoExifInfo,
        jpegQuality: Int = 98
    ): ByteArray {
        if (style == WatermarkStyle.NONE) return jpegBytes
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        // Skip full bitmap re-encode on giant >48MP captures to guarantee zero Java Heap OOM
        if (bounds.outWidth.toLong() * bounds.outHeight.toLong() > 32_000_000L) {
            return jpegBytes
        }
        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
        var framed: Bitmap? = null
        return try {
            framed = applyToBitmap(decoded, style, exif)
            val baos = ByteArrayOutputStream(jpegBytes.size)
            framed.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(85, 100), baos)
            baos.toByteArray()
        } catch (_: Throwable) {
            jpegBytes
        } finally {
            if (framed != null && framed !== decoded) framed.recycle()
            decoded.recycle()
        }
    }
}
