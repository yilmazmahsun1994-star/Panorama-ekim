package com.pocopano.camera

import android.Manifest
import android.content.ContentUris
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Uygulamayı gerçek kamerayla uçtan uca sürer: çek, arka plana al, geri dön, birleştir, kaydet. */
@RunWith(AndroidJUnit4::class)
class CaptureFlowTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    // Yazılımla çalışan emülatörlerde: -e timeoutSec 900
    private val timeoutMs = (InstrumentationRegistry.getArguments().getString("timeoutSec") ?: "60").toLong() * 1000
    private lateinit var scenario: ActivityScenario<MainActivity>
    private lateinit var activity: MainActivity

    private fun <T> view(id: Int, read: (View) -> T): T {
        var result: T? = null
        // onActivity() ana iş parçacığının boşalmasını bekler; canlı önizlemede bu hiç olmayabilir.
        instrumentation.runOnMainSync { result = read(activity.findViewById(id)) }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun text(id: Int) = view(id) { (it as TextView).text.toString() }
    private fun click(id: Int) = view(id) { check(it.isEnabled && it.performClick()) }
    private fun frameCount() = Regex("""\d+""").find(text(R.id.tvFrameCount))!!.value.toInt()

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            if (SystemClock.elapsedRealtime() > deadline) fail("Zaman aşımı: $what")
            SystemClock.sleep(200)
        }
    }

    /** Bu uygulamanın galeriye eklediği görüntüler. */
    private fun savedImages(): Set<Long> {
        val ids = HashSet<Long>()
        instrumentation.targetContext.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("DCIM/Panorama14%"), null
        )!!.use { while (it.moveToNext()) ids += it.getLong(0) }
        return ids
    }

    @Test
    fun captureBackgroundResumeAndStitch() {
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        val before = savedImages()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity = it }
        waitFor("kamera") { text(R.id.tvResolution).contains("MP") }

        click(R.id.btnCapture)
        waitFor("ilk kare") { frameCount() >= 1 }
        click(R.id.btnCapture)
        waitFor("ikinci kare") { frameCount() >= 2 }

        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor("kareler korunmalı") { view(R.id.btnFinish) { it.visibility } == View.VISIBLE }

        click(R.id.btnFinish)
        assertEquals(View.VISIBLE, view(R.id.progressOverlay) { it.visibility })
        waitFor("birleştirme") { view(R.id.progressOverlay) { it.visibility } != View.VISIBLE }
        val added = savedImages() - before
        added.forEach {
            context.contentResolver.delete(
                ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, it), null, null
            )
        }
        assertEquals("Galeriye eklenen panorama", 1, added.size)
        assertEquals("Başarılı kayıttan sonra kareler temizlenmeli", 0, frameCount())
        scenario.close()
    }
}
