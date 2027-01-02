package app.panorama13mp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/**
 * Kamera -> dünya dönüşü, satır öncelikli 3x3.
 * Dünya: x doğu, y kuzey, z yukarı. Kamera: x sağ, y aşağı, z ileri. C++ motoruyla aynı düzen.
 */
typealias Pose = FloatArray

/** Çekim planı: karelerin hangi yönlere bakılarak çekileceğini belirler. Android'e bağımlı değildir. */
class PanoramaGuide(private val focalPerLongSide: Float, private val overlap: Float) {
    private val captured = ArrayList<Int>()
    private var baseAzimuth = 0f

    var started = false
        private set
    var elevation = 0f
        private set
    var landscape = false
        private set

    /** Tam turu kapatmak için gereken kare sayısı. */
    var slots = 0
        private set
    var stepRad = 0f
        private set

    val count get() = captured.size
    val complete get() = started && captured.size >= slots
    val capturedIndices: List<Int> get() = captured

    /** İlk karenin yönü bütün planı belirler. */
    fun start(pose: Pose) {
        val f = forward(pose)
        baseAzimuth = atan2(f[0], f[1])
        elevation = asin(f[2].coerceIn(-1f, 1f))
        landscape = isLandscape(pose)
        val step = horizontalFov(focalPerLongSide, landscape) * (1 - overlap)
        slots = ceil(2 * PI / step - 1e-4).toInt()
        stepRad = (2 * PI / slots).toFloat() // son kare ilkiyle aynı oranda örtüşsün
        captured.clear()
        captured.add(0)
        started = true
    }

    /** Sıradaki kare sağa da sola da eklenebilir. */
    fun openTargets(): List<Int> {
        if (!started || complete) return emptyList()
        val right = captured.max() + 1
        val left = captured.min() - 1
        return if (slots - captured.size == 1) listOf(right) else listOf(right, left)
    }

    fun direction(index: Int): FloatArray {
        val a = baseAzimuth + index * stepRad
        val c = cos(elevation)
        return floatArrayOf(c * sin(a), c * cos(a), sin(elevation))
    }

    fun angleTo(pose: Pose, index: Int): Float {
        val d = direction(index)
        val f = forward(pose)
        return acos((d[0] * f[0] + d[1] * f[1] + d[2] * f[2]).coerceIn(-1f, 1f))
    }

    fun nearestTarget(pose: Pose): Int? = openTargets().minByOrNull { angleTo(pose, it) }

    fun markCaptured(index: Int) {
        if (index !in captured) captured.add(index)
    }

    /** Son kareyi geri alır; hiç kare kalmazsa plan sıfırlanır. */
    fun undo() {
        captured.removeLastOrNull()
        if (captured.isEmpty()) started = false
    }

    fun reset() {
        captured.clear()
        started = false
    }

    companion object {
        fun forward(p: Pose) = floatArrayOf(p[2], p[5], p[8])

        /** Telefon yan mı tutuluyor? (kameranın x ekseni dikeye yakınsa) */
        fun isLandscape(p: Pose) = abs(p[6]) > 0.7071f

        /** Ufka göre yana yatıklık (radyan); tutuş yönünden bağımsız. */
        fun tilt(p: Pose): Float {
            val z = if (isLandscape(p)) p[7] else p[6]
            return asin(z.coerceIn(-1f, 1f))
        }

        /** 4:3 karenin, tutuş yönüne göre yatay görüş açısı (radyan). */
        fun horizontalFov(focalPerLongSide: Float, landscape: Boolean): Float =
            2 * atan((if (landscape) 0.5f else 0.375f) / focalPerLongSide)

        /** Dünya yönünü kamera eksenlerine çevirir. */
        fun toCamera(p: Pose, d: FloatArray) = floatArrayOf(
            p[0] * d[0] + p[3] * d[1] + p[6] * d[2],
            p[1] * d[0] + p[4] * d[1] + p[7] * d[2],
            p[2] * d[0] + p[5] * d[1] + p[8] * d[2],
        )
    }
}
