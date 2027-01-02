package app.panorama13mp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Gerçek Android üzerinde uçtan uca: kareler -> C++ motoru -> galerideki dosya. */
@RunWith(AndroidJUnit4::class)
class PipelineTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val settings = Settings(context)
    private lateinit var session: CaptureSession

    @Before
    fun setUp() {
        StitchJob.cancelRequested = false
        settings.heic = false
        settings.turbo = true
        settings.autoCrop = true
        settings.keepFrames = false
        session = CaptureSession.create(context)
    }

    @After
    fun tearDown() = session.delete()

    /** Silindirik bir sahneden, yönü bilinen 3 küçük kare üretir (emülatör hızında çalışabilsin diye). */
    private fun addFrames(step: Double = 30.0, count: Int = 3) {
        val focal = 0.8 * H
        val worldW = (2 * PI * focal).toInt()
        val worldH = H * 2
        val world = Bitmap.createBitmap(worldW / 2, worldH, Bitmap.Config.ARGB_8888)
        val c = Canvas(world)
        c.drawColor(Color.rgb(120, 130, 140))
        val rnd = Random(5)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        repeat(1200) {
            paint.color = Color.rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
            val x = rnd.nextFloat() * world.width
            val y = rnd.nextFloat() * world.height
            val s = 4 + rnd.nextFloat() * 20
            if (it % 2 == 0) c.drawRect(x, y, x + s, y + s * 0.7f, paint) else c.drawCircle(x, y, s / 2, paint)
        }
        val src = IntArray(world.width * world.height)
        world.getPixels(src, 0, world.width, 0, 0, world.width, world.height)
        for (i in 0 until count) {
            val az = Math.toRadians(40 + i * step)
            val px = IntArray(W * H)
            for (y in 0 until H) for (x in 0 until W) {
                val cx = (x + 0.5 - W / 2.0) / focal
                val cy = (y + 0.5 - H / 2.0) / focal
                val t = az + atan2(cx, 1.0)
                val u = (t * focal).toInt().coerceIn(0, world.width - 1)
                val v = (cy / hypot(cx, 1.0) * focal + worldH / 2).toInt().coerceIn(0, worldH - 1)
                px[y * W + x] = src[v * world.width + u]
            }
            val file = session.nextFile()
            file.outputStream().use {
                Bitmap.createBitmap(px, W, H, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 97, it)
            }
            val s = sin(az).toFloat()
            val k = cos(az).toFloat()
            val pose = floatArrayOf(k, 0f, s, -s, 0f, k, 0f, -1f, 0f)
            session.add(CaptureSession.Frame(file, pose, 0.8f, W, H))
        }
    }

    private fun decode(r: PanoramaResult): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, r.uri)) { d, _, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    @Test
    fun jpeg_tamBoyVeExifIleGaleriyeYazilir() {
        addFrames()
        val r = StitchPipeline(context, session).run()
        try {
            assertEquals(3, r.output.placedByImage.size)
            assertEquals(1f, r.output.scaleRatio, 1e-3f)
            assertEquals(listOf(W, H, W, H, W, H), r.output.frameSizes.toList())
            val b = decode(r)
            assertEquals(r.output.width, b.width)
            assertEquals(r.output.height, b.height)
            assertTrue("genişlik ${b.width}", b.width > W * 1.8)
            context.contentResolver.openInputStream(r.uri)!!.use {
                val e = ExifInterface(it)
                assertEquals("Panorama 13MP", e.getAttribute(ExifInterface.TAG_SOFTWARE))
                assertEquals(b.width, e.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0))
            }
        } finally {
            context.contentResolver.delete(r.uri, null, null)
        }
    }

    @Test
    fun heic_jpegIleAyniRenkleriVerir() {
        assumeTrue(
            "HEVC kodlayıcı yok",
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c ->
                c.isEncoder && c.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) || it.equals(MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC, true) }
            },
        )
        addFrames()
        val jpeg = StitchPipeline(context, session).run()
        settings.heic = true
        val heic = StitchPipeline(context, session).run()
        try {
            assertEquals("HEIC yazılamadı", false, heic.heicFellBack)
            val a = decode(jpeg)
            val b = decode(heic)
            assertEquals(a.width, b.width)
            assertEquals(a.height, b.height)
            var diff = 0L
            var n = 0
            for (y in 8 until a.height step 23) for (x in 8 until a.width step 17) {
                val p = a.getPixel(x, y)
                val q = b.getPixel(x, y)
                diff += abs(Color.red(p) - Color.red(q)) + abs(Color.green(p) - Color.green(q)) + abs(Color.blue(p) - Color.blue(q))
                n += 3
            }
            assertTrue("ortalama renk farkı ${diff.toDouble() / n}", diff.toDouble() / n < 6)
        } finally {
            context.contentResolver.delete(jpeg.uri, null, null)
            context.contentResolver.delete(heic.uri, null, null)
        }
    }

    /** Telefon kamerasının yazdığı gibi: pikseller yatay, yön dosyanın döndürme bilgisinde, tarih EXIF'te. */
    @Test
    fun heicFotograflarSiralanirVeTarihiyleBirlesir() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val photos = listOf(3, 1, 2).map { n -> // seçim sırası çekim sırası değil
            File(context.cacheDir, "heic_$n.heic").also { f ->
                assets.open("heic_$n.heic").use { i -> f.outputStream().use { i.copyTo(it) } }
            }
        }
        var imported: CaptureSession? = null
        var panorama: Uri? = null
        try {
            val s = runBlocking { PhotoImport.run(context, photos.map(Uri::fromFile)) { _, _ -> } }
            imported = s
            assertEquals(listOf(Size(600, 800)), s.frames.map { Size(it.width, it.height) }.distinct())
            assertEquals(
                listOf("2026:05:01 10:00:00", "2026:05:01 10:00:03", "2026:05:01 10:00:06"),
                s.frames.map { ExifInterface(it.file).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) },
            )
            val r = StitchPipeline(context, s).run()
            panorama = r.uri
            assertEquals(3, r.output.placedByImage.size)
            context.contentResolver.openInputStream(r.uri)!!.use {
                val e = ExifInterface(it)
                assertEquals("2026:05:01 10:00:00", e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                assertEquals("Deneme HEIC", e.getAttribute(ExifInterface.TAG_MODEL))
            }
        } finally {
            photos.forEach { it.delete() }
            imported?.delete()
            panorama?.let { context.contentResolver.delete(it, null, null) }
        }
    }

    @Test
    fun ortusmeyenKarelerAnlasilirHataVerir() {
        addFrames(step = 60.0, count = 2)
        val blind = CaptureSession.create(context)
        try {
            session.frames.forEach { blind.add(it.copy(pose = null)) }
            StitchPipeline(context, blind).run()
            fail("hata bekleniyordu")
        } catch (e: StitchException) {
            assertEquals(StitchException.NOT_ENOUGH_OVERLAP, e.code)
        } finally {
            blind.delete()
        }
    }

    @Test
    fun iptalEdilenIsKareleriKorur() {
        addFrames()
        StitchJob.cancelRequested = true
        try {
            StitchPipeline(context, session).run()
            fail("iptal bekleniyordu")
        } catch (e: StitchException) {
            assertEquals(StitchException.CANCELLED, e.code)
        }
        val again = CaptureSession.load(session.dir)
        assertNotNull(again)
        assertEquals(3, again!!.frames.size)
        assertEquals(false, again.crashedBefore)
        assertNotNull(BitmapFactory.decodeFile(again.frames[0].file.path))
        assertEquals(session.frames[1].pose!!.toList(), again.frames[1].pose!!.toList())
    }

    companion object {
        private const val W = 480
        private const val H = 640
    }
}
