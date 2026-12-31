package com.pocopano.camera

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tan

// Bu dosya bilerek hiçbir Android sınıfı kullanmaz: tüm panorama matematiği
// cihaz olmadan, düz JVM birim testleriyle doğrulanabilir.

/**
 * Silindirik projeksiyonun geometrisi. [focalPx] piksel cinsinden odak uzaklığıdır;
 * silindir üzerinde 1 radyan dönüş tam olarak [focalPx] piksele karşılık gelir.
 */
class CylinderGeometry(val width: Int, val height: Int, val focalPx: Float) {
    private val cx = width / 2f
    private val halfHeight = height / 2f
    val thetaMax: Float = atan(cx / focalPx)

    fun theta(x: Int): Float = (x + 0.5f - cx) / focalPx

    /** Silindirdeki x sütununun kaynak karedeki sütunu (piksel merkezi koordinatı). */
    fun sourceX(theta: Float): Float = tan(theta) * focalPx + cx

    /** Verilen sütunda geçerli görüntünün merkezden dikey yarı yüksekliği; sütun boşsa 0. */
    fun validHalfHeight(x: Int): Float {
        val t = theta(x)
        return if (abs(t) >= thetaMax) 0f else halfHeight * cos(t)
    }

    companion object {
        const val DEFAULT_FOCAL_NORMALIZED = 1.08f

        /**
         * Odak uzaklığını, dik tutulan karenin genişliğine (sensörün kısa kenarı) oranla verir.
         * Akış en-boy oranı sensörden farklıysa ortadan kırpma hesaba katılır.
         */
        fun focalNormalized(
            focalMm: Float, sensorWidthMm: Float, pixelArrayWidth: Int,
            activeWidth: Int, activeHeight: Int, streamWidth: Int, streamHeight: Int
        ): Float {
            val focalPx = focalMm / sensorWidthMm * pixelArrayWidth
            val streamAspect = max(streamWidth, streamHeight).toFloat() / min(streamWidth, streamHeight)
            val activeLong = max(activeWidth, activeHeight).toFloat()
            val activeShort = min(activeWidth, activeHeight).toFloat()
            val shortSide = min(activeShort, activeLong / streamAspect)
            val f = focalPx / shortSide
            return if (f.isFinite() && f in 0.4f..4f) f else DEFAULT_FOCAL_NORMALIZED
        }
    }
}

/** 8 bit gri görüntü. 0 değeri "geçersiz piksel" demektir; geçerli pikseller 1..255'tir. */
class GrayImage(val width: Int, val height: Int, val data: ByteArray) {

    fun half(): GrayImage {
        val w = width / 2
        val h = height / 2
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            var s = 2 * y * width
            for (x in 0 until w) {
                val a = data[s].toInt() and 0xFF
                val b = data[s + 1].toInt() and 0xFF
                val c = data[s + width].toInt() and 0xFF
                val d = data[s + width + 1].toInt() and 0xFF
                if (a != 0 && b != 0 && c != 0 && d != 0) out[y * w + x] = ((a + b + c + d + 2) / 4).toByte()
                s += 2
            }
        }
        return GrayImage(w, h, out)
    }

    companion object {
        fun luminance(argb: Int): Byte {
            if ((argb ushr 24) < 128) return 0
            val l = ((argb ushr 16 and 0xFF) * 77 + (argb ushr 8 and 0xFF) * 150 + (argb and 0xFF) * 29) shr 8
            return max(1, l).toByte()
        }
    }
}

/** Tam çözünürlükten 1/8'e kadar gri piramit. */
class GrayPyramid(full: GrayImage) {
    val levels: List<GrayImage> = generateSequence(full) { it.half() }.take(LEVELS).toList()

    companion object {
        const val LEVELS = 4
    }
}

/**
 * Sağdaki karenin sol üst köşesinin soldaki kareye göre konumu ([dx], [dy]) ve
 * sağdaki kareyi soldakinin parlaklığına getiren [gain] çarpanı.
 */
data class Alignment(val dx: Int, val dy: Int, val score: Double, val gain: Float)

