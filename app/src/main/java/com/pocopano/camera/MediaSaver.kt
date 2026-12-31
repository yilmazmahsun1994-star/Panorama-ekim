package com.pocopano.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.heifwriter.HeifWriter
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaSaver {
    private const val TAG = "MediaSaver"

    // Donanım HEIC kodlayıcılar genellikle en fazla 8192 veya 16384 px kenar destekler.
    // Daha geniş panoramalarda otomatik olarak yüksek kaliteli JPEG (98%) kullanılır.
    private const val MAX_HEIC_DIMENSION = 16384
    private const val HEIC_TIMEOUT_MS = 60_000L

    /** Kaydedilen dosyanın adresini ve biçimini döndürür; kaydedilemezse [IOException] fırlatır. */
    fun savePanorama(context: Context, bitmap: Bitmap, preferHeic: Boolean): Pair<Uri, String> {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName = "PANO_${timestamp}_${bitmap.width}x${bitmap.height}"

        if (preferHeic && bitmap.width <= MAX_HEIC_DIMENSION && bitmap.height <= MAX_HEIC_DIMENSION) {
            val tempFile = File(context.cacheDir, "$baseName.heic")
            try {
                encodeHeic(bitmap, tempFile)
                val uri = insertImage(context, "$baseName.heic", "image/heic") { out ->
                    tempFile.inputStream().use { it.copyTo(out) }
                }
                return Pair(uri, "HEIC")
            } catch (e: Exception) {
                Log.w(TAG, "HEIC kaydı başarısız, JPEG'e geçiliyor", e)
            } finally {
                tempFile.delete()
            }
        }

        val uri = insertImage(context, "$baseName.jpg", "image/jpeg") { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out)) {
                throw IOException("JPEG kodlanamadı")
            }
        }
        return Pair(uri, "JPEG (98%)")
    }

    private fun encodeHeic(bitmap: Bitmap, file: File) {
        val writer = HeifWriter.Builder(
            file.absolutePath, bitmap.width, bitmap.height, HeifWriter.INPUT_MODE_BITMAP
        )
            .setQuality(96)
            .setMaxImages(1)
            .build()
        writer.use {
            it.start()
            it.addBitmap(bitmap)
            it.stop(HEIC_TIMEOUT_MS)
        }
        if (file.length() == 0L) throw IOException("HEIC dosyası boş")
    }

    private fun insertImage(
        context: Context, name: String, mimeType: String, write: (OutputStream) -> Unit
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Panorama14")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Galeri kaydı oluşturulamadı")
        try {
            val stream = resolver.openOutputStream(uri) ?: throw IOException("Dosya açılamadı")
            stream.use(write)
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            // Yarım kalan kayıt galeride gizli çöp olarak kalmasın.
            resolver.delete(uri, null, null)
            throw e
        }
    }
}
