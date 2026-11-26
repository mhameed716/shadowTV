package com.shadowtv.app.streaming

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaGalleryHelper {

    private fun timestamp(): String {
        return SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    }

    fun saveMp4ToGallery(context: Context, sourceMp4: File): String? {
        if (!sourceMp4.exists() || sourceMp4.length() <= 0L) return null
        val fileName = "shadowTV_VID_${timestamp()}.mp4"

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_MOVIES}/shadowTV"
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return fileName
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceMp4).use { input ->
                        input.copyTo(out)
                    }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                fileName
            } else {
                val dir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_MOVIES),
                    "shadowTV"
                )
                if (!dir.exists()) dir.mkdirs()
                val dest = File(dir, fileName)
                sourceMp4.copyTo(dest, overwrite = true)
                fileName
            }
        } catch (_: Exception) {
            null
        }
    }

    fun saveBase64PngToGallery(context: Context, dataUrlOrBase64: String): String? {
        return try {
            val cleanBase64 = dataUrlOrBase64.substringAfter("base64,", dataUrlOrBase64).trim()
            val bytes = Base64.decode(cleanBase64, Base64.DEFAULT)
            if (bytes.isEmpty()) return null

            val fileName = "shadowTV_IMG_${timestamp()}.png"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_PICTURES}/shadowTV"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                fileName
            } else {
                val dir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_PICTURES),
                    "shadowTV"
                )
                if (!dir.exists()) dir.mkdirs()
                val dest = File(dir, fileName)
                FileOutputStream(dest).use { out ->
                    out.write(bytes)
                    out.flush()
                }
                fileName
            }
        } catch (_: Exception) {
            null
        }
    }
}
