package ru.bz3x.assistant.voice

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Чем сказать фразу: записью с полки, голосом по сети или офлайн-голосом. Здесь только порядок и сроки, без Android: звук,
 * сеть и синтез приходят снаружи, поэтому порядок проверяется тестами.
 */
class Speaker(
    /** Вечная полка: собственные фразы Тоя, проверенные на слух. */
    private val cache: TtsCache,
    /** Сменная полка: погода, время, ответы на вопросы и записи, которые ещё не проверены. */
    private val once: TtsCache,
    private val live: VoiceGate,
    private val wire: ExecutorService,
    private val out: Out,
) {
    /** Всё, что снаружи. */
    interface Out {
        val online: Boolean
        /** auto, cloud (ждать сеть дольше) или local (только офлайн). */
        val mode: String
        /** Сыграть и дождаться конца. false: звука не было. */
        fun play(pcm: ShortArray, rate: Int, active: () -> Boolean): Boolean
        fun local(text: String, active: () -> Boolean): Boolean
        fun fetch(text: String): CloudClient.Voice
        /** Запись одного предложения: проверить на слух и хранить вечно. */
        fun promote(text: String, s: Wav.Sound, voice: String)
        /** Предложение, которого не хватило: записать раньше остальных. */
        fun wish(text: String)
    }

    /** Чем прозвучала последняя фраза: cache, cloud, local или none. */
    @Volatile var last = "none"
        private set

    /** [clean]: текст после нормализатора. */
    fun say(clean: String, take: Take, active: () -> Boolean): Boolean {
        if (take.waitS > 0) live.refused(take.waitS)
        last = "none"
        val ok = if (out.mode == "local") local(clean, active) || recorded(clean, active)
        else given(clean, take, active) || recorded(clean, active) || (!take.tried && network(clean, take.own, active)) || local(clean, active)
        if (ok && take.own && out.mode != "local") RuText.sentences(clean).map(RuText::closed).filterNot(cache::has).forEach(out::wish)
        return ok
    }

    private fun local(text: String, active: () -> Boolean) = out.local(text, active).also { if (it) last = "local" }

    /** Записанный вариант, который дольше всех не звучал. Ничего не записано: основной. */
    fun choose(options: List<String>): String {
        if (options.size < 2) return options[0]
        val ready = options.map { o -> o to RuText.sentences(RuText.forSpeech(o)) }.filter { (_, parts) -> parts.isNotEmpty() && parts.all { cache.has(it) || once.has(it) } }
        // Звучал любой кусок варианта: звучал и сам вариант.
        return ready.minByOrNull { (_, parts) -> parts.maxOf { maxOf(cache.usedAt(it), once.usedAt(it)) } }?.first ?: options[0]
    }

    private fun find(text: String): Wav.Sound? = cache.get(text) ?: once.get(text)

    private fun play(s: Wav.Sound, lastPart: Boolean, by: String, active: () -> Boolean): Boolean =
        out.play(Cut.padded(s, if (lastPart) TAIL_MS else GAP_MS), s.rate, active).also { if (it) last = by }

    /** Речь приехала вместе с ответом. */
    private fun given(text: String, take: Take, active: () -> Boolean): Boolean {
        val raw = take.speech ?: return false
        val s = Wav.decode(raw.bytes)?.let(Cut::clean)?.takeIf { Cut.plausible(text, it) }
        if (s == null) {
            Diag.err("голос", "облако прислало не ту речь")
            return false
        }
        live.ok()
        keep(text, s, raw, take.own)
        return play(s, true, "cloud", active)
    }

    /** Вся фраза или все её предложения уже записаны. */
    private fun recorded(text: String, active: () -> Boolean): Boolean {
        find(text)?.let { return play(it, true, "cache", active) }
        val parts = RuText.sentences(text).map { find(it) ?: return false }
        for ((i, s) in parts.withIndex()) {
            if (!active()) return true
            if (!play(s, i == parts.size - 1, "cache", active)) return i > 0
        }
        return parts.isNotEmpty()
    }

    /**
     * Записи нет: фраза по сети. Не хватает одного предложения: просится только оно, а записанное начало звучит, пока оно
     * едет. Опоздавшая речь не пропадает: она ляжет на полку и в следующий раз прозвучит сразу.
     */
    private fun network(text: String, own: Boolean, active: () -> Boolean): Boolean {
        if (!live.open() || !out.online) return false
        val parts = RuText.sentences(text)
        val have = parts.map(::find)
        val gap = have.indices.filter { have[it] == null }
        if (gap.isEmpty()) return false
        if (live.sluggish() && out.mode != "cloud") {
            if (own) gap.take(1).forEach { ask(parts[it], true) }
            return false
        }
        if (!own || gap.size > 1) {
            val s = await(ask(text, own), active)
            return !active() || s != null && play(s, true, "cloud", active)
        }
        val at = gap[0]
        val coming = ask(parts[at], own)
        val ahead = if (live.healthy()) at else 0
        for (i in 0 until ahead) if (!active() || !play(have[i]!!, false, "cache", active)) return true
        val s = await(coming, active)
        if (!active()) return true
        if (s == null) {
            // Начало уже прозвучало: остаток договаривает офлайн-голос.
            return ahead > 0 && local(parts.drop(at).joinToString(" "), active)
        }
        for (i in ahead until parts.size) if (!active() || !play(have[i] ?: s, i == parts.size - 1, if (i == at) "cloud" else "cache", active)) return true
        last = "cloud"
        return true
    }

    private fun ask(text: String, own: Boolean): Future<Wav.Sound?> = wire.submit(Callable {
        val from = System.nanoTime()
        val r = out.fetch(RuText.closed(text))
        if (r.speech == null) {
            if (!live.refused(r.code, r.retryS)) live.silence()
            return@Callable null
        }
        live.ok((System.nanoTime() - from) / 1_000_000)
        // Зачитанная вслух подача, обрыв и бормотание слышны по длине: такое не звучит и не хранится.
        val s = Wav.decode(r.speech.bytes)?.let(Cut::clean)?.takeIf { Cut.plausible(text, it) }
        if (s != null) keep(text, s, r.speech, own) else Diag.err("голос", "запись не похожа на фразу")
        s
    })

    private fun await(f: Future<Wav.Sound?>, active: () -> Boolean): Wav.Sound? {
        val until = System.nanoTime() + (if (out.mode == "cloud") LIVE_LONG_MS else VoiceGate.PATIENCE_MS) * 1_000_000
        while (active()) {
            try {
                return f.get(20, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                if (System.nanoTime() > until) return null
            } catch (e: ExecutionException) {
                Diag.err("голос", "сеть: ${e.cause?.javaClass?.simpleName}")
                return null
            }
        }
        return null
    }

    /** Сразу на сменную полку, а собственная фраза после проверки на слух переезжает на вечную. */
    private fun keep(text: String, s: Wav.Sound, raw: Speech, own: Boolean) {
        if (cache.has(text)) return
        once.put(text, s, raw.voice)
        if (own && raw.keep && RuText.sentences(text).size == 1) out.promote(text, s, raw.voice)
    }

    companion object {
        const val TAIL_MS = 100
        private const val GAP_MS = 130
        private const val LIVE_LONG_MS = 7_000L
    }
}
