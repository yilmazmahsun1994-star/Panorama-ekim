package com.pocopano.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Camera-view overlay inspired by an aircraft attitude indicator. */
class PanoramaGuideView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val circlePath = Path()
    private var rollDeg = 0f
    private var pitchDeg = 0f
    private var targetOffsetDeg: Float? = null
    private var centeredPercent: Int? = null
    private var targetStepDeg = 1f

    init {
        contentDescription = "Uçak tipi eğim ve panorama hizalama göstergesi"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setAttitude(roll: Float, pitch: Float) {
        if (abs(roll - rollDeg) < 0.1f && abs(pitch - pitchDeg) < 0.1f) return
        rollDeg = roll
        pitchDeg = pitch
        invalidate()
    }

    fun setTarget(offsetDeg: Float?, stepDeg: Float) {
        targetOffsetDeg = offsetDeg
        centeredPercent = offsetDeg?.let {
            (100f * (1f - abs(it) / stepDeg.coerceAtLeast(1f))).toInt().coerceIn(0, 100)
        }
        targetStepDeg = stepDeg.coerceAtLeast(1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) * 0.22f
        if (radius <= 0f) return
        val dp = density

        paint.color = 0xCCFFFFFF.toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f * dp
        canvas.drawCircle(cx, cy, radius, paint)

        drawBankScale(canvas, cx, cy, radius, dp)

        val save = canvas.save()
        circlePath.reset()
        circlePath.addCircle(cx, cy, radius - 2f * dp, Path.Direction.CW)
        canvas.clipPath(circlePath)
        canvas.rotate(-rollDeg, cx, cy)
        val pitchShift = (pitchDeg * 1.5f * dp).coerceIn(-radius * 0.65f, radius * 0.65f)
        canvas.translate(0f, pitchShift)
        paint.color = 0xCCFFFFFF.toInt()
        paint.strokeWidth = 1.4f * dp
        canvas.drawLine(cx - radius, cy, cx + radius, cy, paint)
        for (mark in -30..30 step 5) {
            if (mark == 0) continue
            val y = cy - mark * 1.5f * dp
            val halfWidth = if (mark % 10 == 0) 18f * dp else 9f * dp
            canvas.drawLine(cx - halfWidth, y, cx + halfWidth, y, paint)
        }
        canvas.restoreToCount(save)

        drawAircraft(canvas, cx, cy, dp)
        drawTarget(canvas, cx, cy, radius, dp)
    }

    private fun drawBankScale(canvas: Canvas, cx: Float, cy: Float, radius: Float, dp: Float) {
        paint.color = 0xE6FFFFFF.toInt()
        paint.strokeWidth = 1.5f * dp
        paint.style = Paint.Style.STROKE
        for (degree in -60..60 step 5) {
            val radians = Math.toRadians((degree - 90).toDouble())
            val length = when {
                degree % 30 == 0 -> 12f * dp
                degree % 10 == 0 -> 8f * dp
                else -> 4f * dp
            }
            val inner = radius - length
            canvas.drawLine(
                cx + cos(radians).toFloat() * inner,
                cy + sin(radians).toFloat() * inner,
                cx + cos(radians).toFloat() * radius,
                cy + sin(radians).toFloat() * radius,
                paint
            )
        }
        paint.style = Paint.Style.FILL
        val pointer = Path().apply {
            moveTo(cx, cy - radius + 3f * dp)
            lineTo(cx - 5f * dp, cy - radius + 12f * dp)
            lineTo(cx + 5f * dp, cy - radius + 12f * dp)
            close()
        }
        canvas.drawPath(pointer, paint)

        canvas.save()
        canvas.rotate(rollDeg, cx, cy)
        paint.strokeWidth = 3f * dp
        canvas.drawLine(cx, cy - radius - 2f * dp, cx, cy - radius + 6f * dp, paint)
        canvas.restore()
    }

    private fun drawAircraft(canvas: Canvas, cx: Float, cy: Float, dp: Float) {
        paint.color = 0xFFFFFFFF.toInt()
        paint.strokeWidth = 3f * dp
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(cx - 28f * dp, cy, cx - 6f * dp, cy, paint)
        canvas.drawLine(cx + 6f * dp, cy, cx + 28f * dp, cy, paint)
        paint.style = Paint.Style.STROKE
        canvas.drawCircle(cx, cy, 4f * dp, paint)
        paint.style = Paint.Style.FILL
        paint.strokeCap = Paint.Cap.BUTT
    }

    private fun drawTarget(canvas: Canvas, cx: Float, cy: Float, radius: Float, dp: Float) {
        val offset = targetOffsetDeg ?: return
        val x = cx + (offset / targetStepDeg).coerceIn(-1f, 1f) * radius * 0.72f
        paint.color = 0xA0FFC107.toInt()
        paint.strokeWidth = 1.5f * dp
        paint.style = Paint.Style.STROKE
        canvas.drawLine(cx, cy + radius * 0.48f, x, cy + radius * 0.48f, paint)
        paint.color = 0xFFFFC107.toInt()
        canvas.drawCircle(x, cy + radius * 0.48f, 7f * dp, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(x, cy + radius * 0.48f, 3f * dp, paint)

        paint.color = 0xFFFFFFFF.toInt()
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 11f * dp
        paint.typeface = android.graphics.Typeface.create(
            android.graphics.Typeface.DEFAULT,
            android.graphics.Typeface.BOLD
        )
        canvas.drawText("MERKEZ %${centeredPercent ?: 0}", cx, cy + radius * 0.82f, paint)
    }
}
