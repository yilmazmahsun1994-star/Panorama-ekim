package com.pocopano.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.TextureView
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.pocopano.camera.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), Camera2Controller.Listener {

    private companion object {
        const val TAG = "MainActivity"
        const val MIN_CAPTURE_INTERVAL_MS = 650L
        const val MAX_FRAMES = 20
        const val MAX_TILT_DEG = 10f

        /** Otomatik çekim adımı, yatay görüş açısının bu oranıdır (kalanı örtüşme). */
        const val STEP_FRACTION = 0.55f
    }

    private enum class State { IDLE, RECORDING, STITCHING }

    private lateinit var binding: ActivityMainBinding
    private lateinit var camera: Camera2Controller
    private lateinit var sensorTracker: SensorTracker
    private val engine = PanoramaEngine()

    // Aşağıdaki durumun tamamına yalnızca ana iş parçacığından erişilir.
    private var state = State.IDLE
    private val capturedFrames = ArrayList<CapturedFrame>()
    /** Her yeni çekimde artar; önceki çekimden geç gelen kareler böylece ayıklanır. */
    private var panoramaToken = 0
    private var pendingCaptures = 0
    private var lastCaptureMs = 0L
    private var lastGuide = ""
    private var preferHeic = true
    private var frameSize: Size? = null
    private var focalNormalized = CylinderGeometry.DEFAULT_FOCAL_NORMALIZED
    private var stepAngleDeg = 27f

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) openCameraIfReady() else toast("Kamera izni gerekli.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // targetSdk 35 ile Android 15 uygulamayı sistem çubuklarının altına çizer.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        val cores = Runtime.getRuntime().availableProcessors()
        binding.tvHardwareStats.text = "RAM Havuzu: $maxHeapMb MB • CPU: $cores Çekirdek • GPU: GLES 3"

        sensorTracker = SensorTracker(this, ::onPose)
        camera = Camera2Controller(this, { sensorTracker.currentYawDeg }, this)

        binding.previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) = openCameraIfReady()
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                camera.close()
                return true
            }
        }

        binding.tvFormatToggle.setOnClickListener {
            preferHeic = !preferHeic
            binding.tvFormatToggle.text = if (preferHeic) {
                "Çıktı Formatı: HEIC (Yüksek Kalite)"
            } else {
                "Çıktı Formatı: JPEG (98%)"
            }
        }
        binding.btnCapture.setOnClickListener {
            when (state) {
                State.IDLE -> startPanorama()
                State.RECORDING -> captureFrame()
                State.STITCHING -> Unit
            }
        }
        binding.btnCancel.setOnClickListener { resetPanorama() }
        binding.btnFinish.setOnClickListener { finishAndStitch() }

        updateUi()
        if (!hasCameraPermission()) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        sensorTracker.start()
        openCameraIfReady()
    }

    override fun onPause() {
        super.onPause()
        sensorTracker.stop()
        camera.close()
        // Çekilen kareler saklanır; kullanıcı dönünce birleştirebilir ya da baştan başlayabilir.
        if (state == State.RECORDING) stopRecording()
    }

    override fun onDestroy() {
        super.onDestroy()
        camera.release()
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** İzin, ekran ve önizleme yüzeyi hangi sırayla hazır olursa olsun güvenle çağrılabilir. */
    private fun openCameraIfReady() {
        val texture = binding.previewView.surfaceTexture ?: return
        if (hasCameraPermission() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            camera.open(texture)
        }
    }

    // --- Camera2Controller.Listener (kamera iş parçacığından gelir) ---

    override fun onCameraReady(size: Size, focalNormalized: Float) = runOnUiThread {
        frameSize = size
        this.focalNormalized = focalNormalized
        val fovDeg = Math.toDegrees(2 * atan(0.5 / focalNormalized)).toFloat()
        stepAngleDeg = fovDeg * STEP_FRACTION
        val mp = size.width.toLong() * size.height / 1_000_000.0
        binding.tvResolution.text =
            "Kare: ${size.height}×${size.width} (${"%.1f".format(mp)} MP) • Görüş: ${fovDeg.roundToInt()}°"
    }

    override fun onFrameCaptured(token: Int, jpeg: ByteArray, yawDeg: Float?) = runOnUiThread {
        if (token != panoramaToken) return@runOnUiThread
        pendingCaptures--
        capturedFrames += CapturedFrame(jpeg, yawDeg)
        yawDeg?.let { sensorTracker.coverage.markCaptured(it) }
        updateUi()
    }

    override fun onCaptureFailed(token: Int) = runOnUiThread {
        if (token != panoramaToken) return@runOnUiThread
        pendingCaptures--
        // Çekilemeyen açı kapsanmış sayılmasın; otomatik çekim orayı yeniden denesin.
        sensorTracker.coverage.resetTo(capturedFrames.mapNotNull { it.yawDeg })
        toast("Kare yakalanamadı, tekrar deneyin.")
        // İlk kare yoksa otomatik çekimin referans açısı da yoktur; başlangıca dön.
        if (state == State.RECORDING && capturedFrames.isEmpty() && pendingCaptures == 0) resetPanorama()
    }

    override fun onError(message: String) = runOnUiThread { toast(message) }

    // --- Çekim akışı ---

    private fun onPose(pose: CameraPose) {
        binding.panoramaGuide.setAttitude(pose.rollDeg, pose.pitchDeg)
        if (state != State.RECORDING) {
            binding.panoramaGuide.setTarget(null, stepAngleDeg)
            return
        }
        val outside = sensorTracker.coverage.outsideDeg()
        binding.panoramaGuide.setTarget(
            sensorTracker.coverage.nextTargetOffsetDeg(
                stepAngleDeg,
                sensorTracker.coverage.directionOfTravel
            ),
            stepAngleDeg
        )
        val tilted = abs(pose.pitchDeg) > MAX_TILT_DEG || abs(pose.rollDeg) > MAX_TILT_DEG
        val guide = when {
            sensorTracker.coverage.sweepDeg() + stepAngleDeg > 360f -> "Tam tur tamamlandı. Birleştir'e dokunun."
            capturedFrames.size + pendingCaptures >= MAX_FRAMES -> "En fazla kareye ulaşıldı. Birleştir'e dokunun."
            else -> {
                if (abs(outside) >= stepAngleDeg &&
                    SystemClock.elapsedRealtime() - lastCaptureMs > MIN_CAPTURE_INTERVAL_MS
                ) {
                    captureFrame()
                }
                "Yavaşça sağa veya sola çevirin • ${abs(outside).roundToInt()}° / ${stepAngleDeg.roundToInt()}°" +
                    if (tilted) " (Düz tutun!)" else ""
            }
        }
        // Saniyede ~50 sensör olayı gelir; metin değişmediyse ekranı yeniden ölçtürme.
        if (guide != lastGuide) {
            lastGuide = guide
            binding.tvGuideStatus.text = guide
        }
    }

    private fun startPanorama() {
        if (!hasCameraPermission()) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (frameSize == null) {
            toast("Kamera henüz hazır değil.")
            return
        }
        clearFrames()
        state = State.RECORDING
        lastGuide = ""
        camera.setLocked(true)
        updateUi()
        binding.tvGuideStatus.text = if (sensorTracker.isAvailable) {
            "İlk kare çekiliyor... Sonra yavaşça yana çevirin."
        } else {
            "Dönüş sensörü yok: çevirdikçe EK KARE ÇEK'e dokunun."
        }
        captureFrame()
    }

    private fun captureFrame() {
        if (capturedFrames.size + pendingCaptures >= MAX_FRAMES) return
        lastCaptureMs = SystemClock.elapsedRealtime()
        pendingCaptures++
        sensorTracker.currentYawDeg?.let { sensorTracker.coverage.markCaptured(it) }
        camera.capture(panoramaToken)
    }

    private fun clearFrames() {
        panoramaToken++
        pendingCaptures = 0
        capturedFrames.clear()
        sensorTracker.coverage.resetTo(emptyList())
    }

    private fun stopRecording() {
        state = State.IDLE
        binding.panoramaGuide.setTarget(null, stepAngleDeg)
        camera.setLocked(false)
        updateUi()
    }

    private fun resetPanorama() {
        clearFrames()
        stopRecording()
    }

    private fun finishAndStitch() {
        if (state == State.STITCHING) return
        state = State.STITCHING
        updateUi()
        showProgress(0, "Son kare bekleniyor...")

        lifecycleScope.launch {
            var done = false
            try {
                // "Birleştir"e basıldığında hâlâ işlenen son kare kaybolmasın.
                withTimeoutOrNull(3_000) { while (pendingCaptures > 0) delay(50) }
                val message = stitchAndSave(capturedFrames.toList())
                toast(message)
                done = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "Bellek yetersiz", e)
                toast("Bellek yetersiz. Daha az kareyle tekrar deneyin.")
            } catch (e: Exception) {
                Log.e(TAG, "Birleştirme hatası", e)
                toast("Birleştirme hatası: ${e.message}")
            }
            // Hata olduysa kareler korunur; kullanıcı yeniden deneyebilir.
            if (done) resetPanorama() else stopRecording()
        }
    }

    private suspend fun stitchAndSave(frames: List<CapturedFrame>): String {
        val panorama: Bitmap = engine.stitch(frames, focalNormalized) { pct, msg ->
            runOnUiThread { showProgress(pct, msg) }
        }
        try {
            val w = panorama.width
            val h = panorama.height
            showProgress(98, "Galeriye kaydediliyor...")
            val (_, format) = withContext(Dispatchers.IO) {
                MediaSaver.savePanorama(applicationContext, panorama, preferHeic)
            }
            val mp = w.toLong() * h / 1_000_000.0
            return "Kaydedildi! $w×$h px (${"%.1f".format(mp)} MP) [$format] → DCIM/ProPano"
        } finally {
            panorama.recycle()
        }
    }

    // --- Arayüz ---

    private fun showProgress(percent: Int, message: String) {
        binding.stitchProgress.progress = percent
        binding.tvProgressText.text = message
    }

    private fun updateUi() {
        val count = capturedFrames.size
        binding.progressOverlay.isVisible = state == State.STITCHING
        binding.btnCapture.text = if (state == State.RECORDING) "EK KARE ÇEK" else "PANORAMA BAŞLAT"
        binding.btnCancel.visibility = if (state == State.RECORDING || count > 0) View.VISIBLE else View.GONE
        binding.btnFinish.isVisible = count >= 2
        listOf(binding.btnCapture, binding.btnCancel, binding.btnFinish).forEach {
            it.isEnabled = state != State.STITCHING
        }
        if (state == State.IDLE) {
            binding.tvGuideStatus.text = if (count >= 2) {
                "$count kare hazır: Birleştir'e dokunun veya yeniden başlatın"
            } else {
                "Çekime başlamak için Başlat'a dokunun"
            }
        }
        binding.tvFrameCount.text = "Çekilen Kare: $count | Tahmini: ${estimatedWidth(count)} px genişlik"
    }

    private fun estimatedWidth(count: Int): Int {
        // Dik tutulan karenin genişliği, sensör çıktısının kısa kenarıdır.
        val width = frameSize?.let { minOf(it.width, it.height) } ?: return 0
        if (count == 0) return 0
        val sweep = Math.toRadians(sensorTracker.coverage.sweepDeg().toDouble())
        return (width + sweep * focalNormalized * width).roundToInt()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
