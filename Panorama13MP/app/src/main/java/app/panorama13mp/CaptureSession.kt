package app.panorama13mp

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Bir panoramanın kareleri + yönleri. Diskte tutulur: uygulama kapansa bile kareler kaybolmaz,
 * birleştirme sonradan yapılabilir.
 */
class CaptureSession private constructor(val dir: File) {
    data class Frame(val file: File, val pose: Pose?, val focalPerLongSide: Float, val width: Int, val height: Int)

    private val list = ArrayList<Frame>()
    val frames: List<Frame> get() = list
    private val crashMarker = File(dir, "attempt")

    fun nextFile() = File(dir, "kare_%02d_%d.jpg".format(list.size + 1, System.nanoTime() / 1_000_000))

    fun add(frame: Frame) {
        list.add(frame)
        save()
    }

    fun removeLast(): Frame? = list.removeLastOrNull()?.also {
        it.file.delete()
        save()
    }

    fun delete() {
        dir.deleteRecursively()
    }

    /** Önceki deneme uygulamanın çökmesiyle/öldürülmesiyle mi bitti? */
    val crashedBefore get() = crashMarker.exists()

    fun markAttempt(running: Boolean) {
        if (running) crashMarker.writeText("1") else crashMarker.delete()
    }

    private fun save() {
        val array = JSONArray()
        for (f in list) array.put(
            JSONObject()
                .put("file", f.file.name)
                .put("focal", f.focalPerLongSide.toDouble())
                .put("w", f.width).put("h", f.height)
                .put("pose", f.pose?.let { p -> JSONArray().also { a -> p.forEach { v -> a.put(v.toDouble()) } } } ?: JSONObject.NULL),
        )
        val tmp = File(dir, "meta.tmp")
        tmp.writeText(array.toString())
        tmp.renameTo(File(dir, META))
    }

    companion object {
        private const val META = "meta.json"

        private fun root(context: Context) = File(context.filesDir, "sessions")

        fun create(context: Context): CaptureSession {
            val dir = File(root(context), System.currentTimeMillis().toString())
            check(dir.mkdirs()) { "oturum klasörü açılamadı" }
            return CaptureSession(dir)
        }

        fun load(dir: File): CaptureSession? = runCatching {
            val array = JSONArray(File(dir, META).readText())
            CaptureSession(dir).apply {
                for (i in 0 until array.length()) {
                    val o = array.getJSONObject(i)
                    val file = File(dir, o.getString("file"))
                    if (!file.exists()) continue
                    val pose = o.optJSONArray("pose")?.let { a -> FloatArray(9) { a.getDouble(it).toFloat() } }
                    list.add(Frame(file, pose, o.getDouble("focal").toFloat(), o.getInt("w"), o.getInt("h")))
                }
            }
        }.getOrNull()

        /** Birleştirilmeden kalmış en yeni oturum; işe yaramayan kalıntıları temizler. */
        fun pending(context: Context): CaptureSession? {
            val dirs = root(context).listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }
            var found: CaptureSession? = null
            for (d in dirs) {
                val s = load(d)
                if (found == null && s != null && s.frames.size >= 2) found = s else d.deleteRecursively()
            }
            return found
        }

        /** JPEG'in EXIF yönü uygulanmış gerçek boyutu (dosyanın kendisinden okunur). */
        fun uprightSize(file: File): Size {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, o)
            val swapped = ExifInterface(file).rotationDegrees % 180 != 0
            return if (swapped) Size(o.outHeight, o.outWidth) else Size(o.outWidth, o.outHeight)
        }
    }
}
