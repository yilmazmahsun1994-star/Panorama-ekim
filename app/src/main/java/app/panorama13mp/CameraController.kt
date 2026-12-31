package app.panorama13mp

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Size
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Kamera sürücüsü kareyi hiç teslim etmedi; kamera yeniden başlatılmalıdır. */
class CameraStalledException : Exception()

/** Her kareyi tam 13 MP (4096x3072) çeken kamera. */
@OptIn(ExperimentalCamera2Interop::class)
class CameraController(private val activity: ComponentActivity, private val previewView: PreviewView) {

    /** [width] x [height]: dik tutuşta kare boyutu. */
    data class Info(val width: Int, val height: Int, val focalPerLongSide: Float) {
        val exact get() = width == TARGET.height && height == TARGET.width
    }

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    var info: Info? = null
        private set

    /** Netlik, pozlama ve beyaz dengesi kilitli mi? Kamera yeniden başlayınca kilit de kalkar. */
    var locked = false
        private set

    suspend fun start(): Info {
        info = null
        locked = false
        val provider = ProcessCameraProvider.awaitInstance(activity)
        val aspect = AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)
        val preview = Preview.Builder()
            .setTargetRotation(Surface.ROTATION_0)
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(98)
            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
            .setTargetRotation(Surface.ROTATION_0)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(aspect)
                    // Bazı telefonlar en büyük boyutları "yavaş" listesinde bildirir; onları da gör
                    .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                    .setResolutionFilter { sizes, _ -> rank(sizes) }
                    .build(),
            )
            .build()
        provider.unbindAll()
        val cam = provider.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
        camera = cam
        imageCapture = capture
        val size = capture.resolutionInfo?.resolution ?: TARGET
        return Info(min(size.width, size.height), max(size.width, size.height), focalRatio(cam)).also { info = it }
    }

    /** Netlik, pozlama ve beyaz dengesini kilitler; kareler arasında ton farkı oluşmaz. */
    suspend fun lockExposureAndFocus() {
        val cam = camera ?: return
        // Kamera açılmadan kilitlenirse henüz ölçülmemiş pozlama bütün panoramaya taşınır
        withTimeoutOrNull(5000) { while (previewView.previewStreamState.value != PreviewView.StreamState.STREAMING) delay(30) }
        val point = previewView.meteringPointFactory.createPoint(previewView.width / 2f, previewView.height / 2f)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB,
        ).disableAutoCancel().build()
        withTimeoutOrNull(2500) { runCatching { cam.cameraControl.startFocusAndMetering(action).await() } }
        setLocks(true)
        locked = true
    }

    suspend fun unlock() {
        locked = false
        setLocks(false)
        runCatching { camera?.cameraControl?.cancelFocusAndMetering()?.await() }
    }

    private suspend fun setLocks(on: Boolean) {
        val cam = camera ?: return
        val options = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, on)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, on)
            .build()
        withTimeoutOrNull(1000) {
            runCatching { Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options).await() }
        }
    }

    /**
     * [onExposure] pozlama başladığı anda çağrılır: karenin yönü o an okunur.
     * CameraX takılan bir sürücüyü süresiz bekler; burada [CameraStalledException] ile çıkılır.
     */
    suspend fun capture(file: File, onExposure: () -> Unit) {
        val capture = checkNotNull(imageCapture)
        val exposed = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        var waiting = true
        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(activity),
            object : ImageCapture.OnImageSavedCallback {
                override fun onCaptureStarted() {
                    if (waiting) onExposure()
                    exposed.complete(Unit)
                }
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    exposed.complete(Unit)
                    saved.complete(Unit)
                }
                override fun onError(e: ImageCaptureException) {
                    exposed.completeExceptionally(e)
                    saved.completeExceptionally(e)
                }
            },
        )
        try {
            // Süre her aşamada baştan başlar: yavaş ama ilerleyen çekim yarıda kesilmez
            for (stage in listOf(exposed, saved)) {
                withTimeoutOrNull(STALL_MS) { stage.await() } ?: throw CameraStalledException()
            }
        } finally {
            waiting = false
        }
    }

    private fun focalRatio(cam: Camera): Float {
        val c = Camera2CameraInfo.from(cam.cameraInfo)
        val focal = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val physical = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixels = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (focal == null || physical == null || pixels == null || active == null) return DEFAULT_FOCAL
        val activeW = physical.width * active.width() / pixels.width
        val activeH = physical.height * active.height() / pixels.height
        val longSide = min(activeW, activeH * 4 / 3) // sensör 4:3 değilse çıktı kırpılır
        val ratio = focal / longSide
        // Ana kameralar ~22-35 mm eşdeğerdir; dışındaki değer hatalı meta veridir
        return if (ratio in 0.6f..1.1f) ratio else DEFAULT_FOCAL
    }

    companion object {
        val TARGET = Size(4096, 3072)
        const val DEFAULT_FOCAL = 0.76f // ~26 mm eşdeğeri
        private const val STALL_MS = 15_000L // bir aşama telefonda normalde 1-2 sn sürer

        /** Tam 4096x3072 varsa o; yoksa 4:3 boyutlar içinde ona en yakını (ama 17 MP'yi aşmayan). */
        fun rank(sizes: List<Size>): List<Size> {
            fun area(s: Size) = s.width.toLong() * s.height
            val wanted = area(TARGET)
            return sizes.sortedWith(
                compareBy(
                    { !(max(it.width, it.height) == TARGET.width && min(it.width, it.height) == TARGET.height) },
                    { abs(max(it.width, it.height) * 3 - min(it.width, it.height) * 4) > 32 },
                    { area(it) > 17_000_000 },
                    { abs(area(it) - wanted) },
                ),
            )
        }
    }
}