object FrameAligner {
    /** Bunun altındaki korelasyon (ör. düz duvar, gökyüzü) güvenilir eşleşme sayılmaz. */
    const val MIN_RELIABLE_SCORE = 0.35

    private const val MAX_DY_FRACTION = 0.08f
    private const val YAW_TOLERANCE_FRACTION = 0.15f
    private const val MIN_OVERLAP_FRACTION = 0.15f
    private const val MAX_REFINE_STEPS = 8

    private class Match(val dx: Int, val dy: Int, val score: Double, val gain: Float)

    /**
     * Ortalaması çıkarılmış normalize korelasyon (NCC) ile 1/8 ölçekte arar, sonra sonucu
     * 1/4, 1/2 ve tam çözünürlükte adım adım inceltir (sonuç 1 piksel hassasiyetindedir).
     *
     * @param expectedDx jiroskoptan hesaplanan beklenen yatay kayma; sensör yoksa null.
     */
    suspend fun align(left: GrayPyramid, right: GrayPyramid, expectedDx: Int?): Alignment {
        val top = GrayPyramid.LEVELS - 1
        val l = left.levels[top]
        val r = right.levels[top]
        val maxDy = (l.height * MAX_DY_FRACTION).toInt()
        val limit = (l.width * (1f - MIN_OVERLAP_FRACTION)).toInt()
        val dxRange = if (expectedDx != null) {
            val center = expectedDx shr top
            val tol = (l.width * YAW_TOLERANCE_FRACTION).toInt()
            max(-limit, center - tol)..min(limit, center + tol)
        } else {
            -limit..limit
        }

        var best = searchParallel(l, r, dxRange, -maxDy..maxDy, stride = (l.width / 128).coerceAtLeast(1))
            ?: return Alignment(expectedDx ?: 0, 0, -1.0, 1f)
        val gain = best.gain
        for (level in top - 1 downTo 0) {
            best = refine(left.levels[level], right.levels[level], best, stride = (12 shr level).coerceAtLeast(3))
        }
        return Alignment(best.dx, best.dy, best.score, gain)
    }

    /** Bir üst ölçekteki sonucu ±2 pencerede inceltir; en iyi nokta pencere kenarındaysa pencereyi taşır. */
    private suspend fun refine(l: GrayImage, r: GrayImage, coarse: Match, stride: Int): Match {
        var cx = coarse.dx * 2
        var cy = coarse.dy * 2
        var best = Match(cx, cy, coarse.score, coarse.gain)
        repeat(MAX_REFINE_STEPS) {
            best = searchParallel(l, r, cx - 2..cx + 2, cy - 2..cy + 2, stride) ?: return best
            if (abs(best.dx - cx) < 2 && abs(best.dy - cy) < 2) return best
            cx = best.dx
            cy = best.dy
        }
        return best
    }

    private suspend fun searchParallel(
        l: GrayImage, r: GrayImage, dxs: IntRange, dys: IntRange, stride: Int
    ): Match? = coroutineScope {
        dxs.map { dx ->
            async(Dispatchers.Default) {
                dys.mapNotNull { dy -> correlate(l, r, dx, dy, stride) }.maxByOrNull { it.score }
            }
        }.awaitAll().filterNotNull().maxByOrNull { it.score }
    }

    /** left(x + dx, y + dy) ile right(x, y) örtüşmesinin korelasyonu. */
    private fun correlate(l: GrayImage, r: GrayImage, dx: Int, dy: Int, stride: Int): Match? {
        val x0 = max(0, -dx)
        val x1 = min(r.width, l.width - dx)
        val y0 = max(0, -dy)
        val y1 = min(r.height, l.height - dy)
        if (x1 <= x0 || y1 <= y0) return null

        var n = 0L
        var sl = 0L
        var sr = 0L
        var sll = 0L
        var srr = 0L
        var slr = 0L
        var y = y0
        while (y < y1) {
            var li = (y + dy) * l.width + x0 + dx
            var ri = y * r.width + x0
            val end = y * r.width + x1
            while (ri < end) {
                val a = l.data[li].toInt() and 0xFF
                val b = r.data[ri].toInt() and 0xFF
                if (a != 0 && b != 0) {
                    n++
                    sl += a
                    sr += b
                    sll += a * a
                    srr += b * b
                    slr += a * b
                }
                li += stride
                ri += stride
            }
            y += stride
        }
        if (n < 200) return null
        val varL = sll - sl.toDouble() * sl / n
        val varR = srr - sr.toDouble() * sr / n
        val cov = slr - sl.toDouble() * sr / n
        // Neredeyse düz alanlarda korelasyon yalnızca gürültüdür.
        val score = if (varL / n < 1.0 || varR / n < 1.0) 0.0 else cov / sqrt(varL * varR)
        return Match(dx, dy, score, (sl.toDouble() / sr).toFloat())
    }
}

