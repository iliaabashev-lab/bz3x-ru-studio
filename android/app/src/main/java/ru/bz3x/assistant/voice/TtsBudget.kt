package ru.bz3x.assistant.voice

/**
 * Сколько записей голоса можно скачать про запас. Бесплатная норма облака нужна живым ответам, поэтому фон
 * берёт не больше [perDay] в сутки, а после отказа «норма кончилась» молчит [REST_MS]. Счёт переживает
 * перезапуск: [load] и [save] держат одну строку в настройках.
 */
class TtsBudget(private val perDay: Int, private val load: () -> String, private val save: (String) -> Unit, private val now: () -> Long = System::currentTimeMillis) {
    private var day = 0L
    private var used = 0
    private var until = 0L

    init {
        val p = load().split('|')
        if (p.size == 3) {
            day = p[0].toLongOrNull() ?: 0
            used = p[1].toIntOrNull() ?: 0
            until = p[2].toLongOrNull() ?: 0
        }
    }

    @Synchronized
    fun left(): Int {
        val t = now()
        val today = t / DAY_MS
        if (today != day) { day = today; used = 0 }
        // Часы магнитолы могли уйти назад: запрет не дольше самого отдыха.
        if (until - t > REST_MS) until = t + REST_MS
        return if (t < until) 0 else maxOf(0, perDay - used)
    }

    @Synchronized
    fun spend() {
        left()
        used++
        save("$day|$used|$until")
    }

    /** Облако ответило «норма кончилась» или «ключ не принят»: фон останавливается сразу. */
    @Synchronized
    fun rest() {
        until = now() + REST_MS
        save("$day|$used|$until")
    }

    companion object {
        const val REST_MS = 6 * 3600_000L
        private const val DAY_MS = 86_400_000L
    }
}
