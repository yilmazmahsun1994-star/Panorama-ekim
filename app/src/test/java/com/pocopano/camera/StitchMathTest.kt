package com.pocopano.camera

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Gerçek kayması bilinen sentetik bir sahne, iğne deliği kamera modeliyle fotoğraflanır;
 * sonra uygulamanın kendi hizalama ve harmanlama kodu çalıştırılır.
 */
class StitchMathTest {

    private val w = 768
    private val h = 1024
    private val focalNorm = 1.0f
    private val geo = CylinderGeometry(w, h, focalNorm * w)

    /** Silindir üzerindeki sahne: birkaç ölçekte pürüzsüz rastgele doku. */
    private fun scene(u: Float, v: Float): Float =
        (110 + 60 * noise(u / 90, v / 90, 1) + 40 * noise(u / 23, v / 23, 2) + 25 * noise(u / 7, v / 7, 3))
            .coerceIn(1f, 255f)

    private fun noise(x: Float, y: Float, seed: Int): Float {
        val ix = floor(x).toInt()
        val iy = floor(y).toInt()
        fun s(t: Float) = t * t * (3 - 2 * t)
        val fx = s(x - ix)
        val fy = s(y - iy)
        val a = hash(ix, iy, seed) * (1 - fx) + hash(ix + 1, iy, seed) * fx
        val b = hash(ix, iy + 1, seed) * (1 - fx) + hash(ix + 1, iy + 1, seed) * fx
        return a * (1 - fy) + b * fy
    }

    private fun hash(x: Int, y: Int, seed: Int): Float {
        var n = x * 374761393 + y * 668265263 + seed * 144269
        n = (n xor (n ushr 13)) * 1274126177
        return ((n xor (n ushr 16)) and 0xFFFF) / 32768f - 1f
    }

    /** Kameranın gördüğü düz (warp edilmemiş) kare; [ox],[oy] silindirdeki gerçek konumudur. */
    private fun photograph(ox: Int, oy: Int, brightness: Float = 1f) = IntArray(w * h) { i ->
        val px = i % w + 0.5f - w / 2f
        val py = i / w + 0.5f - h / 2f
        val theta = atan(px / geo.focalPx)
        val u = theta * geo.focalPx + w / 2f + ox
        val v = py * cos(theta) + h / 2f + oy
        val g = (scene(u, v) * brightness).roundToInt().coerceIn(0, 255)
        (0xFF shl 24) or (g shl 16) or (g shl 8) or g
    }

    private fun warp(src: IntArray) = IntArray(w * h).also { CpuWarp.warpRows(src, geo, 0, h, it) }

    private fun pyramid(warped: IntArray) =
        GrayPyramid(GrayImage(w, h, ByteArray(w * h) { GrayImage.luminance(warped[it]) }))

    private fun align(a: IntArray, b: IntArray, expected: Int?) =
        runBlocking { withContext(Dispatchers.Default) { FrameAligner.align(pyramid(a), pyramid(b), expected) } }

    private fun placed(px: IntArray, x: Int, y: Int, gain: Float = 1f) = PlacedFrame(object : PixelRows {
        override fun readRows(y: Int, rows: Int, out: IntArray) {
            px.copyInto(out, 0, y * w, (y + rows) * w)
        }
    }, geo, x, y, gain)

    @Test
    fun `sensor yaw ile hizalama iki eksende de 1 piksel icinde`() {
        val a = warp(photograph(0, 0))
        for ((dx, dy) in listOf(371 to 23, 402 to -31, 60 to 5)) {
            val b = warp(photograph(dx, dy))
            // Jiroskop tahmininde ~3 derece hata varsay.
            val r = align(a, b, dx + 40)
            assertTrue("$dx,$dy -> $r", abs(r.dx - dx) <= 1 && abs(r.dy - dy) <= 1)
            assertTrue("skor ${r.score}", r.score > 0.9)
        }
    }

    @Test
    fun `sensor yokken saga ve sola donus de bulunur`() {
        val a = warp(photograph(0, 0))
        for (dx in listOf(390, -390)) {
            val r = align(a, warp(photograph(dx, 9)), null)
            assertTrue("$dx -> $r", abs(r.dx - dx) <= 1 && abs(r.dy - 9) <= 1)
        }
    }

