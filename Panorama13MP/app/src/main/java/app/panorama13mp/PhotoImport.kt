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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Telefonun kendi kamerasıyla çekilmiş fotoğrafları (HEIC dahil) tam boyda oturuma alır. */
object PhotoImport {
    private class Item(val uri: Uri, val exif: ExifInterface?, val time: Long, val focal: Float)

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
                        convert(context, item, file)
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
        return Item(uri, exif, exif?.let(ExifBlock::takenAt) ?: Long.MAX_VALUE, focal)
    }

    private suspend fun convert(context: Context, item: Item, out: File) {
        val uri = item.uri
        if (context.contentResolver.getType(uri) == "image/jpeg") { // zaten JPEG: baytı baytına kopyala
            checkNotNull(context.contentResolver.openInputStream(uri)).use { i -> out.outputStream().use { i.copyTo(it) } }
            return
        }
        // HEIC ve diğerleri
        val bitmap = decode(context, uri)
        try {
            out.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, it)) }
        } finally {
            bitmap.recycle()
        }
        // Panoramanın tarihi ve kamera bilgisi ilk kareden okunur; Bitmap.compress EXIF yazmaz
        item.exif?.let { from ->
            runCatching {
                ExifInterface(out).run {
                    ExifBlock.copy(from, this)
                    saveAttributes()
                }
            }
        }
    }

    /**
     * Sistemin HEIC çözücüsü video donanımını kullanır ve o an meşgulse kısa bir zaman aşımıyla hata verir.
     * Bu geçicidir: takılan kareler sıraya girip tek başına yeniden denenir.
     */
    private suspend fun decode(context: Context, uri: Uri): Bitmap = try {
        decodeOnce(context, uri)
    } catch (_: IOException) {
        retryAlone.withLock {
            try {
                decodeOnce(context, uri)
            } catch (_: IOException) {
                decodeOnce(context, uri)
            }
        }
    }

    /** Tam boyda (küçültme yok), sRGB renk uzayında. */
    private fun decodeOnce(context: Context, uri: Uri): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }

    private val retryAlone = Mutex()
}
