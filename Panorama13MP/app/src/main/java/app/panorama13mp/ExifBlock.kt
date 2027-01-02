package app.panorama13mp

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Panoramaya eklenecek hazır EXIF (APP1) parçası. ExifInterface 8x8'lik bir dosyada çalıştırılır ve
 * oluşan parça alınır; böylece onlarca MB'lık panoramanın yeniden yazılması gerekmez.
 */
object ExifBlock {
    private val COPIED = arrayOf(
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
    )

    /** 0xFFE1 ile başlayan tam parça; oluşturulamazsa null (EXIF'siz kaydedilir). */
    fun build(context: Context, width: Int, height: Int, source: File): ByteArray? = runCatching {
        val tmp = File.createTempFile("exif", ".jpg", context.cacheDir)
        try {
            val dot = createBitmap(8, 8)
            tmp.outputStream().use { dot.compress(Bitmap.CompressFormat.JPEG, 50, it) }
            val from = ExifInterface(source)
            ExifInterface(tmp).apply {
                copy(from, this)
                setAttribute(ExifInterface.TAG_SOFTWARE, "Panorama 13MP")
                setAttribute(ExifInterface.TAG_ORIENTATION, "1")
                setAttribute(ExifInterface.TAG_IMAGE_WIDTH, "$width")
                setAttribute(ExifInterface.TAG_IMAGE_LENGTH, "$height")
                setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, "$width")
                setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, "$height")
                saveAttributes()
            }
            extract(tmp.readBytes())
        } finally {
            tmp.delete()
        }
    }.getOrNull()

    /** Tarih ve kamera bilgisini aktarır. Yön ve boyut aktarılmaz: hedefin piksellerine uymayabilir. */
    fun copy(from: ExifInterface, to: ExifInterface) {
        for (tag in COPIED) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
    }

    /** Fotoğrafın çekildiği an (ms); bilgi yoksa null. */
    fun takenAt(exif: ExifInterface): Long? = parseTime(
        exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
        exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL),
        exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
    )

    /** "2026:12:31 14:05:09", "123", "+03:00"; saat dilimi yoksa telefonunki geçerlidir. */
    fun parseTime(dateTime: String?, subSec: String?, offset: String?): Long? = runCatching {
        val local = LocalDateTime.parse(checkNotNull(dateTime).trim(), TIME_FORMAT)
        val zone = offset?.let { runCatching { ZoneOffset.of(it.trim()) }.getOrNull() } ?: ZoneId.systemDefault()
        val ms = subSec.orEmpty().trim().takeWhile { it in '0'..'9' }.padEnd(3, '0').take(3).toInt()
        local.atZone(zone).toInstant().toEpochMilli() + ms
    }.getOrNull()

    private val TIME_FORMAT = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)

    /** JPEG içinden "Exif" imzalı APP1 parçasını (işaretçi + uzunluk dahil) çıkarır. */
    fun extract(jpeg: ByteArray): ByteArray? {
        fun u8(i: Int) = jpeg[i].toInt() and 0xFF
        var p = 2
        while (p + 10 <= jpeg.size && u8(p) == 0xFF) {
            val marker = u8(p + 1)
            val length = u8(p + 2) * 256 + u8(p + 3)
            if (marker == 0xE1 && String(jpeg, p + 4, 4, Charsets.US_ASCII) == "Exif") {
                return jpeg.copyOfRange(p, p + 2 + length)
            }
            if (marker == 0xDA) return null
            p += 2 + length
        }
        return null
    }
}
