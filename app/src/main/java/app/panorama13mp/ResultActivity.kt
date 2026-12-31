package app.panorama13mp

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.ImageDecoder
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.panorama13mp.databinding.ActivityResultBinding
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Birleştirme ilerlemesi ve tam çözünürlükte yakınlaştırılabilen sonuç. */
class ResultActivity : AppCompatActivity() {
    private lateinit var ui: ActivityResultBinding
    private var shown: PanoramaResult? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ui = ActivityResultBinding.inflate(layoutInflater)
        setContentView(ui.root)
        val panelBottom = ui.panel.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            ui.panel.updatePadding(bottom = panelBottom + bars.bottom)
            insets
        }
        ui.cancel.setOnClickListener {
            StitchJob.cancelRequested = true
            ui.cancel.isEnabled = false
        }
        ui.errorBack.setOnClickListener { backToCamera() }
        ui.again.setOnClickListener { backToCamera() }
        ui.toggleDetails.setOnClickListener { ui.detailsScroll.isVisible = !ui.detailsScroll.isVisible }
        onBackPressedDispatcher.addCallback(this) {
            // Birleştirme sürerken geri: iş arka planda devam eder
            if (StitchJob.state.value is StitchState.Running) moveTaskToBack(true) else backToCamera()
        }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { StitchJob.state.collect(::render) } }
    }

    override fun onStart() {
        super.onStart()
        visible = true
    }

    override fun onStop() {
        super.onStop()
        visible = false
    }

    private fun backToCamera() {
        StitchJob.state.value = StitchState.Idle
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }

    private fun render(state: StitchState) {
        ui.progressBox.isVisible = state is StitchState.Running
        ui.errorBox.isVisible = state is StitchState.Failed
        ui.panel.isVisible = state is StitchState.Done
        ui.image.isVisible = state is StitchState.Done
        when (state) {
            is StitchState.Idle -> if (!isFinishing) backToCamera()
            is StitchState.Running -> showProgress(state)
            is StitchState.Done -> showResult(state.result)
            is StitchState.Failed -> showError(state)
        }
    }

    private fun showProgress(s: StitchState.Running) {
        val start = STAGE_START[s.stage]
        val total = start + (STAGE_START[s.stage + 1] - start) * s.fraction.coerceIn(0f, 1f)
        ui.percent.text = getString(R.string.percent, (total * 100).roundToInt())
        ui.bar.setProgressCompat((total * 1000).roundToInt(), true)
        ui.stage.text = resources.getStringArray(R.array.stages)[s.stage]
        ui.frames.text = getString(R.string.progress_frames, s.frames)
    }

    private fun showError(s: StitchState.Failed) {
        if (s.code == StitchException.CANCELLED) {
            backToCamera()
            return
        }
        ui.errorText.text = when (s.code) {
            StitchException.NOT_ENOUGH_OVERLAP -> getString(R.string.error_overlap)
            StitchException.ALIGN_FAILED -> getString(R.string.error_align)
            StitchException.STORAGE -> getString(R.string.error_storage)
            StitchException.MEMORY -> getString(R.string.error_memory)
            StitchException.READ_FAILED -> getString(R.string.error_read)
            else -> getString(R.string.error_other, s.detail)
        }
        val session = CaptureSession.load(File(s.sessionDir))
        ui.retry.isVisible = session != null
        ui.retry.setOnClickListener { session?.let { StitchService.start(this, it) } }
    }

    private fun showResult(r: PanoramaResult) {
        if (shown === r) return
        shown = r
        showImage(r)
        val o = r.output
        val size = getString(R.string.value_size, int(o.width), int(o.height), num(o.width.toDouble() * o.height / 1e6))
        ui.headline.text = size
        ui.details.removeAllViews()
        row(R.string.row_size, size)
        row(R.string.row_sources, sources(o))
        row(
            R.string.row_scale,
            if (o.scaleRatio > 0.999f) getString(R.string.value_scale_full)
            else getString(R.string.value_scale_reduced, num(o.scaleRatio * 100.0)),
        )
        row(
            R.string.row_span,
            if (o.full360) getString(R.string.value_span_full) else getString(R.string.value_span, o.spanDegrees.roundToInt()),
        )
        row(
            R.string.row_file,
            if (r.heicFellBack) getString(R.string.value_file_fallback, num(r.fileBytes / 1e6))
            else getString(R.string.value_file, num(r.fileBytes / 1e6), if (r.mime == StitchPipeline.MIME_HEIC) "HEIC" else "JPEG"),
        )
        row(
            R.string.row_alignment,
            if (o.dropped.isEmpty()) getString(R.string.value_alignment, o.placedByImage.size, o.placedBySensor.size)
            else getString(R.string.value_alignment_dropped, o.placedByImage.size, o.placedBySensor.size, o.dropped.size),
        )
        if (o.placedByImage.isNotEmpty()) {
            row(
                R.string.row_shift,
                getString(if (o.worstShift < VISIBLE_SHIFT) R.string.value_shift else R.string.value_shift_large, num(o.worstShift.toDouble())),
            )
            row(R.string.row_lens, getString(R.string.value_lens, "%,.2f".format(TR, abs(o.lens) * 100)))
        }
        row(R.string.row_time, getString(R.string.value_seconds, num(r.totalMs / 1000.0)))
        val s = o.stageMs.map { num(it / 1000.0) }
        row(R.string.row_steps, getString(R.string.value_steps, s[0], s[1], s[2], s[3], s[4], num(r.encodeMs / 1000.0)))
        row(
            R.string.row_gpu,
            when {
                o.gpuMegapixels > 0 -> getString(R.string.value_gpu, o.gpuName, num(o.gpuMegapixels.toDouble()), num(o.gpuMegapixels / o.gpuMs * 1000.0)) +
                    if (o.gpuNote.isEmpty()) "" else "\n${o.gpuNote}"
                o.gpuName.isEmpty() && o.gpuNote.isEmpty() -> getString(R.string.value_gpu_disabled)
                else -> getString(R.string.value_gpu_off, o.gpuNote.ifEmpty { o.gpuName })
            },
        )
        row(R.string.row_cpu, getString(R.string.value_cpu, o.cores, num(o.cpuMegapixels.toDouble())))
        row(R.string.row_ram, getString(R.string.value_ram, num(r.budgetBytes / 1e9)))

        ui.share.setOnClickListener {
            val send = Intent(Intent.ACTION_SEND).setType(r.mime).putExtra(Intent.EXTRA_STREAM, r.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, null))
        }
        ui.open.setOnClickListener {
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(r.uri, r.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(view)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.no_viewer, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showImage(r: PanoramaResult) {
        ui.image.setMinimumTileDpi(240)
        ui.image.setDoubleTapZoomScale(1f) // çift dokunuş: gerçek piksel boyutu
        ui.image.maxScale = 4f
        ui.image.setOnImageEventListener(object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
            override fun onImageLoadError(e: Exception) = showReduced(r) // bölgesel çözülemeyen biçim
        })
        ui.image.setImage(ImageSource.uri(r.uri))
    }

    /** Yalnızca ekranda gösterim için küçültür; kaydedilen dosyaya dokunmaz. */
    private fun showReduced(r: PanoramaResult) {
        ui.image.setOnImageEventListener(null)
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, r.uri)) { d, info, _ ->
                        d.setTargetSampleSize(max(1, max(info.size.width, info.size.height) / 4096))
                        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }.getOrNull()
            }
            if (bitmap != null) ui.image.setImage(ImageSource.bitmap(bitmap))
        }
    }

    private fun sources(o: StitchOutput): String {
        val n = o.frameSizes.size / 2
        val w = o.frameSizes[0]
        val h = o.frameSizes[1]
        val same = (0 until n).all { o.frameSizes[2 * it] == w && o.frameSizes[2 * it + 1] == h }
        return if (same) getString(R.string.value_sources, n, w, h) else getString(R.string.value_sources_mixed, n)
    }

    private fun row(label: Int, value: String) {
        val v = LayoutInflater.from(this).inflate(R.layout.row_detail, ui.details, false)
        v.findViewById<TextView>(R.id.label).setText(label)
        v.findViewById<TextView>(R.id.value).text = value
        ui.details.addView(v)
    }

    private fun num(v: Double) = "%,.1f".format(TR, v)
    private fun int(v: Int) = "%,d".format(TR, v)

    companion object {
        @Volatile
        var visible = false
        private val TR: Locale = Locale.forLanguageTag("tr")

        /** Tam çözünürlükte bu kadar px'i aşan kayma ek yerinde gözle görülebilir. */
        private const val VISIBLE_SHIFT = 6f

        /** Adımların toplam ilerleme çubuğundaki başlangıçları. */
        private val STAGE_START = floatArrayOf(0f, 0.18f, 0.26f, 0.30f, 0.42f, 0.88f, 1f)
    }
}
