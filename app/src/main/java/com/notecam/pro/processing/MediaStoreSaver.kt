package com.notecam.pro.processing

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class PhotoExifInfo(
    val orientationDegrees: Int = 0,
    val iso: Int? = null,
    val exposureTimeNs: Long? = null,
    val aperture: Float? = null,
    val focalLengthMm: Float? = null,
    val modeTag: String = "PHOTO"
)

data class PendingVideoTarget(
    val uri: Uri,
    val pfd: ParcelFileDescriptor?,
    val legacyFile: File?
)

/**
 * Modern Scoped-Storage MediaStore saver for Android 10–16 (with API 26–28 fallback).
 * Writes crisp high-quality JPEGs and RAW DNGs into DCIM/NoteCamPro, and MP4s into Movies/NoteCamPro.
 */
object MediaStoreSaver {

    private val timestampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.US)

    private fun nowStamp(): String = LocalDateTime.now().format(timestampFormat)

    fun saveJpeg(
        context: Context,
        rawJpegBytes: ByteArray,
        suffix: String,
        jpegQuality: Int,
        mirrorHorizontally: Boolean,
        cropSquare: Boolean,
        exifInfo: PhotoExifInfo
    ): Uri? {
        val processedBytes = if (mirrorHorizontally || cropSquare) {
            transformJpeg(rawJpegBytes, mirrorHorizontally, cropSquare, jpegQuality, exifInfo.orientationDegrees)
        } else {
            rawJpegBytes
        }

        val name = "NoteCam_${nowStamp()}$suffix.jpg"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/NoteCamPro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { os ->
                    os.write(processedBytes)
                }
                writeExifMetadata(context, uri, exifInfo, transformedAlready = (mirrorHorizontally || cropSquare))
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                uri
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                null
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "NoteCamPro")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, name)
            FileOutputStream(file).use { it.write(processedBytes) }
            writeExifToFile(file, exifInfo, transformedAlready = (mirrorHorizontally || cropSquare))
            Uri.fromFile(file)
        }
    }

    fun saveRawDng(
        context: Context,
        writeAction: (java.io.OutputStream) -> Unit
    ): Uri? {
        val name = "NoteCam_RAW_${nowStamp()}.dng"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/NoteCamPro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { os -> writeAction(os) }
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                uri
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                null
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "NoteCamPro")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, name)
            FileOutputStream(file).use { os -> writeAction(os) }
            Uri.fromFile(file)
        }
    }

    fun createVideoTarget(context: Context): PendingVideoTarget? {
        val name = "NoteCam_VID_${nowStamp()}.mp4"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/NoteCamPro")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val pfd = resolver.openFileDescriptor(uri, "rw")
            if (pfd == null) {
                resolver.delete(uri, null, null)
                return null
            }
            PendingVideoTarget(uri = uri, pfd = pfd, legacyFile = null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "NoteCamPro")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, name)
            PendingVideoTarget(uri = Uri.fromFile(file), pfd = null, legacyFile = file)
        }
    }

    fun finalizeVideoTarget(context: Context, target: PendingVideoTarget, succeeded: Boolean) {
        try {
            target.pfd?.close()
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            if (succeeded) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                try {
                    resolver.update(target.uri, done, null, null)
                } catch (_: Exception) {
                }
            } else {
                try {
                    resolver.delete(target.uri, null, null)
                } catch (_: Exception) {
                }
            }
        } else if (!succeeded) {
            target.legacyFile?.delete()
        }
    }

    private fun transformJpeg(
        jpegBytes: ByteArray,
        mirrorHorizontally: Boolean,
        cropSquare: Boolean,
        jpegQuality: Int,
        fallbackOrientationDegrees: Int
    ): ByteArray {
        val sourceExif = try {
            ExifInterface(ByteArrayInputStream(jpegBytes))
        } catch (_: Exception) {
            null
        }
        val orientation = sourceExif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_UNDEFINED
        ) ?: ExifInterface.ORIENTATION_UNDEFINED

        val original = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_UNDEFINED -> {
                val deg = ((fallbackOrientationDegrees % 360) + 360) % 360
                if (deg != 0) matrix.postRotate(deg.toFloat())
            }
        }
        if (mirrorHorizontally) {
            matrix.postScale(-1f, 1f)
        }

        val oriented = Bitmap.createBitmap(original, 0, 0, original.width, original.height, matrix, true)
        if (oriented !== original) original.recycle()

        val finalBmp = if (cropSquare && oriented.width != oriented.height) {
            val side = minOf(oriented.width, oriented.height)
            val left = (oriented.width - side) / 2
            val top = (oriented.height - side) / 2
            val cropped = Bitmap.createBitmap(oriented, left, top, side, side)
            if (cropped !== oriented) oriented.recycle()
            cropped
        } else {
            oriented
        }

        return try {
            val baos = ByteArrayOutputStream(jpegBytes.size)
            finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(85, 100), baos)
            baos.toByteArray()
        } finally {
            finalBmp.recycle()
        }
    }

    private fun writeExifMetadata(
        context: Context,
        uri: Uri,
        info: PhotoExifInfo,
        transformedAlready: Boolean
    ) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                applyExifTags(exif, info, transformedAlready)
                exif.saveAttributes()
            }
        } catch (_: Exception) {
        }
    }

    private fun writeExifToFile(file: File, info: PhotoExifInfo, transformedAlready: Boolean) {
        try {
            val exif = ExifInterface(file.absolutePath)
            applyExifTags(exif, info, transformedAlready)
            exif.saveAttributes()
        } catch (_: Exception) {
        }
    }

    private fun applyExifTags(exif: ExifInterface, info: PhotoExifInfo, transformedAlready: Boolean) {
        exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "NoteCam Pro (${info.modeTag})")
        if (transformedAlready) {
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        } else if (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
            == ExifInterface.ORIENTATION_UNDEFINED
        ) {
            val orientTag = when ((info.orientationDegrees % 360 + 360) % 360) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientTag.toString())
        }
        info.iso?.let { exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
        info.exposureTimeNs?.let { ns ->
            exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (ns / 1_000_000_000.0).toString())
        }
        info.aperture?.let { exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
        info.focalLengthMm?.let { fl ->
            val num = (fl * 100).toInt()
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "$num/100")
        }
    }
}