/** Birleştirilecek bir karenin satırlarını ARGB olarak okur. */
interface PixelRows {
    fun readRows(y: Int, rows: Int, out: IntArray)
}

class PlacedFrame(
    val pixels: PixelRows,
    val geometry: CylinderGeometry,
    val x: Int,
    val y: Int,
    val gain: Float
)

data class CropRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

object PanoramaBlender {
    // Üs büyüdükçe geçiş bölgesi daralır; el titremesi ve paralaks kaynaklı çift görüntü azalır.
    // d^8 ile geçiş, örtüşmenin ortasındaki dar bir şeritte olur.
    private const val VERTICAL_FEATHER = 0.02f

    /**
     * Zincirleme kazançlar ortalama 1 olacak biçimde normalize edilir; böylece panorama
     * genel olarak aydınlanmaz ya da kararmaz.
     */
    fun chainGains(pairGains: List<Float>): FloatArray {
        val gains = FloatArray(pairGains.size + 1)
        gains[0] = 1f
        for (i in pairGains.indices) gains[i + 1] = gains[i] * pairGains[i].coerceIn(0.7f, 1.4f)
        val mean = exp(gains.sumOf { ln(it.toDouble()) } / gains.size).toFloat()
        for (i in gains.indices) gains[i] = (gains[i] / mean).coerceIn(0.6f, 1.6f)
        return gains
    }

    /** Silindirik karelerin kavisli kenarlarındaki siyah boşlukları dışarıda bırakan dikdörtgen. */
    fun innerCrop(frames: List<PlacedFrame>): CropRect {
        val left = frames.minOf { firstValidColumn(it) }
        val right = frames.maxOf { it.x + it.geometry.width - (firstValidColumn(it) - it.x) }
        var top = Int.MIN_VALUE
        var bottom = Int.MAX_VALUE
        for (col in left until right) {
            var colTop = Int.MAX_VALUE
            var colBottom = Int.MIN_VALUE
            for (f in frames) {
                val fx = col - f.x
                if (fx !in 0 until f.geometry.width) continue
                val half = f.geometry.validHalfHeight(fx)
                if (half <= 0f) continue
                val mid = f.y + f.geometry.height / 2f
                colTop = min(colTop, ceil(mid - half).toInt() + 1)
                colBottom = max(colBottom, floor(mid + half).toInt() - 1)
            }
            if (colTop < colBottom) {
                top = max(top, colTop)
                bottom = min(bottom, colBottom)
            }
        }
        // Dikey kayma çok büyükse kırpma görüntünün çoğunu atardı; o durumda kırpma.
        if (bottom.toLong() - top < frames[0].geometry.height / 2) {
            top = frames.minOf { it.y }
            bottom = frames.maxOf { it.y + it.geometry.height }
        }
        // HEIC/JPEG 4:2:0 renk örneklemesi için kenarlar çift sayı olmalı.
        return CropRect(left, top, right - (right - left) % 2, bottom - (bottom - top) % 2)
    }

    private fun firstValidColumn(f: PlacedFrame): Int {
        var x = 0
        while (x < f.geometry.width / 2 && f.geometry.validHalfHeight(x) <= 0f) x++
        return f.x + x + 1
    }

