package ru.bz3x.assistant.voice

/**
 * О чём только что говорили: для «а завтра?» и «а с каким счётом?». Помнит [KEEP] последних обмена с облаком не
 * старше [FRESH_MS] и последнюю команду машине, если она свежее. Команда вроде «громче» разговор не вытесняет.
 */
class DialogMemory(private val now: () -> Long = System::currentTimeMillis) {
    class Line(val role: String, val text: String)
    private class Turn(val at: Long, val asked: String, val said: String, val cloud: Boolean)

    private val turns = ArrayDeque<Turn>()

    @Synchronized
    fun keep(asked: String, said: String, cloud: Boolean) {
        if (asked.isBlank() || said.isBlank()) return
        turns.addLast(Turn(now(), asked.take(MAX_TEXT), said.take(MAX_TEXT), cloud))
        while (turns.size > 8) turns.removeFirst()
    }

    /** Реплики по порядку: водитель, Той, водитель, Той. */
    @Synchronized
    fun recent(): List<Line> {
        val t = now()
        val fresh = turns.filter { t - it.at in 0 until FRESH_MS }
        val talk = fresh.filter { it.cloud }.takeLast(KEEP)
        val command = fresh.lastOrNull()?.takeIf { !it.cloud }
        return (talk + listOfNotNull(command)).takeLast(KEEP + 1).flatMap { listOf(Line("user", it.asked), Line("model", it.said)) }
    }

    @Synchronized
    fun clear() = turns.clear()

    companion object {
        const val KEEP = 2
        const val FRESH_MS = 45_000L
        private const val MAX_TEXT = 300
    }
}
