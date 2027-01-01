package ru.bz3x.assistant.voice

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import ru.bz3x.assistant.Journal
import ru.bz3x.assistant.Prefs
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Голос. Порядок в режиме auto: запись из кэша, затем офлайн-голос, а запись фразы докачивается на потом.
 * cloud: кэш, сеть, офлайн. local: только офлайн. Ошибка звука не роняет службу, зависший звук обрывает сторож.
 */
class MouthV2(private val ctx: Context, private val cloud: CloudClient) : MouthPort {
    val cache = TtsCache(File(ctx.filesDir, "tts_cache"))
    private val maker = Executors.newSingleThreadExecutor { Thread(it, "toy-tts") }
    private val fetch = Executors.newSingleThreadScheduledExecutor { Thread(it, "toy-warm").apply { priority = Thread.MIN_PRIORITY } }
    private val warming = AtomicBoolean()
    @Volatile private var warmWait = WARM_RETRY_S
    private val turn = AtomicInteger()
    private var engine: OfflineTts? = null

    @Volatile var localReady = false
        private set
    /** Чем прозвучала последняя фраза: cache, cloud, local, none. */
    @Volatile var last = "none"
        private set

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

    /** Сказать и дождаться конца. [speech]: готовая речь из облака. false: фраза не прозвучала. */
    override fun say(text: String, speech: Speech?): Boolean {
        val clean = RuText.forSpeech(text)
        if (clean.none { it.isLetterOrDigit() }) return false
        val my = turn.incrementAndGet()
        val active = { turn.get() == my }
        val mode = Prefs.ttsMode
        val ok = try {
            when (mode) {
                "local" -> local(clean, active) || recorded(clean, active)
                "cloud" -> given(clean, speech, active) || recorded(clean, active) || network(clean, active) || local(clean, active)
                else -> given(clean, speech, active) || recorded(clean, active) || local(clean, active) || network(clean, active)
            }
        } catch (e: RuntimeException) {
            Diag.err("голос", "${e.javaClass.simpleName} ${e.message}")
            false
        }
        if (!ok) {
            last = "none"
            Diag.err("голос", "фраза не прозвучала")
        }
        return ok
    }

    private fun given(text: String, speech: Speech?, active: () -> Boolean): Boolean {
        if (speech == null) return false
        val f = cache.put(text, speech) ?: temp(speech.bytes) ?: return false
        return play(f, active).also { if (it) last = "cloud" }
    }

    private fun recorded(text: String, active: () -> Boolean): Boolean {
        val f = cache.get(text) ?: return false
        return play(f, active).also { if (it) last = "cache" }
    }

    private fun network(text: String, active: () -> Boolean): Boolean = given(text, cloud.tts(text), active)

    /** Запись не для хранения или диск её не принял: играем из временного файла. */
    private fun temp(sound: ByteArray): File? {
        if (!TtsCache.isSound(sound)) {
            Diag.err("голос", "облако прислало не звук")
            return null
        }
        return try { File(ctx.cacheDir, "say.snd").apply { writeBytes(sound) } } catch (_: IOException) { null }
    }

    // ---------- запись ----------

