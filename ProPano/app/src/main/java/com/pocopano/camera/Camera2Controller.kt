package com.pocopano.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * JPEG ile çekim bilgisini sensör zaman damgasıyla eşleştirir. Android ikisinin geliş sırasını
 * garanti etmez: yoğun anlarda JPEG, onCaptureStarted'dan önce gelebilir.
 */
class ShotMatcher<S>(private val onMatched: (S, ByteArray) -> Unit) {
    private val shots = HashMap<Long, S>()
    private val images = HashMap<Long, ByteArray>()

    fun onStarted(timestamp: Long, shot: S) {
        val image = images.remove(timestamp)
        if (image != null) onMatched(shot, image) else shots[timestamp] = shot
    }

    fun onImage(timestamp: Long, image: ByteArray) {
        val shot = shots.remove(timestamp)
        if (shot != null) onMatched(shot, image) else images[timestamp] = image
    }

    fun onFailed(timestamp: Long) {
        shots.remove(timestamp)
    }

    fun clear() {
        shots.clear()
        images.clear()
    }
}

/**
 * Tüm kamera durumu tek bir arka plan iş parçacığında ([handler]) tutulur; genel fonksiyonlar
 * yalnızca oraya iş bırakır. Böylece aç/kapat/çek çağrıları birbiriyle yarışmaz.
 * Geri çağrılar da bu iş parçacığından gelir.
 */
