package app.panorama13mp

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/** Jiroskop + ivmeölçerden kameranın anlık yönünü ve dönüş hızını izler. */
class PoseTracker(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val gyro: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    // Oyun dönüş vektörü pusula kullanmaz: iç mekânda manyetik sapmadan etkilenmez
    private val rotation: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    /** Jiroskop yoksa otomatik yönlendirme güvenilir değildir; elle çekim kullanılır. */
    val available = gyro != null && rotation != null

    @Volatile
    var pose: Pose? = null
        private set

    /** rad/s */
    @Volatile
    var speed = 0f
        private set

    var onUpdate: (() -> Unit)? = null

    fun start() {
        if (!available) return
        manager.registerListener(this, rotation, SensorManager.SENSOR_DELAY_GAME)
        manager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        manager.unregisterListener(this)
        pose = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val v = e.values
            speed = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            return
        }
        val r = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(r, e.values)
        // Cihaz ekseni (x sağ, y yukarı, z ekrandan dışarı) -> arka kamera ekseni (x sağ, y aşağı, z ileri)
        for (i in 0 until 3) {
            r[3 * i + 1] = -r[3 * i + 1]
            r[3 * i + 2] = -r[3 * i + 2]
        }
        pose = r
        onUpdate?.invoke()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