    private fun play(f: File, active: () -> Boolean): Boolean {
        for (a in listOf(AudioFocusController.SPEECH, AudioFocusController.MEDIA)) {
            if (!active()) return true
            val done = CountDownLatch(1)
            val failed = AtomicBoolean()
            val mp = MediaPlayer()
            try {
                mp.setAudioAttributes(a)
                mp.setOnCompletionListener { done.countDown() }
                mp.setOnErrorListener { _, what, extra ->
                    Diag.err("голос", "запись: $what $extra")
                    failed.set(true)
                    done.countDown()
                    true
                }
                mp.setDataSource(f.absolutePath)
                mp.prepare()
                val speed = Prefs.speed
                if (speed != 1f) try { mp.playbackParams = PlaybackParams().setSpeed(speed) } catch (_: RuntimeException) {}
                mp.start()
                val length = mp.duration.takeIf { it > 0 }?.let { (it / speed).toLong() } ?: WATCHDOG_MAX_MS
                val until = System.nanoTime() + minOf(length + WATCHDOG_MS, WATCHDOG_MAX_MS) * 1_000_000
                while (active() && !done.await(30, TimeUnit.MILLISECONDS)) {
                    if (System.nanoTime() > until) {
                        Diag.err("голос", "запись зависла, остановлена сторожем")
                        break
                    }
                }
                if (!failed.get()) return true
            } catch (e: IOException) {
                Diag.err("голос", "запись не открылась: ${e.message}")
                f.delete() // повреждённая запись скачается заново
                return false
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return true
            } catch (e: RuntimeException) {
                Diag.err("голос", "MediaPlayer: ${e.javaClass.simpleName}")
            } finally {
                try { mp.release() } catch (_: RuntimeException) {}
            }
        }
        return false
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
                if (!PcmPlayer.play(cur.first, cur.second, active)) return heard
                heard = true
                last = "local"
            }
            if (Prefs.ttsMode != "local") later(text)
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
            val a = engine?.generate(s, 0, Prefs.speed) ?: return@Callable null
            if (a.samples.isEmpty() || a.sampleRate <= 0) return@Callable null
            // Тишина по краям: первый и последний звук не обрезаются выходом магнитолы.
            val pad = a.sampleRate / 20
            val pcm = ShortArray(a.samples.size + 3 * pad)
            Dsp.toPcm16(a.samples).copyInto(pcm, pad)
            pcm to a.sampleRate
        },
    )

    // ---------- запас записей ----------

    /** Короткая фраза без чисел повторится: её запись скачивается на будущее. */
    private fun later(text: String) {
        if (text.length > 90 || text.any { it.isDigit() } || cache.has(text)) return
        background(0) { cloud.tts(text)?.let { cache.put(text, it) } }
    }

    /** Скачать постоянные ответы. Нет связи или кончилась бесплатная норма голоса:
     *  попытка повторится через 5 минут, дальше вдвое реже, но не реже раза в час. */
    override fun warm() = warm(0)

    private fun warm(delayS: Long) {
        if (Prefs.ttsMode == "local" || !warming.compareAndSet(false, true)) return
        background(delayS) {
            var left = 0
            try {
                for (p in Phrases.WARM) {
                    if (cache.has(p)) continue
                    val s = cloud.tts(p)
                    if (s == null || cache.put(p, s) == null) { left++; break }
                    warmWait = WARM_RETRY_S
                    Thread.sleep(WARM_STEP_MS) // облако принимает не больше 60 запросов в минуту
                }
            } finally {
                warming.set(false)
            }
            Journal.w("mouth", "записей голоса: ${cache.count()}")
            if (left > 0) {
                val wait = warmWait
                warmWait = minOf(wait * 2, WARM_RETRY_MAX_S)
                warm(wait)
            }
        }
    }

    private fun background(delayS: Long, f: () -> Unit) {
        try {
            fetch.schedule({
                try { f() } catch (_: InterruptedException) {} catch (t: Throwable) { Diag.err("голос", "прогрев: ${t.javaClass.simpleName}") }
            }, delayS, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    fun close() {
        stop()
        localReady = false
        fetch.shutdownNow()
        try { maker.execute { engine?.free(); engine = null } } catch (_: RejectedExecutionException) {}
        maker.shutdown()
    }

    private companion object {
        const val WATCHDOG_MS = 3_000L
        const val WATCHDOG_MAX_MS = 15_000L
        const val SYNTH_S = 12L
        const val WARM_FIRST_S = 20L
        const val WARM_RETRY_S = 300L
        const val WARM_RETRY_MAX_S = 3_600L
        const val WARM_STEP_MS = 1_300L
    }
}