class Camera2Controller(
    context: Context,
    /** Pozlama başladığı anda okunur ve kareyle birlikte döner. */
    private val yawProvider: () -> Float?,
    private val listener: Listener
) {
    interface Listener {
        /** Oturum kuruldu; [capture] artık çağrılabilir. */
        fun onCameraReady(size: Size, focalNormalized: Float)
        /** [token], kareyi isteyen [capture] çağrısına verilen değerdir. */
        fun onFrameCaptured(token: Int, jpeg: ByteArray, yawDeg: Float?)
        fun onCaptureFailed(token: Int)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "Camera2Controller"
        private const val TARGET_PIXELS = 3072L * 4096L
        private const val MAX_PREVIEW_WIDTH = 1440
        private const val MAX_IMAGES = 4
    }

    private class Shot(val token: Int, val yawDeg: Float?)

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("PanoCameraThread").also { it.start() }
    private val handler = Handler(thread.looper)

    private var wantOpen = false
    private var opening = false
    private var released = false
    private var previewTexture: SurfaceTexture? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSize = Size(1440, 1080)
    private var captureSize = Size(4096, 3072)
    private var focalNormalized = CylinderGeometry.DEFAULT_FOCAL_NORMALIZED
    private var sensorOrientation = 90
    private var supportsContinuousAf = false
    private var locked = false

    private val shots = ShotMatcher<Shot> { shot, jpeg -> listener.onFrameCaptured(shot.token, jpeg, shot.yawDeg) }

    fun open(texture: SurfaceTexture) {
        handler.post {
            if (released) return@post
            wantOpen = true
            previewTexture = texture
            if (device == null && !opening) openCamera()
        }
    }

    fun close() {
        handler.post { closeCamera() }
    }

    /** Denetleyiciyi kalıcı olarak kapatır; sonrasında yeniden kullanılamaz. */
    fun release() {
        handler.post {
            released = true
            closeCamera()
            // Açılış sürüyorsa iş parçacığını onOpened/onError kapatır; yoksa kamera açık kalırdı.
            if (!opening) thread.quitSafely()
        }
    }

    /** Pozlama, beyaz dengesi ve odağı kilitler ki kareler arasında parlaklık/renk/ölçek farkı olmasın. */
    fun setLocked(value: Boolean) {
        handler.post {
            locked = value
            applyPreviewRequest(focusTrigger = true)
        }
    }

    fun capture(token: Int) {
        handler.post {
            val camera = device
            val activeSession = session
            val reader = imageReader
            if (camera == null || activeSession == null || reader == null) {
                Log.w(TAG, "Kamera hazır değilken kare istendi")
                listener.onCaptureFailed(token)
                return@post
            }
            try {
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    applyCommonSettings(this)
                    set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                }.build()
                activeSession.capture(request, StillCallback(token), handler)
            } catch (e: Exception) {
                Log.e(TAG, "Kare yakalanamadı", e)
                listener.onCaptureFailed(token)
            }
        }
    }

    private inner class StillCallback(private val token: Int) : CameraCaptureSession.CaptureCallback() {
        private var failed = false
        private var startedAt: Long? = null

        override fun onCaptureStarted(
            session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long
        ) {
            startedAt = timestamp
            shots.onStarted(timestamp, Shot(token, yawProvider()))
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure
        ) = fail("sebep ${failure.reason}")

        override fun onCaptureBufferLost(
            session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long
        ) = fail("tampon kayboldu")

        private fun fail(reason: String) {
            if (failed) return
            Log.w(TAG, "Kare başarısız: $reason")
            failed = true
            startedAt?.let(shots::onFailed)
            listener.onCaptureFailed(token)
        }
    }

    @SuppressLint("MissingPermission") // İzin MainActivity'de open() öncesi denetlenir.
    private fun openCamera() {
        try {
            val cameraId = chooseRearCamera() ?: return listener.onError("Arka kamera bulunamadı.")
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return listener.onError("Kamera akış yapılandırması okunamadı.")

            // Kareler JPEG olarak alınır. HEIC akışı hem ek bir kayıplı sıkıştırma turu getirir hem de
            // döndürme bilgisi cihaza göre değişir; HEIC yalnızca sonuç dosyası için kullanılır.
            val size = pickCaptureSize(map) ?: return listener.onError("Uygun yüksek çözünürlük bulunamadı.")
            captureSize = size
            focalNormalized = focalNormalized(chars, size)
            previewSize = pickPreviewSize(map, size)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            supportsContinuousAf = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true

            imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, MAX_IMAGES).apply {
                setOnImageAvailableListener(::onImageAvailable, handler)
            }

            opening = true
            cameraManager.openCamera(cameraId, deviceCallback, handler)
        } catch (e: Exception) {
            opening = false
            Log.e(TAG, "Kamera açılamadı", e)
            closeCamera()
            listener.onError("Kamera açılamadı: ${e.message}")
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            opening = false
            if (!wantOpen) {
                camera.close()
                if (released) thread.quitSafely()
                return
            }
            device = camera
            // Kapatılıp hemen yeniden açıldıysa ImageReader kapatılmış olabilir; baştan başla.
            if (imageReader == null) {
                camera.close()
                device = null
                openCamera()
                return
            }
            createSession(camera)
        }

        override fun onDisconnected(camera: CameraDevice) = lost(camera)

        override fun onError(camera: CameraDevice, error: Int) {
            lost(camera)
            if (!released) listener.onError("Kamera hatası: $error")
        }

        private fun lost(camera: CameraDevice) {
            opening = false
            camera.close()
            if (device == null || device === camera) closeCamera()
            if (released) thread.quitSafely()
        }
    }

    private fun createSession(camera: CameraDevice) {
        val reader = imageReader ?: return
        val texture = previewTexture ?: return
        try {
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val surface = Surface(texture)
            previewSurface = surface
            previewBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(surface) }

            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(surface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(configured: CameraCaptureSession) {
                        if (device !== camera) return
                        session = configured
                        applyPreviewRequest(focusTrigger = locked)
                        Log.i(TAG, "Kamera hazır: kare $captureSize, önizleme $previewSize, odak $focalNormalized")
                        listener.onCameraReady(captureSize, focalNormalized)
                    }

                    override fun onConfigureFailed(configured: CameraCaptureSession) {
                        if (device === camera) listener.onError("Kamera oturumu yapılandırılamadı.")
                    }
                },
                handler
            )
        } catch (e: Exception) {
            Log.e(TAG, "Kamera oturumu açılamadı", e)
            listener.onError("Kamera oturumu açılamadı: ${e.message}")
        }
    }

    private fun applyCommonSettings(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AE_LOCK, locked)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, locked)
        if (supportsContinuousAf) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
    }

    private fun applyPreviewRequest(focusTrigger: Boolean) {
        val activeSession = session ?: return
        val builder = previewBuilder ?: return
        try {
            applyCommonSettings(builder)
            if (focusTrigger && supportsContinuousAf) {
                builder.set(
                    CaptureRequest.CONTROL_AF_TRIGGER,
                    if (locked) CaptureRequest.CONTROL_AF_TRIGGER_START else CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                )
                activeSession.capture(builder.build(), null, handler)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }
            activeSession.setRepeatingRequest(builder.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "Önizleme isteği uygulanamadı", e)
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        // acquireLatestImage() bekleyen eski kareleri sessizce atar; panoramada her kare gerekli.
        val image = try {
            reader.acquireNextImage()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Görüntü alınamadı", e)
            null
        } ?: return
        val timestamp: Long
        val bytes: ByteArray
        image.use {
            timestamp = it.timestamp
            val buffer = it.planes[0].buffer
            bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
        }
        shots.onImage(timestamp, bytes)
    }

    private fun closeCamera() {
        wantOpen = false
        shots.clear()
        try {
            session?.close()
            device?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Kamera kapatılırken hata", e)
        }
        session = null
        device = null
        previewBuilder = null
        imageReader?.close()
        imageReader = null
        previewSurface?.release()
        previewSurface = null
        previewTexture = null
    }

    private fun chooseRearCamera(): String? {
        val ids = cameraManager.cameraIdList
        return ids.firstOrNull {
            cameraManager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }

    /** 13 MP'ye en yakın boyut; 4:3 boyutlar (tam sensör alanı) önceliklidir. */
    private fun pickCaptureSize(map: StreamConfigurationMap): Size? {
        val sizes = map.getOutputSizes(ImageFormat.JPEG).orEmpty()
        val fullSensor = sizes.filter { abs(aspect(it) - 4f / 3f) < 0.02f }
        return fullSensor.ifEmpty { sizes.toList() }
            .minByOrNull { abs(it.width.toLong() * it.height - TARGET_PIXELS) }
    }

    private fun pickPreviewSize(map: StreamConfigurationMap, capture: Size): Size {
        val sizes = map.getOutputSizes(SurfaceTexture::class.java).orEmpty().filter { it.width <= MAX_PREVIEW_WIDTH }
        return sizes.filter { abs(aspect(it) - aspect(capture)) < 0.02f }.maxByOrNull { it.width * it.height }
            ?: sizes.maxByOrNull { it.width * it.height }
            ?: Size(640, 480)
    }

    private fun aspect(size: Size) = max(size.width, size.height).toFloat() / min(size.width, size.height)

    private fun focalNormalized(chars: CameraCharacteristics, size: Size): Float {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val physical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixels = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (focal == null || physical == null || pixels == null || active == null) {
            return CylinderGeometry.DEFAULT_FOCAL_NORMALIZED
        }
        return CylinderGeometry.focalNormalized(
            focal, physical.width, pixels.width, active.width(), active.height(), size.width, size.height
        )
    }
}