    /**
     * Çıktının [bandTop] satırından başlayan [rows] satırını hesaplar. Bellek kullanımı tüm
     * tuvalle değil yalnızca bant yüksekliğiyle orantılıdır.
     */
    fun blendBand(frames: List<PlacedFrame>, crop: CropRect, bandTop: Int, rows: Int, out: IntArray) {
        val size = crop.width * rows
        val r = FloatArray(size)
        val g = FloatArray(size)
        val b = FloatArray(size)
        val total = FloatArray(size)

        for (f in frames) {
            val geo = f.geometry
            val y0 = max(crop.top + bandTop, f.y)
            val y1 = min(crop.top + bandTop + rows, f.y + geo.height)
            val x0 = max(crop.left, f.x)
            val x1 = min(crop.right, f.x + geo.width)
            if (y1 <= y0 || x1 <= x0) continue

            val src = IntArray(geo.width * (y1 - y0))
            f.pixels.readRows(y0 - f.y, y1 - y0, src)
            val feather = geo.height * VERTICAL_FEATHER

            for (col in x0 until x1) {
                val fx = col - f.x
                val half = geo.validHalfHeight(fx)
                if (half <= 0f) continue
                val d = (1f - abs(geo.theta(fx)) / geo.thetaMax).coerceAtLeast(0.01f)
                val d2 = d * d
                val d4 = d2 * d2
                val columnWeight = d4 * d4
                for (row in y0 until y1) {
                    val pixel = src[(row - y0) * geo.width + fx]
                    if ((pixel ushr 24) < 255) continue
                    val edge = half - abs(row - f.y + 0.5f - geo.height / 2f)
                    val w = columnWeight * (edge / feather).coerceIn(0.01f, 1f)
                    val i = (row - crop.top - bandTop) * crop.width + col - crop.left
                    val wg = w * f.gain
                    r[i] += (pixel ushr 16 and 0xFF) * wg
                    g[i] += (pixel ushr 8 and 0xFF) * wg
                    b[i] += (pixel and 0xFF) * wg
                    total[i] += w
                }
            }
        }

        for (i in 0 until size) {
            val w = total[i]
            out[i] = if (w == 0f) OPAQUE else OPAQUE or
                (channel(r[i] / w) shl 16) or (channel(g[i] / w) shl 8) or channel(b[i] / w)
        }
    }

    private fun channel(v: Float) = (v + 0.5f).toInt().coerceIn(0, 255)

    private const val OPAQUE = 0xFF shl 24
}

/** GPU kullanılamadığında aynı silindirik dönüşümü CPU'da (çift doğrusal örnekleme) yapar. */
object CpuWarp {
    fun warpRows(src: IntArray, geo: CylinderGeometry, startRow: Int, rows: Int, out: IntArray) {
        val w = geo.width
        val h = geo.height
        for (x in 0 until w) {
            val theta = geo.theta(x)
            val sx = geo.sourceX(theta) - 0.5f
            val invCos = 1f / cos(theta)
            val inside = abs(theta) < geo.thetaMax
            for (row in 0 until rows) {
                val yc = startRow + row + 0.5f - h / 2f
                val sy = yc * invCos + h / 2f - 0.5f
                out[row * w + x] =
                    if (!inside || sy < -0.5f || sy > h - 0.5f) 0 else sample(src, w, h, sx, sy)
            }
        }
    }

    private fun sample(src: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        val fx = floor(x)
        val fy = floor(y)
        val ax = x - fx
        val ay = y - fy
        val x0 = fx.toInt().coerceIn(0, w - 1)
        val x1 = (fx.toInt() + 1).coerceIn(0, w - 1)
        val y0 = fy.toInt().coerceIn(0, h - 1) * w
        val y1 = (fy.toInt() + 1).coerceIn(0, h - 1) * w
        val p00 = src[y0 + x0]
        val p10 = src[y0 + x1]
        val p01 = src[y1 + x0]
        val p11 = src[y1 + x1]
        var result = 0xFF shl 24
        for (shift in intArrayOf(16, 8, 0)) {
            val top = (p00 ushr shift and 0xFF) * (1 - ax) + (p10 ushr shift and 0xFF) * ax
            val bottom = (p01 ushr shift and 0xFF) * (1 - ax) + (p11 ushr shift and 0xFF) * ax
            result = result or ((top * (1 - ay) + bottom * ay + 0.5f).toInt().coerceIn(0, 255) shl shift)
        }
        return result
    }
}
