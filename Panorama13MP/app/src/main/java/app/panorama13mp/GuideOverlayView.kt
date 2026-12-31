package app.panorama13mp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** Önizlemenin üstüne hedef noktalarını, nişangâhı, ufuk çizgisini ve tur halkasını çizer. */
class GuideOverlayView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var guide: PanoramaGuide? = null
    var pose: Pose? = null
    var focalPerLongSide = CameraController.DEFAULT_FOCAL

    /** 0..1: hedefte sabit tutma ilerlemesi */
    var hold = 0f
    var capturing = false

    private val dp = resources.displayMetrics.density
    private val amber = context.getColor(R.color.accent)
    private val green = context.getColor(R.color.ok)
    private val white = 0xF2FFFFFF.toInt()
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val g = guide ?: return
        val p = pose ?: return
        val cx = width / 2f
        val cy = height / 2f
        drawLevel(c, p, cx, cy)
        if (g.started) {
            for (index in g.openTargets()) drawTarget(c, g, p, index, cx, cy)
            drawTurnRing(c, g, p)
        }
        drawReticle(c, cx, cy)
    }

    private fun drawReticle(c: Canvas, cx: Float, cy: Float) {
        val r = 30 * dp
        stroke.strokeWidth = 5 * dp
        stroke.color = 0x66000000
        c.drawCircle(cx, cy, r, stroke)
        stroke.strokeWidth = 2.5f * dp
        stroke.color = if (capturing) green else white
        c.drawCircle(cx, cy, r, stroke)
        if (hold > 0 && !capturing) {
            stroke.strokeWidth = 5 * dp
            stroke.color = green
            box.set(cx - r, cy - r, cx + r, cy + r)
            c.drawArc(box, -90f, 360 * hold, false, stroke)
        }
    }

    private fun drawLevel(c: Canvas, p: Pose, cx: Float, cy: Float) {
        val tilt = PanoramaGuide.tilt(p)
        val level = kotlin.math.abs(tilt) < 1.5f * PI.toFloat() / 180
        val base = if (PanoramaGuide.isLandscape(p)) PI.toFloat() / 2 else 0f
        val a = base + tilt
        stroke.strokeWidth = 2 * dp
        stroke.color = if (level) green else white
        for (side in intArrayOf(-1, 1)) {
            val dx = cos(a) * side
            val dy = sin(a) * side
            c.drawLine(cx + dx * 48 * dp, cy + dy * 48 * dp, cx + dx * 84 * dp, cy + dy * 84 * dp, stroke)
        }
    }

    private fun drawTarget(c: Canvas, g: PanoramaGuide, p: Pose, index: Int, cx: Float, cy: Float) {
        val d = PanoramaGuide.toCamera(p, g.direction(index))
        val f = focalPerLongSide * maxOf(width, height)
        val x = cx + f * d[0] / d[2]
        val y = cy + f * d[1] / d[2]
        val margin = 26 * dp
        if (d[2] > 0.1f && x in margin..(width - margin) && y in margin..(height - margin)) {
            fill.color = 0x59000000
            c.drawCircle(x, y, 23 * dp, fill)
            fill.color = amber
            c.drawCircle(x, y, 18 * dp, fill)
            return
        }
        // Görüş alanı dışında: kenarda yön oku
        var dx = d[0]
        var dy = d[1]
        if (d[2] <= 0.1f && hypot(dx, dy) < 1e-3f) dx = 1f
        val n = hypot(dx, dy).coerceAtLeast(1e-6f)
        dx /= n
        dy /= n
        val k = min((width / 2f - margin) / kotlin.math.abs(dx).coerceAtLeast(1e-3f), (height / 2f - margin) / kotlin.math.abs(dy).coerceAtLeast(1e-3f))
        val ex = cx + dx * k
        val ey = cy + dy * k
        val angle = atan2(dy, dx)
        val s = 15 * dp
        path.rewind()
        path.moveTo(ex + cos(angle) * s, ey + sin(angle) * s)
        path.lineTo(ex + cos(angle + 2.4f) * s, ey + sin(angle + 2.4f) * s)
        path.lineTo(ex + cos(angle - 2.4f) * s, ey + sin(angle - 2.4f) * s)
        path.close()
        fill.color = 0x59000000
        c.drawCircle(ex, ey, 23 * dp, fill)
        fill.color = amber
        c.drawPath(path, fill)
    }

    /** Tam turun hangi dilimleri çekildi? Yukarı = şu an bakılan yön. */
    private fun drawTurnRing(c: Canvas, g: PanoramaGuide, p: Pose) {
        val r = 24 * dp
        val cx = width - r - 16 * dp
        val cy = r + 16 * dp
        val f = PanoramaGuide.forward(p)
        val heading = atan2(f[0], f[1])
        fill.color = 0x73000000
        c.drawCircle(cx, cy, r + 8 * dp, fill)
        box.set(cx - r, cy - r, cx + r, cy + r)
        val slice = 360f / g.slots
        stroke.strokeWidth = 5 * dp
        stroke.strokeCap = Paint.Cap.BUTT
        for (i in 0 until g.slots) {
            val dir = g.direction(i)
            val a = Math.toDegrees((atan2(dir[0], dir[1]) - heading).toDouble()).toFloat() - 90
            val taken = g.capturedIndices.any { Math.floorMod(it, g.slots) == i }
            stroke.color = if (taken) green else 0x59FFFFFF
            c.drawArc(box, a - slice / 2 + 1.5f, slice - 3f, false, stroke)
        }
        stroke.strokeCap = Paint.Cap.ROUND
        fill.color = white
        c.drawCircle(cx, cy - r + 11 * dp, 2.5f * dp, fill)
    }
}
