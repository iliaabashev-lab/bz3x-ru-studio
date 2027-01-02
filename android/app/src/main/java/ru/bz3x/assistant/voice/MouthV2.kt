package ru.bz3x.assistant.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import ru.bz3x.assistant.Journal
import ru.bz3x.assistant.Prefs
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Голос. Один порядок на всё: вечная запись Algenib (сразу) → та же фраза по сети, и запись остаётся навсегда → офлайн-голос
 * ruslan, а фраза встаёт первой в очередь на запись. Норма кончилась или сеть молчит: офлайн-голос вступает без ожидания.
 * Порядок и сроки в [Speaker], запас записей в [Warmer], здесь звук, синтез и расписание.
 * Режим cloud ждёт сеть дольше, local говорит только офлайн. Ошибка звука не роняет службу, зависший звук обрывает сторож.
 */
class MouthV2(private val ctx: Context, private val cloud: CloudClient) : MouthPort {
    /** Вечная полка: собственные фразы Тоя, проверенные на слух. */
    val cache = TtsCache(File(ctx.filesDir, "tts_voice"))
    /** Сменная полка: погода, время, ответы на вопросы и записи, которые ещё не проверены. */
    private val once = TtsCache(File(ctx.filesDir, "tts_cache"), ONCE_BYTES)
    private val live = VoiceGate()
    private val stock = VoiceGate({ Prefs.ttsBudget }, { Prefs.ttsBudget = it })
    private val maker = Executors.newSingleThreadExecutor { Thread(it, "toy-tts") }
    private val wire = Executors.newCachedThreadPool { Thread(it, "toy-voice").apply { isDaemon = true } }
    private val fetch = Executors.newSingleThreadScheduledExecutor { Thread(it, "toy-warm").apply { priority = Thread.MIN_PRIORITY } }
    private val turn = AtomicInteger()
    private var engine: OfflineTts? = null
    private val warmer = Warmer({ Phrases.CATALOG }, cache::has, cloud::batch, ::accept, stock, ::occupied)
    private var planned: ScheduledFuture<*>? = null
    @Volatile private var speaking = false
    private val born = System.nanoTime()

    /** Собственный слух: им проверяется запись перед вечным хранением. null: слух ещё не готов. */
    var hear: (FloatArray) -> String? = { null }
    var hearing: () -> Boolean = { false }
    /** Идёт разговор с водителем. */
    var talking: () -> Boolean = { false }

    @Volatile var localReady = false
        private set
    override val last get() = speaker.last

