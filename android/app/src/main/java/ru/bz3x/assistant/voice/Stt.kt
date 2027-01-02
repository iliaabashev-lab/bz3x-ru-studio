package ru.bz3x.assistant.voice

import android.content.Context
import android.os.PowerManager
import ru.bz3x.assistant.Journal
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Распознавание без сети. Фразу целиком разбирает GigaAM v3, имя «Той» ловит маленькая потоковая модель
 * в отдельном потоке: звук микрофона её не ждёт.
 */
class Stt(private val ctx: Context, private val onWake: (Found) -> WakeWord.Verdict) : SttPort {
    private val exactWork = Executors.newSingleThreadExecutor { Thread(it, "toy-stt") }
    private val wakeWork = Executors.newSingleThreadExecutor { Thread(it, "toy-wake") }
    private var exact: ExactEar? = null
    private var ear: WakeEar? = null
    private val queued = AtomicInteger()
    @Volatile var exactReady = false
        private set
    @Volatile override var wakeReady = false
        private set

    fun load(wake: Boolean) {
        exactWork.execute {
            try {
                exact = ExactEar(ctx.assets)
                exactReady = true
                Journal.w("stt", "точная модель готова")
            } catch (t: Throwable) {
                Diag.err("распознавание", "GigaAM: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        if (wake) loadWake()
    }

    override fun loadWake() = onWakeThread { if (ear == null) makeEar() }

    private fun makeEar() {
        try {
            ear = WakeEar(ctx.assets)
            wakeReady = true
            Journal.w("stt", "модель имени готова")
        } catch (t: Throwable) {
            Diag.err("распознавание", "модель имени: ${t.javaClass.simpleName} ${t.message}")
        }
    }

    private fun onWakeThread(f: () -> Unit) {
        try { wakeWork.execute(f) } catch (_: RejectedExecutionException) {}
    }

    // ---------- имя ----------

    /** Звук в покое. [total]: место конца порции в записи. */
    override fun feed(voice: FloatArray, total: Long) {
        if (!wakeReady) return
        // Процессор занят другим: старый звук бесполезен, поток начнётся заново.
        if (queued.get() > QUEUE) return restart()
        queued.incrementAndGet()
        onWakeThread {
            queued.decrementAndGet()
            try { hear(voice, total) } catch (t: Throwable) { Diag.err("распознавание", "имя: ${t.message}"); drop() }
        }
    }

    override fun restart() = onWakeThread { drop() }

    private fun drop() { ear?.drop() }

    private fun hear(voice: FloatArray, total: Long) {
        val e = ear ?: return
        e.hear(voice, total)?.let { e.answer(onWake(it)) }
    }

    // ---------- фраза ----------

    override fun decode(pcm: FloatArray): Future<String> {
        val task = FutureTask(Callable { text(pcm) })
        try { exactWork.execute(task) } catch (_: RejectedExecutionException) { task.cancel(false) }
        return task
    }

    override fun confirm(pcm: FloatArray) = if (exactReady && !hot()) decode(pcm) else null

    private fun text(raw: FloatArray): String {
        if (raw.size < Dsp.RATE / 5) return ""
        val pcm = Dsp.even(raw)
        val e = exact
        if (e == null || (hot() && wakeReady)) return byFlow(pcm)
        return try {
            e.text(pcm)
        } catch (t: Throwable) {
            Diag.err("распознавание", "${t.javaClass.simpleName} ${t.message}")
            byFlow(pcm)
        }
    }

    /** Запасной путь: точная модель не загрузилась или магнитола перегрета. */
    private fun byFlow(pcm: FloatArray): String = try {
        wakeWork.submit(Callable {
            if (ear == null) makeEar()
            ear?.text(pcm) ?: ""
        }).get()
    } catch (e: Exception) {
        Diag.err("распознавание", "запасная модель: ${e.cause?.message ?: e.message}")
        ""
    }

    private fun hot() = try {
        ctx.getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    } catch (_: RuntimeException) {
        false
    }

    fun close() {
        wakeReady = false
        exactReady = false
        // Движки освобождают свои же потоки, когда закончат текущую работу.
        try { exactWork.execute { exact?.close(); exact = null } } catch (_: RejectedExecutionException) {}
        onWakeThread { ear?.close(); ear = null }
        exactWork.shutdown()
        wakeWork.shutdown()
    }

    private companion object {
        const val QUEUE = 60
    }
}
