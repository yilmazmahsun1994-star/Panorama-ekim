package app.panorama13mp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Telefonun kendi kamerasıyla çekilmiş fotoğrafları (HEIC dahil) tam boyda oturuma alır. */
object PhotoImport {
    private class Item(val uri: Uri, val time: Long, val focal: Float)

    suspend fun run(context: Context, uris: List<Uri>, onProgress: (done: Int, total: Int) -> Unit): CaptureSession =
        coroutineScope {
            val io = Dispatchers.IO
            val items = uris.map { uri -> async(io) { describe(context, uri) } }.awaitAll()
                .sortedBy { it.time } // çekim sırası; seçim sırası önemli değil
            val session = CaptureSession.create(context)
            val done = AtomicInteger()
            try {
                val limited = io.limitedParallelism(4)
                val files = items.mapIndexed { i, item ->
                    async(limited) {
                        val file = File(session.dir, "foto_%02d.jpg".format(i + 1))
                        convert(context, item.uri, file)
                        onProgress(done.incrementAndGet(), items.size)
                        file
                    }
                }.awaitAll()
                files.forEachIndexed { i, file ->
                    val size = CaptureSession.uprightSize(file)
                    session.add(CaptureSession.Frame(file, null, items[i].focal, size.width, size.height))
                }
                session
            } catch (t: Throwable) {
                session.delete()
                throw t
            }
        }

    private fun describe(context: Context, uri: Uri): Item {
        val exif = runCatching { context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) } }.getOrNull()
        val mm35 = exif?.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0) ?: 0
        // 35 mm eşdeğeri köşegene (43,27 mm) göredir; 4:3 karede uzun kenar köşegenin 0,8'idir
        val focal = if (mm35 in 10..200) mm35 / (43.27f * 0.8f) else 0f
        return Item(uri, exif?.let(ExifBlock::takenAt) ?: Long.MAX_VALUE, focal)
    }

    private fun convert(context: Context, uri: Uri, out: File) {
        if (context.contentResolver.getType(uri) == "image/jpeg") { // zaten JPEG: baytı baytına kopyala
            checkNotNull(context.contentResolver.openInputStream(uri)).use { i -> out.outputStream().use { i.copyTo(it) } }
            return
        }
        // HEIC/diğer: tam boyda çöz (küçültme yok), sRGB'ye çevir
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
        try {
            out.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, it)) }
        } finally {
            bitmap.recycle()
        }
    }
}