    fun load() {
        maker.execute {
            try {
                engine = OfflineTts(
                    ctx.assets,
                    OfflineTtsConfig(
                        model = OfflineTtsModelConfig(
                            vits = OfflineTtsVitsModelConfig(
                                model = "models/tts/model.onnx", tokens = "models/tts/tokens.txt", dataDir = espeak(),
                            ),
                            numThreads = 3,
                        ),
                        maxNumSentences = 1,
                    ),
                )
                localReady = true
                Journal.w("mouth", "офлайн-голос готов")
            } catch (t: Throwable) {
                Diag.err("голос", "офлайн-модель: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        warm(WARM_FIRST_S)
    }

    // espeak-ng читает словари только с диска, поэтому после каждого обновления они копируются из APK.
    private fun espeak(): String {
        val dst = File(ctx.filesDir, "espeak-ng-data")
        val mark = File(dst, ".version")
        val ver = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode.toString()
        if (mark.exists() && mark.readText() == ver) return dst.absolutePath
        dst.deleteRecursively()
        copy("espeak-ng-data", dst)
        mark.writeText(ver)
        return dst.absolutePath
    }

    private fun copy(path: String, dst: File) {
        val list = ctx.assets.list(path) ?: emptyArray()
        if (list.isEmpty()) {
            dst.parentFile?.mkdirs()
            ctx.assets.open(path).use { i -> dst.outputStream().use { i.copyTo(it) } }
            return
        }
        dst.mkdirs()
        for (name in list) copy("$path/$name", File(dst, name))
    }

    override fun stop() { turn.incrementAndGet() }

    /** Сказать и дождаться конца. false: фраза не прозвучала. */
    override fun say(text: String, take: Take): Boolean {
        val clean = RuText.forSpeech(text)
        if (clean.none { it.isLetterOrDigit() }) return false
        val my = turn.incrementAndGet()
        speaking = true
        val ok = try {
            speaker.say(clean, take) { turn.get() == my }
        } catch (e: RuntimeException) {
            Diag.err("голос", "${e.javaClass.simpleName} ${e.message}")
            false
        } finally {
            speaking = false
        }
        if (!ok) Diag.err("голос", "фраза не прозвучала")
        return ok
    }

    override fun choose(options: List<String>) = speaker.choose(options)

    private val out = object : Speaker.Out {
        override val online get() = cloud.online()
        override val mode get() = Prefs.ttsMode
        override fun play(pcm: ShortArray, rate: Int, active: () -> Boolean) = PcmPlayer.play(pcm, rate, Prefs.speed, active)
        override fun local(text: String, active: () -> Boolean) = this@MouthV2.local(text, active)
        override fun fetch(text: String) = cloud.tts(text)
        override fun promote(text: String, s: Wav.Sound, voice: String) = promote(text, s, voice, 5)
        override fun wish(text: String) { warmer.wish(text); warm(WISH_S) }
    }
    private val speaker = Speaker(cache, once, live, wire, out)

    private fun promote(text: String, s: Wav.Sound, voice: String, tries: Int) {
        background(CHECK_S * 1000) { if (!talking()) accept(text, s, voice) else if (tries > 0) promote(text, s, voice, tries - 1) }
    }

    // ---------- офлайн-голос ----------

    private fun local(text: String, active: () -> Boolean): Boolean {
        val parts = RuText.sentences(text)
        if (parts.isEmpty()) return false
        var heard = false
        var next: Future<Pair<ShortArray, Int>?>? = null
        try {
            next = make(parts[0])
            for (i in parts.indices) {
                val cur = next?.get(SYNTH_S, TimeUnit.SECONDS) ?: return heard
                next = if (i + 1 < parts.size) make(parts[i + 1]) else null
                if (!active()) return true
                if (!PcmPlayer.play(cur.first, cur.second, 1f, active)) return heard
                heard = true
            }
            return true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return true
        } catch (e: Exception) {
            Diag.err("голос", "синтез: ${e.cause?.message ?: e.javaClass.simpleName}")
            return heard
        } finally {
            next?.cancel(false)
        }
    }

    private fun make(s: String): Future<Pair<ShortArray, Int>?> = maker.submit(
        Callable {
            val a = engine?.generate(PiperText.of(s), 0, Prefs.speed) ?: return@Callable null
            if (a.samples.isEmpty() || a.sampleRate <= 0) return@Callable null
            // Громкость та же, что у записей: при смене голоса водитель не тянется к ручке.
            val s16 = Wav.Sound(Cut.level(Dsp.toPcm16(a.samples), a.sampleRate), a.sampleRate)
            Cut.padded(s16, Speaker.TAIL_MS) to a.sampleRate
        },
    )

    // ---------- запас записей ----------

    /** Последняя проверка перед вечной полкой: Той слушает запись своим же слухом и сверяет слова. */
    private fun accept(text: String, s: Wav.Sound, voice: String): Boolean {
        val wave = Resampler(s.rate).process(FloatArray(s.pcm.size) { s.pcm[it] / 32768f })
        val heard = try { hear(wave) } catch (_: RuntimeException) { null }
        if (heard != null && !Cut.alike(text, heard)) {
            Journal.w("mouth", "запись отклонена: «$text», а слышно «$heard»")
            return false
        }
        return cache.put(text, s, voice)
    }

    /** Готовить записи в фоне. Сеть сменилась или изменились настройки: попробовать сразу. */
    override fun warm() {
        live.fresh()
        warm(0)
    }

    /** Живой разговор важнее записей; без собственного слуха вечная полка ждёт, но не дольше трёх минут. */
    private fun occupied() = cloud.busy || speaking || talking() || !cloud.online() || !hearing() && (System.nanoTime() - born) / 1_000_000 < EARS_MS

    private fun warm(delayS: Long) = plan(delayS * 1000)

    @Synchronized
    private fun plan(delayMs: Long) {
        if (Prefs.ttsMode == "local") return
        planned?.cancel(false) // ждали дольше, чем теперь нужно
        planned = background(delayMs) {
            val next = warmer.step()
            if (next >= 0) plan(next) else Journal.w("mouth", "записей голоса: ${cache.count()} из ${Phrases.CATALOG.size}")
        }
    }

    private fun background(delayMs: Long, f: () -> Unit): ScheduledFuture<*>? = try {
        fetch.schedule({
            try { f() } catch (_: InterruptedException) {} catch (t: Throwable) { Diag.err("голос", "запас: ${t.javaClass.simpleName}") }
        }, delayMs, TimeUnit.MILLISECONDS)
    } catch (_: RejectedExecutionException) {
        null
    }

    fun close() {
        stop()
        localReady = false
        fetch.shutdownNow()
        wire.shutdownNow()
        try { maker.execute { engine?.free(); engine = null } } catch (_: RejectedExecutionException) {}
        maker.shutdown()
    }

    private companion object {
        const val SYNTH_S = 12L
        const val WARM_FIRST_S = 20L
        const val WISH_S = 8L
        const val CHECK_S = 4L
        const val EARS_MS = 180_000L
        const val ONCE_BYTES = 40L * 1024 * 1024
    }
}
