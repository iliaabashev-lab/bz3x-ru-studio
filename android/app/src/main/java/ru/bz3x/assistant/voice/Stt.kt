package ru.bz3x.assistant.voice

import android.content.Context
import android.os.PowerManager
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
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
class Stt(private val ctx: Context, private val onWake: (at: Long, rest: String) -> Unit) : SttPort {
    private val exactWork = Executors.newSingleThreadExecutor { Thread(it, "toy-stt") }
    private val wakeWork = Executors.newSingleThreadExecutor { Thread(it, "toy-wake") }
    private var exact: OfflineRecognizer? = null
    private var flow: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private var base = 0L            // место начала потока в записи, отсчёты
    private val queued = AtomicInteger()
    @Volatile var exactReady = false
        private set
    @Volatile override var wakeReady = false
        private set

    fun load(wake: Boolean) {
        exactWork.execute {
            try {
                exact = OfflineRecognizer(
                    ctx.assets,
                    OfflineRecognizerConfig(
                        modelConfig = OfflineModelConfig(
                            nemo = OfflineNemoEncDecCtcModelConfig(model = "models/asr/model.int8.onnx"),
                            tokens = "models/asr/tokens.txt",
                            numThreads = 3,
                        ),
                    ),
                )
                exactReady = true
                Journal.w("stt", "точная модель готова")
            } catch (t: Throwable) {
                Diag.err("распознавание", "GigaAM: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        if (wake) loadWake()
    }

    override fun loadWake() = onWakeThread { if (flow == null) makeFlow() }

    private fun makeFlow() {
        try {
            flow = OnlineRecognizer(
                ctx.assets,
                OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = Dsp.RATE, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = "models/kws/encoder.int8.onnx",
                            decoder = "models/kws/decoder.onnx",
                            joiner = "models/kws/joiner.int8.onnx",
                        ),
                        tokens = "models/kws/tokens.txt",
                        numThreads = 2,
                        modelType = "zipformer2",
                    ),
                    endpointConfig = EndpointConfig(
                        rule1 = EndpointRule(false, 3.0f, 0.0f),
                        rule2 = EndpointRule(true, 1.2f, 0.0f),
                        rule3 = EndpointRule(false, 0.0f, 20.0f),
                    ),
                    enableEndpoint = true,
                ),
            )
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

    private fun drop() {
        stream?.release()
        stream = null
    }

    private fun hear(voice: FloatArray, total: Long) {
        val r = flow ?: return
        // Новый поток на каждый отрезок: отметки времени точно считаются от base.
        val s = stream ?: r.createStream().also { stream = it; base = total - voice.size }
        s.acceptWaveform(voice, Dsp.RATE)
        while (r.isReady(s)) r.decode(s)
        val res = r.getResult(s)
        if (res.tokens.isNotEmpty()) {
            val hit = WakeWord.find(WakeWord.words(res.tokens, res.timestamps), (total - base).toFloat() / Dsp.RATE)
            if (hit != null) {
                val at = base + (hit.start * Dsp.RATE).toLong()
                drop()
                onWake(at, hit.rest)
                return
            }
        }
        if (r.isEndpoint(s)) drop()
    }

    // ---------- фраза ----------

    override fun decode(pcm: FloatArray): Future<String> {
        val task = FutureTask(Callable { text(pcm) })
        try { exactWork.execute(task) } catch (_: RejectedExecutionException) { task.cancel(false) }
        return task
    }

    private fun text(pcm: FloatArray): String {
        if (pcm.size < Dsp.RATE / 5) return ""
        val e = exact
        if (e == null || (hot() && wakeReady)) return byFlow(pcm)
        val s = e.createStream()
        return try {
            s.acceptWaveform(pcm, Dsp.RATE)
            e.decode(s)
            e.getResult(s).text.trim()
        } catch (t: Throwable) {
            Diag.err("распознавание", "${t.javaClass.simpleName} ${t.message}")
            byFlow(pcm)
        } finally {
            s.release()
        }
    }

    /** Запасной путь: точная модель не загрузилась или магнитола перегрета. */
    private fun byFlow(pcm: FloatArray): String = try {
        wakeWork.submit(Callable {
            if (flow == null) makeFlow()
            val r = flow ?: return@Callable ""
            val s = r.createStream()
            try {
                s.acceptWaveform(pcm, Dsp.RATE)
                s.acceptWaveform(FloatArray(Dsp.RATE / 2), Dsp.RATE)
                s.inputFinished()
                while (r.isReady(s)) r.decode(s)
                r.getResult(s).text.trim()
            } finally {
                s.release()
            }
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
        try { exactWork.execute { exact?.release(); exact = null } } catch (_: RejectedExecutionException) {}
        onWakeThread { drop(); flow?.release(); flow = null }
        exactWork.shutdown()
        wakeWork.shutdown()
    }

    private companion object {
        const val QUEUE = 60
    }
}
