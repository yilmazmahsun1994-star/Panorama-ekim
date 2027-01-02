package com.pocopano.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

/** Bellekte tutulan sıkıştırılmış kare. [yawDeg] pozlama anındaki yön; sensör yoksa null. */
class CapturedFrame(val encodedBytes: ByteArray, val yawDeg: Float?)

/**
 * Poco X7 Pro (Dimensity 8400, 12 GB RAM, Mali-G720 MC7) için optimize edilmiş
 * yüksek çözünürlüklü panorama motoru:
 *  - RAM: Kareler disk yerine doğrudan bellekte tutulur ve işlenir.
 *  - CPU: Hizalama ve harmanlama tüm çekirdeklere bölünür.
 *  - GPU: OpenGL ES 3 silindirik projeksiyon (GpuWarpPipeline), hata olursa CPU yedeği.
 */
class PanoramaEngine {

    private companion object {
        const val TAG = "PanoramaEngine"
        const val BAND_ROWS = 16
        const val WARP_ROWS = 64
    }

    /**
     * @param focalNormalized odak uzaklığı / dik karenin genişliği
     */
    suspend fun stitch(
        capturedFrames: List<CapturedFrame>,
        focalNormalized: Float,
        onProgress: (percent: Int, message: String) -> Unit
    ): Bitmap = withContext(Dispatchers.Default) {
        require(capturedFrames.size >= 2) { "En az 2 kare gereklidir." }

        // Yaw sağa doğru arttığı için sıralama, çekim hangi yöne yapılmış olursa olsun
        // kareleri soldan sağa dizer. Sensör yoksa çekim sırası korunur.
        val frames = if (capturedFrames.all { it.yawDeg != null }) {
            capturedFrames.sortedBy { it.yawDeg }
        } else {
            capturedFrames
        }

        val warped = ArrayList<Bitmap>(frames.size)
        try {
            onProgress(3, "Kareler açılıyor (${frames.size} kare)...")
            warpAll(frames, focalNormalized, warped) { done ->
                onProgress(3 + done * 42 / frames.size, "GPU silindirik projeksiyon: $done/${frames.size}")
            }

            val geometries = warped.map { CylinderGeometry(it.width, it.height, focalNormalized * it.width) }
            val alignments = alignAll(frames, warped, geometries) { done ->
                onProgress(45 + done * 25 / (frames.size - 1), "Kareler hizalanıyor: $done/${frames.size - 1}")
            }

            val gains = PanoramaBlender.chainGains(alignments.map { it.gain })
            var x = 0
            var y = 0
            val placed = warped.mapIndexed { i, bitmap ->
                if (i > 0) {
                    x += alignments[i - 1].dx
                    y += alignments[i - 1].dy
                }
                PlacedFrame(BitmapRows(bitmap), geometries[i], x, y, gains[i])
            }
            blend(placed) { percent, msg -> onProgress(percent, msg) }
        } finally {
            warped.forEach { it.recycle() }
        }
    }

