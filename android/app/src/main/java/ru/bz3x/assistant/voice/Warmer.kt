package ru.bz3x.assistant.voice

/**
 * Готовит записи голоса в тишине. Норма Google считает запросы, а не слова, поэтому за один раз просится пачка фраз с
 * длинными паузами: десять запросов в сутки дают больше сотни фраз вместо десяти. Вышло ровно разрезать: следующая пачка
 * больше, не вышло: вдвое меньше.
 * Первыми идут фразы, которые водитель уже слышал офлайн-голосом, дальше каталог по порядку важности.
 */
class Warmer(
    private val catalog: () -> List<String>,
    private val has: (String) -> Boolean,
    private val fetch: (List<String>) -> Batch,
    /** Проверить на слух и положить на вечную полку. false: запись не годится. */
    private val accept: (String, Wav.Sound, String) -> Boolean,
    private val gate: VoiceGate,
    /** Идёт разговор или нет сети: живое важнее. */
    private val busy: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** [sound]: вся пачка одной записью; [code]: ответ облака, 0: нет связи; [retryS]: когда можно снова. */
    class Batch(val sound: Wav.Sound?, val voice: String = "", val code: Int = 200, val retryS: Int = 0)

    private val wishes = LinkedHashSet<String>()
    private val spoiled = HashMap<String, Int>()
    private val done = HashSet<String>()
    private var size = START
    private var netWait = NET_MS
    private var askedAt = 0L

    @Synchronized
    fun wish(text: String) { if (text.length <= MAX_TEXT && !has(text)) wishes += text }

    @Synchronized
    private fun next(): List<String> {
        wishes.removeAll { has(it) }
        val out = ArrayList<String>()
        var chars = 0
        for (t in wishes.asSequence() + catalog().asSequence()) {
            if (out.size >= size) break
            if (t in done || t in out || (spoiled[t] ?: 0) >= SPOILED) continue
            if (has(t)) { done += t; continue }
            if (out.isNotEmpty() && chars + t.length > MAX_BATCH) break
            out += t
            chars += t.length
        }
        return out
    }

    /** Один шаг. Возвращает, через сколько мс следующий; [DONE]: всё записано. */
    fun step(): Long {
        if (busy()) return BUSY_MS
        (STEP_MS - (now() - askedAt)).let { if (it in 1..STEP_MS) return it }
        gate.waitMs().let { if (it > 0) return minOf(it + 5_000, CHECK_MS) }
        val texts = next()
        if (texts.isEmpty()) return DONE
        askedAt = now()
        val r = fetch(texts)
        if (r.sound == null) {
            if (gate.refused(r.code, r.retryS)) return minOf(gate.waitMs() + 5_000, CHECK_MS)
            // Сервер жив, а фразы не взял: возможно, дело в одной из них.
            if (r.code in 400..499) spoil(texts)
            return netWait.also { netWait = minOf(netWait * 2, NET_MAX_MS) }
        }
        gate.ok()
        netWait = NET_MS
        val parts = if (texts.size == 1) listOfNotNull(Cut.clean(r.sound)?.takeIf { Cut.plausible(texts[0], it) }) else Cut.split(r.sound, texts).orEmpty()
        if (parts.size != texts.size) { spoil(texts); return STEP_MS }
        var good = 0
        for (i in texts.indices) if (accept(texts[i], parts[i], r.voice)) good++ else note(texts[i])
        size = if (good == texts.size) minOf(MAX, size + 2) else if (good * 2 < texts.size) maxOf(1, size / 2) else size
        return STEP_MS
    }

    private fun spoil(texts: List<String>) {
        if (texts.size == 1) note(texts[0])
        size = maxOf(1, texts.size / 2)
    }

    @Synchronized
    private fun note(t: String) { spoiled[t] = (spoiled[t] ?: 0) + 1 }

    companion object {
        const val DONE = -1L
        private const val START = 6
        private const val MAX = 14
        private const val MAX_BATCH = 640
        private const val MAX_TEXT = 160
        private const val SPOILED = 2
        /** Бесплатно три запроса голоса в минуту на модель. */
        const val STEP_MS = 22_000L
        private const val BUSY_MS = 20_000L
        private const val CHECK_MS = 1_800_000L
        private const val NET_MS = 120_000L
        private const val NET_MAX_MS = 3_600_000L
    }
}
