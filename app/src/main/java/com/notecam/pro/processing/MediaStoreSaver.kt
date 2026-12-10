package com.notecam.pro.processing

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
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
 * Receives already-upright JPEGs from AiPhotoEngine and stamps EXIF ORIENTATION_NORMAL (1)
 * so Xiaomi Gallery, Google Photos, and social apps NEVER double-rotate photos.
 */
object MediaStoreSaver {

    private val timestampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.US)

    private fun nowStamp(): String = LocalDateTime.now().format(timestampFormat)

    fun saveUprightJpeg(
        context: Context,
        uprightJpegBytes: ByteArray,
        suffix: String,
        exifInfo: PhotoExifInfo
    ): Uri? {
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
                    os.write(uprightJpegBytes)
                }
                writeExifMetadata(context, uri, exifInfo)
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
            FileOutputStream(file).use { it.write(uprightJpegBytes) }
            writeExifToFile(file, exifInfo)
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

    fun finalizeVideoTarget(context: Context, target: PendingVideoTarget, succeeded: Boolean): Long? {
        try {
            target.pfd?.close()
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            if (succeeded) {
                val verifiedDurationMs = probeVideoDurationMs(context, target.uri)
                val done = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                    if (verifiedDurationMs != null && verifiedDurationMs > 0L) {
                        put(MediaStore.Video.Media.DURATION, verifiedDurationMs)
                    }
                }
                try {
                    resolver.update(target.uri, done, null, null)
                } catch (_: Exception) {
                }
                return verifiedDurationMs
            } else {
                try {
                    resolver.delete(target.uri, null, null)
                } catch (_: Exception) {
                }
                return null
            }
        } else if (!succeeded) {
            target.legacyFile?.delete()
            return null
        } else {
            return probeVideoDurationMs(context, target.uri)
        }
    }

    private fun probeVideoDurationMs(context: Context, uri: Uri): Long? {
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            val durStr = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            durStr?.toLongOrNull()?.takeIf { it in 1L..86_400_000L }
        } catch (_: Exception) {
            null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    private fun writeExifMetadata(context: Context, uri: Uri, info: PhotoExifInfo) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                applyExifTags(exif, info)
                exif.saveAttributes()
            }
        } catch (_: Exception) {
        }
    }

    private fun writeExifToFile(file: File, info: PhotoExifInfo) {
        try {
            val exif = ExifInterface(file.absolutePath)
            applyExifTags(exif, info)
            exif.saveAttributes()
        } catch (_: Exception) {
        }
    }

    private fun applyExifTags(exif: ExifInterface, info: PhotoExifInfo) {
        exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "NoteCam Pro (${info.modeTag})")
        // Pixels are physically baked upright — always stamp ORIENTATION_NORMAL (1)
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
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
