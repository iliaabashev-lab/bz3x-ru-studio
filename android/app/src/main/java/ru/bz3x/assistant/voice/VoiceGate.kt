package ru.bz3x.assistant.voice

/**
 * Можно ли сейчас просить у облака голос. Бесплатная норма Google мала, и упереться в неё в дороге нельзя: после отказа Той
 * не стучится до срока, который назвало облако, а говорит записями и офлайн-голосом, не теряя ни секунды. Два молчания
 * подряд тоже пауза: слабая сеть не должна стоить водителю трёх секунд на каждой фразе. [load] и [save] держат срок в
 * настройках, чтобы его пережил перезапуск.
 */
class VoiceGate(private val load: () -> String = { "" }, private val save: (String) -> Unit = {}, private val now: () -> Long = System::currentTimeMillis) {
    private var until = load().toLongOrNull() ?: 0
    private var silent = 0
    private var late = 0
    private var heardAt = 0L

    /** Сколько ждать, мс; 0: можно спрашивать. */
    @Synchronized
    fun waitMs(): Long {
        val t = now()
        if (until - t > MAX_MS) until = t + MAX_MS // часы магнитолы ушли назад
        return maxOf(0, until - t)
    }

    fun open() = waitMs() == 0L

    /** Облако недавно отвечало без сбоев: можно начинать ответ, пока едет недостающий кусок. */
    @Synchronized
    fun healthy() = silent == 0 && open() && now() - heardAt in 0..FRESH_MS

    /** Отвечает, но дольше, чем готов ждать водитель: запись просится впрок, а говорит сразу офлайн-голос. */
    @Synchronized
    fun sluggish() = late >= 2

    /** Ответ пришёл за [ms]. */
    @Synchronized
    fun ok(ms: Long = 0) {
        silent = 0
        late = if (ms > PATIENCE_MS) late + 1 else 0
        heardAt = now()
    }

    /** Отказ со сроком: норма кончилась или ключ не принят. */
    @Synchronized
    fun refused(seconds: Int) {
        pause(seconds.coerceIn(5, (MAX_MS / 1000).toInt()) * 1000L)
        save(until.toString())
    }

    /** Код ответа облака. false: это не отказ. Неверный ключ водитель может исправить сейчас же, поэтому пауза короткая. */
    fun refused(code: Int, retryS: Int): Boolean {
        if (code != 429 && code != 401 && code != 403) return false
        refused(if (code != 429) BAD_KEY_S else if (retryS > 0) retryS else REFUSED_S)
        return true
    }

    /** Ответа нет. Первое молчание прощается. */
    @Synchronized
    fun silence() {
        if (++silent >= 2) pause(minOf(SILENCE_MS shl minOf(silent - 2, 4), SILENCE_MAX_MS))
    }

    /** Сеть сменилась: прежнее молчание не в счёт, а срок от облака остаётся. */
    @Synchronized
    fun fresh() {
        if (silent >= 2) until = load().toLongOrNull() ?: 0
        silent = 0
        late = 0
    }

    private fun pause(ms: Long) { until = maxOf(until, now() + ms) }

    companion object {
        /** Сколько ждать живой голос, прежде чем ответит офлайн-голос. */
        const val PATIENCE_MS = 2_500L
        private const val BAD_KEY_S = 120
        private const val REFUSED_S = 3_600
        private const val MAX_MS = 25 * 3600_000L
        private const val FRESH_MS = 10 * 60_000L
        private const val SILENCE_MS = 60_000L
        private const val SILENCE_MAX_MS = 900_000L
    }
}
