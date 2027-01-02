package app.panorama13mp

import android.content.Context
import android.graphics.ImageFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.heifwriter.HeifWriter
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PanoramaResult(
    val uri: Uri,
    val mime: String,
    val fileBytes: Long,
    val output: StitchOutput,
    val encodeMs: Long,
    val totalMs: Long,
    val budgetBytes: Long,
    val heicFellBack: Boolean,
)

sealed interface StitchState {
    data object Idle : StitchState
    data class Running(val stage: Int, val fraction: Float, val frames: Int) : StitchState
    data class Done(val result: PanoramaResult) : StitchState
    data class Failed(val code: Int, val detail: String, val sessionDir: String) : StitchState
}

/** Servis ile ekran arasındaki ortak durum. */
object StitchJob {
    val state = MutableStateFlow<StitchState>(StitchState.Idle)

    @Volatile
    var cancelRequested = false
}

/** Karelerden galerideki dosyaya kadar bütün iş. Çağıran iş parçacığında eşzamanlı çalışır. */
class StitchPipeline(private val context: Context, private val session: CaptureSession) {
    private val settings = Settings(context)
    private val frames = session.frames
    private val spill = File(context.cacheDir, "canvas.raw")
    private var budget = 0L

    private val listener = NativeEngine.Listener { stage, fraction ->
        StitchJob.state.value = StitchState.Running(stage, fraction, frames.size)
        !StitchJob.cancelRequested
    }

    fun run(): PanoramaResult {
        val t0 = SystemClock.elapsedRealtime()
        AnalysisQueue.awaitIdle() // son karenin arka plan çözümlemesi sürüyor olabilir
        // Önceki deneme uygulamayı düşürdüyse (bellek, GPU sürücüsü) temkinli ayarlarla dene
        val careful = session.crashedBefore || !settings.turbo
        session.markAttempt(true)
        try {
            val out = try {
                stitch(turbo = !careful)
            } catch (e: StitchException) {
                if (e.code != StitchException.MEMORY || careful) throw e
                Log.w(TAG, "bellek yetmedi, küçük bütçeyle yeniden deneniyor", e)
                NativeEngine.clearAnalyses()
                stitch(turbo = false)
            }
            try {
                return save(out, t0)
            } finally {
                NativeEngine.release(out.handle)
            }
        } finally {
            session.markAttempt(false)
            NativeEngine.clearAnalyses()
        }
    }

    private fun stitch(turbo: Boolean): StitchOutput {
        budget = DevicePower.memoryBudget(context, turbo)
        return NativeEngine.stitch(
            paths = Array(frames.size) { frames[it].file.path },
            focals = FloatArray(frames.size) { frames[it].focalPerLongSide },
            poses = FloatArray(frames.size * 9) { frames[it / 9].pose?.get(it % 9) ?: 0f },
            hasPose = BooleanArray(frames.size) { frames[it].pose != null },
            autoCrop = settings.autoCrop,
            useGpu = turbo,
            memoryBudget = budget,
            spillPath = spill.path,
            listener = listener,
        )
    }

    private fun save(out: StitchOutput, t0: Long): PanoramaResult {
        val t1 = SystemClock.elapsedRealtime()
        val first = frames.first().file
        val takenAt = runCatching { ExifBlock.takenAt(ExifInterface(first)) }.getOrNull() ?: System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(takenAt))
        val exif = ExifBlock.build(context, out.width, out.height, first)
        listener.onProgress(ENCODE, 0f)

        var fellBack = false
        var uri: Uri? = null
        if (settings.heic) {
            uri = try {
                Gallery.write(context, "PANO_$stamp.heic", MIME_HEIC, Gallery.FOLDER, takenAt) { writeHeic(out, it, exif) }
            } catch (t: Throwable) { // kodlayıcı yok, sürücü hatası veya Java yığını yetersiz: JPEG her zaman çalışır
                Log.w(TAG, "HEIC yazılamadı, JPEG'e geçiliyor", t)
                fellBack = true
                null
            }
        }
        val mime = if (uri != null) MIME_HEIC else MIME_JPEG
        val saved = uri ?: Gallery.write(context, "PANO_$stamp.jpg", MIME_JPEG, Gallery.FOLDER, takenAt) {
            NativeEngine.writeJpeg(out.handle, it.fd, JPEG_QUALITY, exif, listener)
        }
        val t2 = SystemClock.elapsedRealtime()
        if (settings.keepFrames) Gallery.copyFrames(context, frames.map { it.file }, stamp, takenAt)
        return PanoramaResult(saved, mime, Gallery.size(context, saved), out, t2 - t1, t2 - t0, budget, fellBack)
    }

    private fun writeHeic(out: StitchOutput, pfd: ParcelFileDescriptor, exif: ByteArray?) {
        val yuv = ByteArray(Math.toIntExact(out.width.toLong() * out.height * 3 / 2))
        NativeEngine.fillI420(out.handle, yuv)
        listener.onProgress(ENCODE, 0.3f)
        // Tampon modu: bitmap modu görüntüyü tek GPU dokusuna sığdırmak zorundadır, geniş panorama sığmaz
        val writer = HeifWriter.Builder(pfd.fileDescriptor, out.width, out.height, HeifWriter.INPUT_MODE_BUFFER)
            .setQuality(HEIC_QUALITY)
            .build()
        writer.use {
            it.start()
            it.addYuvBuffer(ImageFormat.YUV_420_888, yuv)
            if (exif != null) it.addExifData(0, exif, 4, exif.size - 4) // işaretçi ve uzunluk atlanır
            it.stop(120_000)
        }
    }

    companion object {
        private const val TAG = "StitchPipeline"
        const val ENCODE = 5
        const val JPEG_QUALITY = 95
        const val HEIC_QUALITY = 92
        const val MIME_JPEG = "image/jpeg"
        const val MIME_HEIC = "image/heic"
    }
}
