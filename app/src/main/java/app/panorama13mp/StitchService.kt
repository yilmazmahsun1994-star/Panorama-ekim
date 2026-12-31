package app.panorama13mp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import kotlin.concurrent.thread

/**
 * Birleştirmeyi ön plan servisi olarak yürütür: ekran kapansa veya başka uygulamaya geçilse de
 * süreç ön plan önceliğinde kalır, sistem işlemciyi kısmaz ve uygulamayı kapatmaz.
 */
class StitchService : Service() {
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        startForeground(NOTIFICATION_ID, notification(getString(R.string.notif_working), true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (worker?.isAlive == true) return START_NOT_STICKY

        val session = intent?.getStringExtra(EXTRA_DIR)?.let { CaptureSession.load(File(it)) }
        if (session == null) {
            StitchJob.state.value = StitchState.Failed(StitchException.READ_FAILED, "", "")
            stopSelf()
            return START_NOT_STICKY
        }
        worker = thread(name = "pano-stitch") {
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "panorama13mp:stitch")
            wake.acquire(10 * 60_000L)
            val finished = try {
                val result = StitchPipeline(applicationContext, session).run()
                session.delete()
                StitchState.Done(result)
            } catch (t: Throwable) {
                Log.e(TAG, "birleştirme başarısız", t)
                val code = (t as? StitchException)?.code ?: if (t is OutOfMemoryError) StitchException.MEMORY else 0
                StitchState.Failed(code, t.message.orEmpty(), session.dir.path)
            } finally {
                if (wake.isHeld) wake.release()
            }
            StitchJob.state.value = finished
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (!ResultActivity.visible) {
                val text = if (finished is StitchState.Done) R.string.notif_done else R.string.notif_failed
                manager.notify(NOTIFICATION_ID + 1, notification(getString(text), false))
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (worker?.isAlive != true) NativeEngine.trimMemory()
    }

    private fun notification(text: String, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, ResultActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_panorama)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .apply { if (ongoing) setProgress(0, 0, true) }
            .build()
    }

    companion object {
        private const val TAG = "StitchService"
        private const val CHANNEL = "stitch"
        private const val NOTIFICATION_ID = 1
        private const val EXTRA_DIR = "dir"

        fun start(context: Context, session: CaptureSession) {
            StitchJob.cancelRequested = false
            StitchJob.state.value = StitchState.Running(0, 0f, session.frames.size)
            ContextCompat.startForegroundService(
                context, Intent(context, StitchService::class.java).putExtra(EXTRA_DIR, session.dir.path),
            )
        }
    }
}
