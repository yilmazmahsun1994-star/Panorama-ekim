package app.panorama13mp

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Telefonun gücünü motora ne kadar açacağımıza karar verir. */
object DevicePower {
    private const val MB = 1L shl 20

    /**
     * Motorun kullanabileceği RAM (bayt). Boş belleğin %75'i alınır; sistemin uygulama öldürmeye başladığı
     * eşiğe pay bırakılır. C++ belleği Java yığın sınırına tabi değildir.
     */
    fun memoryBudget(context: Context, turbo: Boolean): Long {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        val free = info.availMem - info.threshold
        var budget = (free * if (turbo) 0.75 else 0.35).toLong()
        if (!Process.is64Bit()) budget = budget.coerceAtMost(1100 * MB) // 32 bit adres alanı
        return budget.coerceIn(400 * MB, 8192 * MB)
    }
}

/**
 * Çekim sürerken önceki kareleri arka planda çözümler. Kullanıcı bir sonraki kareye dönerken iş biter;
 * "Birleştir" dendiğinde en uzun hazırlık adımı çoktan tamamlanmış olur.
 */
object AnalysisQueue {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "pano-analyze") }
    private val pending = ArrayList<Future<*>>()

    @Synchronized
    fun submit(context: Context, path: String, turbo: Boolean) {
        val app = context.applicationContext
        pending.add(executor.submit {
            // Çözülmüş 14 kare ~700 MB: yalnızca RAM bolsa bellekte tutulur
            val keep = turbo && DevicePower.memoryBudget(app, true) > 2_500L shl 20
            // Başarısız olursa motor kareyi birleştirme sırasında yeniden çözümler ve asıl hatayı bildirir
            runCatching { NativeEngine.analyze(path, keep) }
        })
    }

    @Synchronized
    private fun drain(): List<Future<*>> = ArrayList(pending).also { pending.clear() }

    fun awaitIdle() = drain().forEach { runCatching { it.get() } }

    fun clear() {
        drain().forEach { it.cancel(false) }
        executor.submit { NativeEngine.clearAnalyses() }
    }
}
