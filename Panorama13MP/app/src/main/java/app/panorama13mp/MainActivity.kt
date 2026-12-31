package app.panorama13mp

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import app.panorama13mp.databinding.ActivityMainBinding
import app.panorama13mp.databinding.DialogSettingsBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** Çekim ekranı: hedef noktaya gelince kareyi kendisi çeker. */
class MainActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMainBinding
    private lateinit var settings: Settings
    private lateinit var tracker: PoseTracker
    private lateinit var camera: CameraController
    private val sound = MediaActionSound()

    private var session: CaptureSession? = null
    private var guide: PanoramaGuide? = null // null: jiroskop yok, elle çekim
    private var capturing = false
    private var importing = false
    private var pendingDialog: AlertDialog? = null
    private var steadySince = 0L
    private var lastHint = 0
    private var cameraFailed = false

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startCamera() }
    private val picker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMPORT)) { uris ->
        if (uris.size == 1) toast(getString(R.string.import_need_two)) else if (uris.size > 1) importPhotos(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        settings = Settings(this)
        tracker = PoseTracker(this)
        tracker.onUpdate = ::onPose
        camera = CameraController(this, ui.preview)
        sound.load(MediaActionSound.SHUTTER_CLICK)

        ui.shutter.setOnClickListener { onShutter() }
        ui.merge.setOnClickListener { finishCapture() }
        ui.undo.setOnClickListener { undo() }
        ui.settings.setOnClickListener { showSettings() }
        ui.gallery.setOnClickListener {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        ui.permissionButton.setOnClickListener { requestPermissions() }
        if (hasCamera()) startCamera() else requestPermissions()
    }

    override fun onStart() {
        super.onStart()
        if (StitchJob.state.value !is StitchState.Idle) { // birleştirme sürüyor veya sonucu henüz görülmedi
            startActivity(Intent(this, ResultActivity::class.java))
            return
        }
        tracker.start()
        resetCapture()
        if (cameraFailed) startCamera()
        // Aktarma sürerken bakılmaz: henüz tamamlanmamış oturum kalıntı sanılıp silinirdi
        if (!importing && pendingDialog?.isShowing != true) CaptureSession.pending(this)?.let(::offerPending)
    }

    override fun onStop() {
        super.onStop()
        // Sensörün başlangıç yönü yeniden başlatınca değişir; yarım oturum diskte kalır, dönünce sorulur
        tracker.stop()
        session = null
    }

    override fun onDestroy() {
        super.onDestroy()
        sound.release()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (StitchJob.state.value !is StitchState.Running) NativeEngine.trimMemory()
    }

    // ---- Kamera -----------------------------------------------------------------------------

    private fun hasCamera() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissions() {
        val list = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        permissions.launch(list.toTypedArray())
    }

    private fun startCamera() {
        ui.permissionBox.isVisible = !hasCamera()
        if (!hasCamera()) return
        cameraFailed = false
        lifecycleScope.launch {
            try {
                val info = camera.start()
                val mp = "%.1f".format(TR, info.width * info.height / 1e6)
                ui.resolution.text = getString(if (info.exact) R.string.chip_exact else R.string.chip_other, info.width, info.height, mp)
                ui.resolution.setTextColor(getColor(if (info.exact) R.color.ok else R.color.accent))
                ui.overlay.focalPerLongSide = info.focalPerLongSide
                resetCapture()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onCameraFailed(e)
            }
        }
    }

    /** Ekrana geri dönüldüğünde yeniden denenir. */
    private fun onCameraFailed(e: Exception) {
        cameraFailed = true
        lastHint = 0
        ui.hint.text = getString(R.string.camera_failed, e.message)
    }

    /** Takılan kamerayı yeniden başlatır; çekilmiş kareler ve çekim planı korunur. */
    private suspend fun restartCamera() {
        try {
            camera.start()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onCameraFailed(e)
        }
    }

    // ---- Çekim ------------------------------------------------------------------------------

    private fun resetCapture() {
        session = null
        steadySince = 0
        val info = camera.info
        guide = if (tracker.available && info != null) PanoramaGuide(info.focalPerLongSide, settings.overlap) else null
        ui.overlay.guide = guide
        ui.overlay.hold = 0f
        ui.ghost.isVisible = false
        if (info != null) lifecycleScope.launch { camera.unlock() }
        refresh()
    }

    private fun refresh() {
        val n = session?.frames?.size ?: 0
        val g = guide
        ui.shutter.isEnabled = !capturing && camera.info != null
        ui.gallery.isVisible = n == 0 && !capturing
        ui.undo.isVisible = n > 0
        ui.undo.isEnabled = !capturing
        ui.settings.isVisible = n == 0 && !capturing
        ui.merge.isVisible = n >= 2
        ui.merge.isEnabled = !capturing
        ui.merge.text = getString(R.string.merge, n)
        ui.frameCount.text = if (g != null && g.started) getString(R.string.frame_count, g.count, g.slots) else ""
        ui.overlay.capturing = capturing
        ui.overlay.invalidate()
        when {
            capturing -> hint(if (n == 0) R.string.hint_locking else R.string.hint_capturing)
            camera.info == null -> Unit
            !tracker.available -> hint(if (n == 0) R.string.hint_start_manual else R.string.hint_manual_next)
            n == 0 -> hint(R.string.hint_start)
            else -> hint(R.string.hint_turn)
        }
    }

    private fun hint(id: Int) {
        if (id == lastHint) return
        lastHint = id
        ui.hint.setText(id)
    }

    /** Her sensör güncellemesinde: hedefe hizalı ve sabit mi? */
    private fun onPose() {
        val pose = tracker.pose ?: return
        ui.overlay.pose = pose
        val g = guide
        if (g != null && g.started && !capturing && camera.info != null) {
            val target = g.nearestTarget(pose)
            if (target != null) {
                val error = g.angleTo(pose, target)
                val steady = tracker.speed < MAX_SPEED
                val now = SystemClock.elapsedRealtime()
                if (error < ALIGN_RAD && steady) {
                    if (steadySince == 0L) steadySince = now
                } else {
                    steadySince = 0
                }
                val held = if (steadySince == 0L) 0f else (now - steadySince) / HOLD_MS
                ui.overlay.hold = held.coerceAtMost(1f)
                when {
                    held >= 1f -> capture(target)
                    error < ALIGN_RAD * 1.5f -> hint(R.string.hint_steady)
                    abs(PanoramaGuide.tilt(pose)) > MAX_TILT -> hint(R.string.hint_level)
                    error > 0.6f -> hint(R.string.hint_far)
                    else -> hint(R.string.hint_turn)
                }
            }
        }
        ui.overlay.invalidate()
    }

    private fun onShutter() {
        val g = guide
        val pose = tracker.pose
        when {
            capturing -> Unit
            g == null -> capture(null)
            pose == null -> Unit // sensör henüz ilk değerini vermedi
            !g.started -> capture(0)
            else -> {
                val target = g.nearestTarget(pose)
                if (target != null && g.angleTo(pose, target) < MANUAL_RAD) capture(target) else hint(R.string.hint_too_far)
            }
        }
    }

    private fun capture(index: Int?) {
        val info = camera.info ?: return
        capturing = true
        steadySince = 0
        ui.overlay.hold = 0f
        refresh()
        lifecycleScope.launch {
            try {
                val s = session ?: CaptureSession.create(this@MainActivity).also { session = it }
                if (s.frames.isEmpty()) warnIfStorageLow()
                if (!camera.locked) camera.lockExposureAndFocus()
                val file = s.nextFile()
                var pose: Pose? = null
                camera.capture(file) {
                    pose = tracker.pose
                    sound.play(MediaActionSound.SHUTTER_CLICK)
                    ui.flash.alpha = 0.5f
                    ui.flash.animate().alpha(0f).setDuration(180).start()
                }
                val size = withContext(Dispatchers.IO) { CaptureSession.uprightSize(file) }
                if (session !== s) return@launch // bu sırada ekrandan çıkıldı: kare artık geçerli plana ait değil
                if (size.width != info.width || size.height != info.height) { // küçük kare panoramaya giremez
                    file.delete()
                    toast(getString(R.string.wrong_size, size.width, size.height))
                    return@launch
                }
                val g = guide
                val p = pose
                s.add(CaptureSession.Frame(file, if (g != null) p else null, info.focalPerLongSide, size.width, size.height))
                if (g != null && index != null && p != null) if (g.started) g.markCaptured(index) else g.start(p)
                ui.shutter.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                AnalysisQueue.submit(this@MainActivity, file.path, settings.turbo)
                if (g == null) showGhost(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CameraStalledException) {
                toast(getString(R.string.camera_stalled))
                restartCamera()
            } catch (e: Exception) {
                toast(getString(R.string.capture_failed))
            } finally {
                capturing = false
                refresh()
            }
            if (guide?.complete == true) finishCapture() // tur tamamlandı
        }
    }

    @SuppressLint("UsableSpace") // geçici tuval dosyası için önbellek temizlenmeden var olan alan önemli
    private fun warnIfStorageLow() {
        val mb = filesDir.usableSpace / (1 shl 20)
        if (mb < 700) toast(getString(R.string.low_storage, mb))
    }

    private fun undo() {
        val s = session ?: return
        s.removeLast()
        guide?.undo()
        ui.ghost.isVisible = false
        if (s.frames.isEmpty()) {
            s.delete()
            AnalysisQueue.clear()
            resetCapture()
        } else {
            if (guide == null) lifecycleScope.launch { showGhost(s.frames.last().file) }
            refresh()
        }
    }

    /** Elle çekimde: son karenin sağ kısmı solda soluk görünür, kullanıcı onunla çakıştırır. */
    private suspend fun showGhost(file: File) {
        val bitmap = withContext(Dispatchers.IO) {
            val raw = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 4 })
            val m = Matrix().apply { postRotate(ExifInterface(file).rotationDegrees.toFloat()) }
            android.graphics.Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        }
        ui.ghost.setImageBitmap(bitmap)
        ui.ghost.translationX = -(1 - settings.overlap) * ui.viewfinder.width
        ui.ghost.isVisible = true
    }

    private fun finishCapture() {
        val s = session ?: return
        if (s.frames.size < 2) return
        merge(s)
    }

    private fun merge(s: CaptureSession) {
        session = null
        guide?.reset()
        StitchService.start(this, s)
        startActivity(Intent(this, ResultActivity::class.java))
    }

    private fun offerPending(s: CaptureSession) {
        pendingDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pending_title)
            .setMessage(getString(R.string.pending_text, s.frames.size))
            .setPositiveButton(R.string.pending_merge) { _, _ -> merge(s) }
            .setNegativeButton(R.string.pending_delete) { _, _ ->
                s.delete()
                AnalysisQueue.clear()
            }
            .setCancelable(false)
            .show()
    }

    // ---- Galeriden seçilen fotoğraflar --------------------------------------------------------

    private fun importPhotos(uris: List<Uri>) {
        importing = true
        ui.busy.isVisible = true
        ui.busyText.text = getString(R.string.importing, 0, uris.size)
        lifecycleScope.launch {
            try {
                val s = PhotoImport.run(applicationContext, uris) { done, total ->
                    runOnUiThread { ui.busyText.text = getString(R.string.importing, done, total) }
                }
                merge(s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(getString(R.string.import_failed, e.message))
            } finally {
                importing = false
                ui.busy.isVisible = false
            }
        }
    }

    // ---- Ayarlar ----------------------------------------------------------------------------

    private fun showSettings() {
        val v = DialogSettingsBinding.inflate(layoutInflater)
        v.overlapGroup.check(
            when {
                settings.overlap < 0.3f -> R.id.overlap25
                settings.overlap < 0.45f -> R.id.overlap35
                else -> R.id.overlap50
            },
        )
        v.formatGroup.check(if (settings.heic) R.id.formatHeic else R.id.formatJpeg)
        v.crop.isChecked = settings.autoCrop
        v.frames.isChecked = settings.keepFrames
        v.turbo.isChecked = settings.turbo
        BottomSheetDialog(this).apply {
            setContentView(v.root)
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            setOnDismissListener {
                settings.overlap = when (v.overlapGroup.checkedButtonId) {
                    R.id.overlap25 -> 0.25f
                    R.id.overlap50 -> 0.5f
                    else -> 0.35f
                }
                settings.heic = v.formatGroup.checkedButtonId == R.id.formatHeic
                settings.autoCrop = v.crop.isChecked
                settings.keepFrames = v.frames.isChecked
                settings.turbo = v.turbo.isChecked
                resetCapture()
            }
            show()
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private val TR: Locale = Locale.forLanguageTag("tr")
        private const val MAX_IMPORT = 40
        private const val HOLD_MS = 300f
        private const val ALIGN_RAD = 0.030f // 1.7°
        private const val MAX_SPEED = 0.06f // rad/s; 1/100 sn pozda ~2 px kayma sınırı
        private const val MAX_TILT = 0.087f // 5°
        private const val MANUAL_RAD = 0.21f // 12°: deklanşörle elle çekmede kabul edilen sapma
    }
}