    private suspend fun warpAll(
        frames: List<CapturedFrame>,
        focalNormalized: Float,
        out: MutableList<Bitmap>,
        onDone: (Int) -> Unit
    ) = coroutineScope {
        // EGL context'i tek bir iş parçacığına bağlı kalmalı; coroutine'ler ise iş parçacığı değiştirebilir.
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { glThread ->
            val gpu = GpuWarpPipeline()
            var gpuUsable = true
            try {
                // GPU bir kareyi işlerken CPU sıradakini açar.
                var next: Deferred<Bitmap>? = decodeAsync(frames[0])
                for (i in frames.indices) {
                    val source = next!!.await()
                    next = if (i + 1 < frames.size) decodeAsync(frames[i + 1]) else null
                    var result: Bitmap? = null
                    if (gpuUsable) {
                        try {
                            result = withContext(glThread) { gpu.warpCylindrical(source, focalNormalized) }
                        } catch (e: RuntimeException) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.w(TAG, "GPU warp başarısız, CPU ile devam ediliyor", e)
                            gpuUsable = false
                        }
                    }
                    out += result ?: warpOnCpu(source, focalNormalized)
                    source.recycle()
                    onDone(i + 1)
                }
            } finally {
                withContext(NonCancellable + glThread) { gpu.release() }
            }
        }
    }

    private fun CoroutineScope.decodeAsync(frame: CapturedFrame) = async(Dispatchers.Default) { decode(frame) }

    private fun decode(frame: CapturedFrame): Bitmap {
        val bytes = frame.encodedBytes
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            // Kamera Display P3 üretebilir; GL yolu renk uzayı bilgisini taşımadığı için sRGB'ye çevir.
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: throw IllegalStateException("Kare açılamadı.")

        // JPEG_ORIENTATION bazı cihazlarda pikselleri döndürür, bazılarında yalnızca EXIF etiketi
        // yazar. BitmapFactory etiketi uygulamaz; uygulanmazsa kareler yan yatmış birleşir.
        val rotation = ExifInterface(ByteArrayInputStream(bytes)).rotationDegrees
        if (rotation == 0) return raw
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, false).also { raw.recycle() }
    }

    private suspend fun warpOnCpu(source: Bitmap, focalNormalized: Float): Bitmap = coroutineScope {
        val w = source.width
        val h = source.height
        val geometry = CylinderGeometry(w, h, focalNormalized * w)
        val src = IntArray(w * h)
        source.getPixels(src, 0, w, 0, 0, w, h)
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        (0 until h step WARP_ROWS).map { start ->
            async(Dispatchers.Default) {
                val rows = min(WARP_ROWS, h - start)
                val out = IntArray(w * rows)
                CpuWarp.warpRows(src, geometry, start, rows, out)
                result.setPixels(out, 0, w, 0, start, w, rows)
            }
        }.awaitAll()
        result
    }

    private suspend fun alignAll(
        frames: List<CapturedFrame>,
        warped: List<Bitmap>,
        geometries: List<CylinderGeometry>,
        onDone: (Int) -> Unit
    ): List<Alignment> {
        val result = ArrayList<Alignment>(frames.size - 1)
        var left = grayPyramid(warped[0])
        for (i in 0 until frames.size - 1) {
            val right = grayPyramid(warped[i + 1])
            val yawA = frames[i].yawDeg
            val yawB = frames[i + 1].yawDeg
            val expectedDx = if (yawA != null && yawB != null) {
                (Math.toRadians((yawB - yawA).toDouble()) * geometries[i].focalPx).roundToInt()
            } else {
                null
            }
            val found = FrameAligner.align(left, right, expectedDx)
            Log.i(TAG, "Kare $i->${i + 1}: beklenen dx=$expectedDx, bulunan=$found")
            result += when {
                found.score >= FrameAligner.MIN_RELIABLE_SCORE -> found
                // Dokusuz sahne: görüntüye değil jiroskopa güven.
                expectedDx != null -> Alignment(expectedDx, 0, found.score, 1f)
                else -> throw IllegalStateException(
                    "${i + 1}. ve ${i + 2}. kareler eşleştirilemedi. Daha fazla örtüşmeyle tekrar çekin."
                )
            }
            left = right
            onDone(i + 1)
        }
        return result
    }

    private suspend fun grayPyramid(bitmap: Bitmap): GrayPyramid = coroutineScope {
        val w = bitmap.width
        val h = bitmap.height
        val gray = ByteArray(w * h)
        (0 until h step WARP_ROWS).map { start ->
            async(Dispatchers.Default) {
                val rows = min(WARP_ROWS, h - start)
                val px = IntArray(w * rows)
                bitmap.getPixels(px, 0, w, 0, start, w, rows)
                for (i in px.indices) gray[start * w + i] = GrayImage.luminance(px[i])
            }
        }.awaitAll()
        GrayPyramid(GrayImage(w, h, gray))
    }

    private suspend fun blend(
        placed: List<PlacedFrame>,
        onProgress: (Int, String) -> Unit
    ): Bitmap = coroutineScope {
        val crop = PanoramaBlender.innerCrop(placed)
        val sizeLabel = "${crop.width} × ${crop.height} px"
        onProgress(70, "Harmanlanıyor: $sizeLabel")

        // Sonuç doğrudan native bellekteki Bitmap'e yazılır. Java heap'te tuval boyutunda dizi
        // tutulmaz: 20.000 px genişlikte bu tek başına ~650 MB ederdi ve largeHeap sınırını aşardı.
        val result = Bitmap.createBitmap(crop.width, crop.height, Bitmap.Config.ARGB_8888)
        val bands = (0 until crop.height step BAND_ROWS).toList()
        val workers = Runtime.getRuntime().availableProcessors()
        val groupSize = (bands.size / 25).coerceAtLeast(workers)
        var done = 0
        for (group in bands.chunked(groupSize)) {
            group.map { start ->
                async(Dispatchers.Default) {
                    val rows = min(BAND_ROWS, crop.height - start)
                    val out = IntArray(crop.width * rows)
                    PanoramaBlender.blendBand(placed, crop, start, rows, out)
                    result.setPixels(out, 0, crop.width, 0, start, crop.width, rows)
                }
            }.awaitAll()
            done += group.size
            onProgress(70 + done * 27 / bands.size, "Harmanlanıyor: $sizeLabel")
        }
        result.setHasAlpha(false)
        result
    }

    private class BitmapRows(private val bitmap: Bitmap) : PixelRows {
        override fun readRows(y: Int, rows: Int, out: IntArray) =
            bitmap.getPixels(out, 0, bitmap.width, 0, y, bitmap.width, rows)
    }
}
