package com.pocopano.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Gerçek EGL, JPEG/EXIF ve MediaStore gerektiren parçalar; cihazda ya da emülatörde çalışır. */
@RunWith(AndroidJUnit4::class)
class StitchDeviceTest {

    private val w = 480
    private val h = 640
    private val focal = 1.0f

    /** Periyodik olmayan pürüzsüz desen; üstü ile altı farklı olduğundan ters dönme yakalanır. */
    private fun scene(u: Float, v: Float): Int {
        val r = 128 + 50 * sin(u / 17 + 2 * sin(v / 41)) + 40 * sin(v / 23 + u * u / 60000)
        val g = 128 + 60 * cos(u / 29 - v / 13) + 30 * sin((u + 2 * v) / 71)
        val b = 40 + 170 * v / h
        fun c(x: Float) = x.roundToInt().coerceIn(1, 255)
        return (0xFF shl 24) or (c(r) shl 16) or (c(g) shl 8) or c(b)
    }

    private fun photograph(offset: Int): Bitmap {
        val f = focal * w
        val px = IntArray(w * h) { i ->
            val theta = atan((i % w + 0.5f - w / 2f) / f)
            scene(theta * f + w / 2f + offset, (i / w + 0.5f - h / 2f) * cos(theta) + h / 2f)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Pikselleri yan yatık saklar ve yönü yalnızca EXIF etiketine yazar (birçok telefonun yaptığı gibi). */
    private fun jpegWithExifRotation(upright: Bitmap): ByteArray {
        val stored = Bitmap.createBitmap(upright, 0, 0, w, h, Matrix().apply { postRotate(-90f) }, false)
        val out = ByteArrayOutputStream()
        stored.compress(Bitmap.CompressFormat.JPEG, 98, out)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("frame", ".jpg", context.cacheDir)
        try {
            file.writeBytes(out.toByteArray())
            ExifInterface(file).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            return file.readBytes()
        } finally {
            file.delete()
        }
    }

    private fun meanError(a: IntArray, b: IntArray): Double {
        var sum = 0L
        var n = 0
        for (i in a.indices) {
            if (a[i] ushr 24 < 255 || b[i] ushr 24 < 255) continue
            for (s in intArrayOf(16, 8, 0)) sum += abs((a[i] ushr s and 0xFF) - (b[i] ushr s and 0xFF))
            n += 3
        }
        assertTrue("Karşılaştırılacak piksel yok", n > a.size)
        return sum.toDouble() / n
    }

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    @Test
    fun gpuWarpMatchesCpuReference() {
        val source = photograph(0)
        val expected = IntArray(w * h)
        CpuWarp.warpRows(pixels(source), CylinderGeometry(w, h, focal * w), 0, h, expected)
        val gpu = GpuWarpPipeline()
        try {
            val error = meanError(pixels(gpu.warpCylindrical(source, focal)), expected)
            assertTrue("GPU/CPU farkı $error", error < 1.5)
        } finally {
            gpu.release()
        }
    }

    @Test
    fun consecutiveLeftwardPanoramasMatchScene() = runBlocking {
        val offsets = listOf(500, 250, 0) // sola dönüş: ilk çekilen kare en sağdaki
        val frames = offsets.map {
            CapturedFrame(jpegWithExifRotation(photograph(it)), Math.toDegrees(it / (focal * w).toDouble()).toFloat())
        }
        val engine = PanoramaEngine()
        repeat(2) { run ->
            val pano = engine.stitch(frames, focal) { _, _ -> }
            assertTrue("$run: ${pano.width}x${pano.height}", pano.width in 900..980 && pano.height in 520..640)
            val left = (w + 500 - pano.width) / 2
            val top = (h - pano.height) / 2
            val expected = IntArray(pano.width * pano.height) { i ->
                scene(left + i % pano.width + 0.5f, top + i / pano.width + 0.5f)
            }
            val error = meanError(pixels(pano), expected)
            assertTrue("$run. panorama hatası $error", error < 2.5)
        }
    }

    @Test
    fun savesToGallery() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = photograph(0)
        // HEVC kodlayıcısı olmayan cihazda HEIC isteği JPEG'e düşmelidir.
        for (heic in listOf(false, true)) {
            val (uri, format) = MediaSaver.savePanorama(context, bitmap, heic)
            try {
                context.contentResolver.query(
                    uri, arrayOf(MediaStore.Images.Media.SIZE, MediaStore.Images.Media.IS_PENDING), null, null, null
                )!!.use {
                    assertTrue(it.moveToFirst())
                    assertTrue("$format boyutu", it.getLong(0) > 1000)
                    assertEquals(0, it.getInt(1))
                }
            } finally {
                context.contentResolver.delete(uri, null, null)
            }
        }
    }
}
