package app.panorama13mp

/** C++ birleştirme motoruna (app/src/main/cpp) açılan kapı. */
object NativeEngine {
    init {
        System.loadLibrary("panoengine")
    }

    fun interface Listener {
        /** Çağrıyı başlatan iş parçacığında çalışır; false dönerse işlem iptal edilir. */
        fun onProgress(stage: Int, fraction: Float): Boolean
    }

    /** Kareyi önceden çözümler. [keepFull] true ise çözülmüş 13 MP kare de RAM'de tutulur (~50 MB). */
    external fun analyze(path: String, keepFull: Boolean)

    /** RAM'deki tam boy kareleri bırakır; hesaplanmış özellikler kalır. */
    external fun trimMemory()

    external fun clearAnalyses()

    external fun stitch(
        paths: Array<String>,
        focals: FloatArray,
        poses: FloatArray,
        hasPose: BooleanArray,
        autoCrop: Boolean,
        useGpu: Boolean,
        memoryBudget: Long,
        spillPath: String,
        listener: Listener?,
    ): StitchOutput

    external fun writeJpeg(handle: Long, fd: Int, quality: Int, app1: ByteArray?, listener: Listener?)

    external fun fillI420(handle: Long, out: ByteArray)

    external fun release(handle: Long)
}

/** Motorun sonucu. Görüntünün kendisi C++ tarafında [handle] ile durur. */
class StitchOutput(
    @JvmField val handle: Long,
    @JvmField val width: Int,
    @JvmField val height: Int,
    @JvmField val spanDegrees: Float,
    @JvmField val full360: Boolean,
    /** 1.0 = kaynak karenin her pikseli panoramada bir piksel */
    @JvmField val scaleRatio: Float,
    /** w0, h0, w1, h1, ... kaynak karelerin gerçekten okunan boyutları */
    @JvmField val frameSizes: IntArray,
    @JvmField val placedByImage: IntArray,
    @JvmField val placedBySensor: IntArray,
    @JvmField val dropped: IntArray,
    @JvmField val stageMs: FloatArray,
    private val numbers: FloatArray,
    @JvmField val gpuName: String,
    @JvmField val gpuNote: String,
) {
    val cores get() = numbers[0].toInt()
    val workers get() = numbers[1].toInt()
    val gpuMegapixels get() = numbers[2]
    val gpuMs get() = numbers[3]
    val cpuMegapixels get() = numbers[4]
    val cpuMs get() = numbers[5]
    val canvasInRam get() = numbers[6] != 0f

    /** Hizalamadan sonra en kötü ek yerinde kalan kayma (tam çözünürlükte px). Telefon kaydırıldıysa büyür. */
    val worstShift get() = numbers[7]

    /** Karelerden ölçülüp düzeltilen mercek bozulması: köşede oran, eksi = fıçı */
    val lens get() = numbers[8]
}

class StitchException(@JvmField val code: Int, message: String) : Exception(message) {
    companion object {
        const val CANCELLED = 1
        const val READ_FAILED = 2
        const val NOT_ENOUGH_OVERLAP = 3
        const val ALIGN_FAILED = 4
        const val STORAGE = 5
        const val MEMORY = 6
    }
}
