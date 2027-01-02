package ru.bz3x.assistant.voice

/**
 * Обращение «Той». Границы строгие: слово целиком, в начале фразы или после паузы. «Постой», «пустой»,
 * «крутой», «тойота», «той же», «по той дороге» не будят.
 */
object WakeWord {
    class Word(val text: String, val start: Float, val end: Float)
    class Hit(val start: Float, val rest: String)

    private val NAMES = setOf("той", "тои", "тоя", "toy")
    private val LIKE = setOf("то", "твой", "стой", "так", "той-ка", "ты", "толь", "тай", "тои")
    private val NEAR = setOf("то", "тай", "той-ка", "толь")
    private val CALLS = setOf("эй", "хей", "привет", "слушай", "окей", "ок", "алло")

    // «Той» как указательное местоимение: дальше идёт существительное или союз, а не команда.
    private val PRONOUN = Regex(
        "^(же|самой|стороне|стороны|сторону|стороной|которая|которой|которую|где|что|ночью|ночи|зимой|летом|весной|осенью|" +
            "дорог[аеиуой]+|улиц[аеыуй]+|машин[аеыуой]+|недел[еиюя]+|стран[аеыуой]+|поездк[аеиуой]+|истори[еию]+|порой?|порой|поре)$",
    )

    private fun clean(w: String) = w.lowercase().replace('ё', 'е').trim { !it.isLetterOrDigit() }

    /**
     * Ищет имя среди слов с отметками времени. [now]: сколько звука уже разобрано, с.
     * null: имени нет или рано решать, потому что следующее слово ещё не прозвучало.
     */
    fun find(words: List<Word>, now: Float): Hit? {
        for (i in words.indices) {
            if (clean(words[i].text) !in NAMES) continue
            val from = if (i > 0 && clean(words[i - 1].text) in CALLS) i - 1 else i
            if (from > 0 && words[from].start - words[from - 1].end < GAP) continue
            val next = words.getOrNull(i + 1)
            if (next == null && now - words[i].end < SETTLE) return null
            if (next != null && PRONOUN.matches(clean(next.text))) continue
            return Hit(words[from].start, words.drop(i + 1).joinToString(" ") { it.text })
        }
        return null
    }

    /** Остаток фразы после обращения; null, если фраза начинается не с него. */
    fun after(text: String): String? {
        val words = text.trim().split(Regex("\\s+")).filter { clean(it).isNotEmpty() }
        val i = if (words.isNotEmpty() && clean(words[0]) in CALLS) 1 else 0
        if (words.size <= i || clean(words[i]) !in NAMES) return null
        val next = words.getOrNull(i + 1)
        if (next != null && PRONOUN.matches(clean(next))) return null
        return words.drop(i + 1).joinToString(" ")
    }

    fun strip(text: String) = after(text) ?: text.trim()

    /** После срабатывания имя в записи точно есть, но точная модель могла услышать «то» или «твой»: убирается и оно. */
    fun stripHeard(text: String): String {
        after(text)?.let { return it }
        val words = text.trim().split(Regex("\\s+"))
        val i = if (clean(words[0]) in CALLS) 1 else 0
        return if (words.size > i && clean(words[i]) in LIKE) words.drop(i + 1).joinToString(" ") else text.trim()
    }

    /**
     * Вторая проверка: [heard] это то же место записи, но услышанное точной моделью. Имя должно стоять в начале. Маленькая
     * модель слышит «той» в «тайге» и «так», точная эти слова различает, и ложный вызов гаснет без звука.
     */
    fun sure(heard: String): Boolean {
        if (after(heard) != null) return true
        val words = heard.trim().split(Regex("\\s+")).map(::clean).filter { it.isNotEmpty() }
        val i = if (words.isNotEmpty() && words[0] in CALLS) 1 else 0
        return words.size > i && words[i] in NEAR && !(words.size > i + 1 && PRONOUN.matches(words[i + 1]))
    }

    /** Собирает слова из частей потоковой модели: новое слово начинается с «▁» или пробела. */
    fun words(tokens: Array<String>, stamps: FloatArray): List<Word> {
        val out = ArrayList<Word>()
        val cur = StringBuilder()
        var start = 0f
        var end = 0f
        for (i in tokens.indices) {
            val at = stamps.getOrElse(i) { end }
            if (cur.isNotEmpty() && (tokens[i].startsWith("▁") || tokens[i].startsWith(" "))) {
                out += Word(cur.toString(), start, end)
                cur.clear()
            }
            if (cur.isEmpty()) start = at
            cur.append(tokens[i].trimStart('▁', ' '))
            end = at + TOKEN
        }
        if (cur.isNotEmpty()) out += Word(cur.toString(), start, end)
        return out
    }

    private const val GAP = 0.45f
    private const val SETTLE = 0.45f
    private const val TOKEN = 0.08f
}
