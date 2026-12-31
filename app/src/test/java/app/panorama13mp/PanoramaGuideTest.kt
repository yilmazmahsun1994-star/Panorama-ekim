package app.panorama13mp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class PanoramaGuideTest {
    private val deg = (PI / 180).toFloat()

    /** Azimut [az] ve yükseklik [el] yönüne bakan, [roll] kadar yatık kamera (motor testindeki tanımla aynı). */
    private fun pose(az: Float, el: Float = 0f, roll: Float = 0f): Pose {
        val f = floatArrayOf(cos(el) * sin(az), cos(el) * cos(az), sin(el))
        val r = floatArrayOf(cos(az), -sin(az), 0f)
        // aşağı = ileri x sağ
        val d = floatArrayOf(f[1] * r[2] - f[2] * r[1], f[2] * r[0] - f[0] * r[2], f[0] * r[1] - f[1] * r[0])
        val c = cos(roll)
        val s = sin(roll)
        val x = FloatArray(3) { c * r[it] + s * d[it] }
        val y = FloatArray(3) { -s * r[it] + c * d[it] }
        return floatArrayOf(x[0], y[0], f[0], x[1], y[1], f[1], x[2], y[2], f[2])
    }

    private fun guide(overlap: Float = 0.35f) = PanoramaGuide(0.76f, overlap)

    @Test
    fun `test pozu sağ el kuralına uyuyor`() {
        val p = pose(0f) // kuzeye bakıyor: sağ = doğu, aşağı = -yukarı
        assertEquals(1f, p[0], 1e-6f)
        assertEquals(-1f, p[7], 1e-6f)
        assertEquals(1f, p[5], 1e-6f)
    }

    @Test
    fun `dik tutuşta tam tur 11 kareyle ve istenen örtüşmeyle kapanıyor`() {
        val g = guide()
        g.start(pose(0.3f))
        assertFalse(g.landscape)
        assertEquals(11, g.slots)
        val fov = PanoramaGuide.horizontalFov(0.76f, false)
        val overlap = 1 - g.stepRad / fov
        assertTrue("örtüşme $overlap", overlap >= 0.35f - 1e-3f)
        assertEquals(2 * PI.toFloat(), g.stepRad * g.slots, 1e-4f)
    }

    @Test
    fun `yan tutuşta daha az kare yeter`() {
        val g = guide()
        g.start(pose(0f, 0f, 90 * deg))
        assertTrue(g.landscape)
        assertTrue("${g.slots}", g.slots in 8..9)
        assertEquals(0f, PanoramaGuide.tilt(pose(0f, 0f, 90 * deg)), 1e-3f)
    }

    @Test
    fun `hedef sağda ekranın sağında görünüyor`() {
        val g = guide()
        val start = pose(0.7f, 5 * deg)
        g.start(start)
        val right = PanoramaGuide.toCamera(start, g.direction(1))
        val left = PanoramaGuide.toCamera(start, g.direction(-1))
        assertTrue(right[0] > 0 && right[2] > 0)
        assertTrue(left[0] < 0 && left[2] > 0)
    }

    @Test
    fun `hedefe dönünce açı sıfırlanıyor ve iki yöne de ilerlenebiliyor`() {
        val g = guide()
        g.start(pose(0f))
        assertEquals(listOf(1, -1), g.openTargets())
        val right = pose(g.stepRad)
        assertEquals(1, g.nearestTarget(right))
        assertTrue(g.angleTo(right, 1) < 1e-3f)
        g.markCaptured(1)
        g.markCaptured(-1)
        assertEquals(listOf(2, -2), g.openTargets())
        assertEquals(3, g.count)
    }

    @Test
    fun `kuzeyi geçerken hedefler süreklidir`() {
        val g = guide()
        g.start(pose(350 * deg))
        val next = pose(350 * deg + g.stepRad - 2 * PI.toFloat())
        assertTrue(g.angleTo(next, 1) < 1e-3f)
    }

    @Test
    fun `tam tur tamamlanınca hedef kalmıyor`() {
        val g = guide(0.5f)
        g.start(pose(0f))
        while (!g.complete) g.markCaptured(g.openTargets().first())
        assertEquals(g.slots, g.count)
        assertTrue(g.openTargets().isEmpty())
        assertEquals(null, g.nearestTarget(pose(0f)))
    }

    @Test
    fun `geri alma son kareyi, en son da planı siler`() {
        val g = guide()
        g.start(pose(0f))
        g.markCaptured(1)
        g.undo()
        assertEquals(listOf(1, -1), g.openTargets())
        g.undo()
        assertFalse(g.started)
    }

    @Test
    fun `yatıklık ölçümü`() {
        assertEquals(4 * deg, abs(PanoramaGuide.tilt(pose(1f, 0f, 4 * deg))), 1e-3f)
        assertEquals(0f, PanoramaGuide.tilt(pose(1f, 10 * deg)), 1e-3f)
    }
}