    /** Kaba ölçekte ayrıntısı az, pürüzsüz sahne: kaba tahmin birkaç piksel şaşabilir. */
    @Test
    fun `kaba arama yanilsa da inceltme dogru kaymaya ulasir`() {
        val small = CylinderGeometry(480, 640, 480f)
        fun frame(offset: Int): GrayPyramid {
            val photo = IntArray(480 * 640) {
                val theta = atan((it % 480 + 0.5f - 240f) / 480f)
                val u = theta * 480f + 240f + offset
                val v = (it / 480 + 0.5f - 320f) * cos(theta) + 320f
                val r = 128 + 50 * sin(u / 17 + 2 * sin(v / 41)) + 40 * sin(v / 23 + u * u / 60000)
                val g = 128 + 60 * cos(u / 29 - v / 13) + 30 * sin((u + 2 * v) / 71)
                val b = 40 + 170 * v / 640
                fun c(x: Float) = x.roundToInt().coerceIn(1, 255)
                (0xFF shl 24) or (c(r) shl 16) or (c(g) shl 8) or c(b)
            }
            val warped = IntArray(480 * 640).also { CpuWarp.warpRows(photo, small, 0, 640, it) }
            return GrayPyramid(GrayImage(480, 640, ByteArray(480 * 640) { GrayImage.luminance(warped[it]) }))
        }
        for (offset in listOf(0, 250)) for (expected in listOf(235, 250, 265)) {
            val r = runBlocking { FrameAligner.align(frame(offset), frame(offset + 250), expected) }
            println("SMALL $offset/$expected -> $r")
            assertTrue("$offset/$expected -> $r", abs(r.dx - 250) <= 1 && abs(r.dy) <= 1)
        }
    }

    @Test
    fun `parlaklik farki kazanc olarak olculur`() {
        val r = align(warp(photograph(0, 0)), warp(photograph(380, 0, brightness = 0.8f)), 380)
        assertEquals(1.25f, r.gain, 0.03f)
        assertEquals(380, r.dx)
    }

    @Test
    fun `dokusuz sahne guvenilir sayilmaz`() {
        val flat = warp(IntArray(w * h) { 0xFF808080.toInt() })
        assertTrue(align(flat, flat, 380).score < FrameAligner.MIN_RELIABLE_SCORE)
    }

    @Test
    fun `birlesik panorama sahneyi siyah bosluk ve cift goruntu olmadan yeniden uretir`() {
        val truth = listOf(0 to 0, 400 to 12, 790 to -8)
        val warped = truth.map { (x, y) -> warp(photograph(x, y)) }
        var x = 0
        var y = 0
        val frames = warped.mapIndexed { i, px ->
            if (i > 0) align(warped[i - 1], px, truth[i].first - truth[i - 1].first).let { x += it.dx; y += it.dy }
            placed(px, x, y)
        }
        val crop = PanoramaBlender.innerCrop(frames)
        assertTrue("$crop", crop.width in 1440..1558 && crop.height > h * 0.8)
        assertEquals(0, crop.width % 2 + crop.height % 2)

        val rows = 64
        val out = IntArray(crop.width * rows)
        var error = 0.0
        var worst = 0
        var n = 0
        var black = 0
        for (top in 0 until crop.height step rows) {
            val count = minOf(rows, crop.height - top)
            PanoramaBlender.blendBand(frames, crop, top, count, out)
            for (i in 0 until crop.width * count) {
                val got = out[i] and 0xFF
                if (got == 0) black++
                val want = scene(
                    crop.left + i % crop.width + 0.5f, (crop.top + top + i / crop.width) + 0.5f
                )
                val e = abs(got - want).roundToInt()
                error += e
                worst = maxOf(worst, e)
                n++
            }
        }
        assertEquals(0, black)
        println("Sahneye gore ortalama hata ${error / n}, en kotu $worst (0-255)")
        assertTrue("ortalama hata ${error / n}", error / n < 3.0)
    }

    @Test
    fun `zincirleme kazanc genel parlakligi kaydirmaz`() {
        val g = PanoramaBlender.chainGains(listOf(1.1f, 1.1f, 1.1f))
        assertEquals(1.0, g.fold(1.0) { a, b -> a * b }, 1e-3)
        assertEquals(1.1f, g[1] / g[0], 1e-3f)
    }

    @Test
    fun `odak uzakligi sensor olculerinden hesaplanir`() {
        // 4:3 sensör, 26 mm eşdeğeri: 8.16x6.12 mm yüzeyde 6.13 mm -> f / kısa kenar ~ 1.0
        assertEquals(1.0f, CylinderGeometry.focalNormalized(6.13f, 8.16f, 4096, 4096, 3072, 4096, 3072), 0.01f)
        // 16:9 akış sensörün kısa kenarını kırpar, dolayısıyla oran büyür.
        assertEquals(1.335f, CylinderGeometry.focalNormalized(6.13f, 8.16f, 4096, 4096, 3072, 4096, 2304), 0.02f)
        assertEquals(1.08f, CylinderGeometry.focalNormalized(0f, 8f, 4096, 4096, 3072, 4096, 3072), 0f)
    }
}

