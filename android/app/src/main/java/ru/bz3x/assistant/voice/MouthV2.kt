package ru.bz3x.assistant.voice

import android.content.Context
import android.media.AudioAttributes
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
 * Голос. Порядок в режиме auto: запись из кэша, затем офлайн-голос, а запись частой фразы докачивается на потом.
 * cloud: кэш, сеть, офлайн. local: только офлайн. Ошибка звука не роняет службу, зависший звук обрывает сторож.
 */
class MouthV2(private val ctx: Context, private val cloud: CloudClient) : MouthPort {
    val cache = TtsCache(File(ctx.filesDir, "tts_cache"))
    private val budget = TtsBudget(PER_DAY, { Prefs.ttsBudget }, { Prefs.ttsBudget = it })
    private val maker = Executors.newSingleThreadExecutor { Thread(it, "toy-tts") }
    private val fetch = Executors.newSingleThreadScheduledExecutor { Thread(it, "toy-warm").apply { priority = Thread.MIN_PRIORITY } }
    private val warming = AtomicBoolean()
    @Volatile private var warmWait = WARM_RETRY_S
    private val turn = AtomicInteger()
    private var engine: OfflineTts? = null
    /** Сколько раз фраза звучала без записи. Скачивается только то, что повторяется. */
    private val heard = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Int>) = size > 200
    }

    @Volatile var localReady = false
        private set
    @Volatile override var last = "none"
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
                else -> given(clean, speech, active) || recorded(clean, active) || local(clean, active).also { if (it) later(text, clean) } || network(clean, active)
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

    /** Речь из облака: WAV играется прямо из памяти, MP3 из файла. */
    private fun given(text: String, speech: Speech?, active: () -> Boolean): Boolean {
        if (speech == null) return false
        if (!TtsCache.isSound(speech.bytes)) {
            Diag.err("голос", "облако прислало не звук")
            return false
        }
        val wav = Wav.decode(speech.bytes)
        val file = cache.put(text, speech)
        val ok = if (wav != null) PcmPlayer.play(wav.pcm, wav.rate, Prefs.speed, active) else (file ?: temp(speech.bytes))?.let { play(it, active) } ?: false
        if (ok) last = "cloud"
        return ok
    }

    private fun recorded(text: String, active: () -> Boolean): Boolean {
        val f = cache.get(text) ?: return false
        return play(f, active).also { if (it) last = "cache" }
    }

    private fun network(text: String, active: () -> Boolean): Boolean = given(text, cloud.tts(text).speech, active)

    /** Запись не для хранения или диск её не принял: играем из временного файла. */
    private fun temp(sound: ByteArray): File? = try { File(ctx.cacheDir, "say.snd").apply { writeBytes(sound) } } catch (_: IOException) { null }

    // ---------- запись ----------

    private fun play(f: File, active: () -> Boolean): Boolean {
        val wav = try { f.inputStream().use { i -> val head = ByteArray(12); if (i.read(head) == 12 && Wav.isWav(head)) Wav.decode(f.readBytes()) else null } } catch (_: IOException) { null }
        if (wav != null) return PcmPlayer.play(wav.pcm, wav.rate, Prefs.speed, active)
        for (a in listOf(AudioFocusController.SPEECH, AudioFocusController.MEDIA)) {
            if (!active()) return true
            when (media(f, a, active)) {
                true -> return true
                false -> {}
                null -> break
            }
        }
        f.delete() // запись не играется: она скачается заново, а фразу скажет другой голос
        return false
    }

    /** true: прозвучало; false: не вышло с этим видом звука; null: файл повреждён или проигрыватель завис. */
    private fun media(f: File, attrs: AudioAttributes, active: () -> Boolean): Boolean? {
        val ready = CountDownLatch(1)
        val done = CountDownLatch(1)
        val failed = AtomicBoolean()
        val mp = MediaPlayer()
        /** Ждёт событие проигрывателя. false: время вышло. */
        fun wait(l: CountDownLatch, ms: Long): Boolean {
            val until = System.nanoTime() + ms * 1_000_000
            while (active() && !l.await(20, TimeUnit.MILLISECONDS)) if (System.nanoTime() > until) return false
            return true
        }
        try {
            mp.setAudioAttributes(attrs)
            mp.setOnPreparedListener { ready.countDown() }
            mp.setOnCompletionListener { done.countDown() }
            mp.setOnErrorListener { _, what, extra ->
                Diag.err("голос", "запись: $what $extra")
                failed.set(true)
                ready.countDown()
                done.countDown()
                true
            }
            mp.setDataSource(f.absolutePath)
            mp.prepareAsync()
            if (!wait(ready, PREPARE_MS)) {
                Diag.err("голос", "запись не подготовилась за $PREPARE_MS мс")
                return null
            }
            if (!active()) return true
            if (failed.get()) return false
            val speed = Prefs.speed
            if (speed != 1f) try { mp.playbackParams = PlaybackParams().setSpeed(speed) } catch (_: RuntimeException) {}
            mp.start()
            val length = mp.duration.takeIf { it > 0 }?.let { (it / speed).toLong() } ?: WATCHDOG_MAX_MS
            if (!wait(done, minOf(length + WATCHDOG_MS, WATCHDOG_MAX_MS))) {
                Diag.err("голос", "запись зависла, остановлена сторожем")
                // Почти всё прозвучало: повторять фразу другим голосом незачем.
                return if (mp.currentPosition > length / 2) true else null
            }
            if (!active()) { mp.setVolume(0f, 0f); Thread.sleep(PcmPlayer.HUSH_MS) }
            return !failed.get()
        } catch (e: IOException) {
            Diag.err("голос", "запись не открылась: ${e.message}")
            return null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return true
        } catch (e: RuntimeException) {
            Diag.err("голос", "MediaPlayer: ${e.javaClass.simpleName}")
            return false
        } finally {
            try { mp.release() } catch (_: RuntimeException) {}
        }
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
                last = "local"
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

    /** Короткая фраза без чисел прозвучала второй раз: её запись скачивается на будущее. */
    private fun later(raw: String, text: String) {
        if (text.length > 60 || raw.any { it.isDigit() } || cache.has(text)) return
        val times = synchronized(heard) { ((heard[text] ?: 0) + 1).also { heard[text] = it } }
        if (times >= 2) background(LATER_S) { fetchOne(text) }
    }

    /** true: запись есть. Отказ по норме или ключу останавливает весь фон. */
    private fun fetchOne(text: String): Boolean {
        if (cache.has(text)) return true
        if (budget.left() <= 0) return false
        budget.spend()
        val r = cloud.tts(text)
        if (r.code in STOP_CODES) {
            budget.rest()
            Journal.w("mouth", "облако отказало в голосе (код ${r.code}): фоновая загрузка отложена")
        }
        return r.speech != null && cache.put(text, r.speech) != null
    }

    /** Скачать частые ответы. Готовые записи не скачиваются повторно. */
    override fun warm() = warm(0)

    private fun warm(delayS: Long) {
        if (Prefs.ttsMode == "local" || !warming.compareAndSet(false, true)) return
        step(delayS)
    }

    /** По одной записи за раз с паузой: бесплатный голос принимает считаные запросы в минуту. */
    private fun step(delayS: Long) {
        val queued = background(delayS) {
            val next = Phrases.WARM.firstOrNull { !cache.has(RuText.forSpeech(it)) }
            when {
                next == null || Prefs.ttsMode == "local" || budget.left() <= 0 -> {
                    warming.set(false)
                    Journal.w("mouth", "записей голоса: ${cache.count()}")
                }
                cloud.busy || !cloud.online() -> step(WARM_STEP_S) // живой разговор важнее
                fetchOne(RuText.forSpeech(next)) -> { warmWait = WARM_RETRY_S; step(WARM_STEP_S) }
                budget.left() <= 0 -> warming.set(false)
                else -> {
                    val wait = warmWait
                    warmWait = minOf(wait * 2, WARM_RETRY_MAX_S)
                    step(wait)
                }
            }
        }
        if (!queued) warming.set(false)
    }

    private fun background(delayS: Long, f: () -> Unit): Boolean = try {
        fetch.schedule({
            try { f() } catch (_: InterruptedException) {} catch (t: Throwable) { warming.set(false); Diag.err("голос", "прогрев: ${t.javaClass.simpleName}") }
        }, delayS, TimeUnit.SECONDS)
        true
    } catch (_: RejectedExecutionException) {
        false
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
        const val WARM_STEP_S = 25L
        const val LATER_S = 5L
        const val PREPARE_MS = 2_500L
        /** Фоновых запросов голоса в сутки. */
        const val PER_DAY = 15
        val STOP_CODES = setOf(401, 403, 429)
    }
}