class SensorMathTest {

    /** Dik tutulan (portre) telefonun arka kamerası verilen yöne bakarken cihaz->dünya matrisi. */
    private fun upright(yawDeg: Double, pitchDeg: Double = 0.0): FloatArray {
        val a = yawDeg * PI / 180
        val p = pitchDeg * PI / 180
        val right = doubleArrayOf(cos(a), -sin(a), 0.0)
        val forward = doubleArrayOf(sin(a) * cos(p), cos(a) * cos(p), sin(p))
        val up = doubleArrayOf(-sin(a) * sin(p), -cos(a) * sin(p), cos(p))
        // Sütunlar cihazın X (sağ), Y (üst) ve Z (ekrandan dışarı = -ileri) eksenleridir.
        return FloatArray(9) { i ->
            val row = i / 3
            when (i % 3) {
                0 -> right[row]
                1 -> up[row]
                else -> -forward[row]
            }.toFloat()
        }
    }

    @Test
    fun `dik telefonda yaw kararli ve pitch sifir`() {
        for (yaw in listOf(-170.0, -30.0, 0.0, 45.0, 120.0)) {
            val pose = CameraPose.fromRotationMatrix(upright(yaw))
            assertEquals(yaw.toFloat(), pose.yawDeg, 0.01f)
            assertEquals(0f, pose.pitchDeg, 0.01f)
            assertEquals(0f, pose.rollDeg, 0.01f)
        }
        assertEquals(15f, CameraPose.fromRotationMatrix(upright(60.0, 15.0)).pitchDeg, 0.01f)
    }

    @Test
    fun `180 derece siniri sicrama yaratmaz`() {
        val c = PanCoverage()
        c.markCaptured(c.update(170f))
        c.update(-175f)
        assertEquals(15f, c.outsideDeg(), 0.01f)
    }

    @Test
    fun `cekilmis aciya geri donmek yeni cekim tetiklemez`() {
        val c = PanCoverage()
        c.markCaptured(c.update(0f))
        c.markCaptured(c.update(28f))
        c.update(5f)
        assertEquals(0f, c.outsideDeg(), 0f)
        c.update(-30f)
        assertEquals(-30f, c.outsideDeg(), 0.01f)
        assertEquals(28f, c.sweepDeg(), 0.01f)
    }

    @Test
    fun `hedef kare acisi kameraya yaklastikca kalan aci azalir`() {
        val c = PanCoverage()
        c.markCaptured(c.update(170f))
        assertEquals(27f, c.nextTargetOffsetDeg(27f, 1f), 0.01f)
        c.update(-175f)
        assertEquals(12f, c.nextTargetOffsetDeg(27f, 1f), 0.01f)
        assertEquals(-27f, c.nextTargetOffsetDeg(27f, -1f), 0.01f)
    }

    @Test
    fun `sonraki hedef cekilmis kenardan hesaplanir`() {
        val c = PanCoverage()
        c.markCaptured(c.update(10f))
        c.markCaptured(c.update(35f))
        c.update(30f)
        assertEquals(32f, c.nextTargetOffsetDeg(27f, 1f), 0.01f)
    }

    @Test
    fun `cekim araliginda sola donerken sonraki hedef sola gecer`() {
        val c = PanCoverage()
        c.markCaptured(c.update(0f))
        c.update(50f).also { c.markCaptured(it) }
        c.update(40f)
        assertEquals(-1f, c.directionOfTravel)
        assertEquals(-67f, c.nextTargetOffsetDeg(27f, c.directionOfTravel), 0.01f)
    }
}

class ShotMatcherTest {
    private val matched = ArrayList<Pair<String, Int>>()
    private val matcher = ShotMatcher<String> { shot, jpeg -> matched += shot to jpeg[0].toInt() }

    @Test
    fun `gelis sirasi ne olursa olsun kareler dogru eslesir`() {
        matcher.onStarted(10, "a")
        matcher.onImage(20, byteArrayOf(2)) // b'nin JPEG'i kendi bildiriminden önce geldi
        assertEquals(emptyList<Any>(), matched)
        matcher.onStarted(20, "b")
        matcher.onImage(10, byteArrayOf(1))
        assertEquals(listOf("b" to 2, "a" to 1), matched)
    }

    @Test
    fun `basarisiz kare sonrakini etkilemez`() {
        matcher.onStarted(10, "a")
        matcher.onFailed(10)
        matcher.onStarted(20, "b")
        matcher.onImage(20, byteArrayOf(2))
        assertEquals(listOf("b" to 2), matched)
    }
}
