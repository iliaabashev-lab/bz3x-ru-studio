package ru.bz3x.assistant.voice

/**
 * Маленькая модель услышала имя. [at]: где оно началось в записи, [rest]: что сказано следом. [sure]: услышано само имя, а
 * не похожее слово. [call]: перед ним было «эй» или «привет». [whole]: сомнительное место дослушано до конца фразы.
 */
class Found(val at: Long, val rest: String, val sure: Boolean = true, val call: Boolean = false, val whole: Boolean = false)

/**
 * Обращение «Той». Слово короткое, и в шуме маленькая модель слышит «то», «ой», «стой». Поэтому она только находит место, а
 * решает точная модель: она слушает его ещё раз. «Постой», «пустой», «тойота», «той же», «по той дороге» не будят.
 */
object WakeWord {
    class Word(val text: String, val start: Float, val end: Float)
    class Hit(val start: Float, val rest: String, val sure: Boolean = true, val call: Boolean = false) {
        /** Насколько место похоже на обращение: само имя важнее, чем продолжение фразы. */
        val rank get() = (if (sure) 2 else 0) + if (rest.isBlank()) 0 else 1

        /** То же место стоит проверить ещё раз: слово дозвучало до имени или после него пошла речь. */
        fun better(old: Hit) = start > old.start + 0.01f || rank > old.rank
    }

    /** LATER: похоже на имя, решать рано. Нужна вся фраза: команда следом подтвердит обращение. */
    enum class Verdict { YES, NO, LATER }

    private val NAMES = setOf("той", "тои", "тоя", "тоy", "ттой", "тй", "тойк", "той-ка")
    private val NEAR = setOf("то", "тай", "толь")
    private val CALLS = setOf("эй", "хей", "привет", "слушай", "окей", "ок", "алло")

    /** Так в шуме звучит имя, а сами эти слова в начале фразы почти не говорят. */
    private val ALIKE = setOf("дой", "джой", "пой", "сой", "зой", "поой", "сй", "цой", "трой", "тетой", "тжой", "туи", "туй", "хой", "оой", "й")

    /** Обычные слова, которыми модели подменяют имя. Одни ничего не значат, с командой следом годятся. */
    private val MAYBE = setOf("ой", "стой", "стоит", "этой", "сто", "бой", "вой", "строй")
    private val WEAK = setOf("твой", "ты", "дай", "тот", "кто", "топ", "топь", "торт", "тори", "ту")

    /** Слитное «эй, Той»: «этой», «итой», «ильтой». */
    private val FUSED = Regex("^[эеихпйльтьдш]{1,4}-?той$")
    private val JOINTS = setOf("и", "я", "вы", "их", "ей", "э", "ий", "й", "п", "пй", "пень")

    // «Той» как указательное местоимение: дальше идёт существительное или союз, а не команда.
    private val PRONOUN = Regex(
        "^(же|самой|стороне|стороны|сторону|стороной|которая|которой|которую|где|что|ноч[а-я]{1,3}|зим[а-я]{1,3}|летом|весной|осенью|" +
            "дорог[аеиуой]+|улиц[аеыуй]+|машин[аеыуой]+|недел[еиюя]+|стран[аеыуой]+|поездк[аеиуой]+|истори[еию]+|порой?|порой|поре)$",
    )

    /** «То есть», «то ли», «то, что»: союз, а не имя. */
    private val UNION = Regex("^(есть|есь|ес|ли|что|чего|же|самое|и|в|на|не|он|она|мы|я|это|холодно|жарко)$")

    /** С этих двух слов «Той, закрой» превращается в «то есть закрой», «то и закрой». */
    private val LINK = setOf("есть", "и", "в")
    private val CAR = Regex(
        "^(включи|выключи|открой|закрой|найди|позвони|поставь|следующ[а-я]+|предыдущ[а-я]+|погромче|громче|потише|тише|потеплее|" +
            "теплее|похолоднее|холоднее|попрохладнее|обдув|подогрев|климат|кондиционер)$",
    )

    /** Начало просьбы, которую говорят только машине: второе слово отличает её от разговора. */
    private val PLEA = Regex("^(с?дела[а-я]+ и? ?(по)?(теп|хол|гром|тиш|прохл|ярч)[а-я]+|поехали домой|какая погода|сколько осталось заряд[а-я]*|сколько заряд[а-я]*)( .*)?$")
    private val PLEA_FIRST = Regex("^(с?дела[а-я]+|поехали|какая|сколько)$")

    private val ORDER = Regex(
        "^(включи|выключи|открой|закрой|приоткрой|прикрой|подними|опусти|найди|поищи|позвони|набери|сделай|поставь|установи|увеличь|" +
            "уменьши|прибавь|убавь|добавь|переключи|проложи|построй|покажи|расскажи|скажи|подскажи|напомни|запомни|запусти|останови|" +
            "отмени|убери|вруби|выруби|прогрей|нагрей|охлади|напиши|прочитай|прочти|переведи|посчитай|повтори|смени|поменяй|" +
            "следующ[а-я]+|предыдущ[а-я]+|погромче|громче|потише|тише|потеплее|теплее|похолоднее|холоднее|попрохладнее|" +
            "обдув|подогрев|обогрев|климат|кондиционер|навигатор|маршрут|музыку|радио)(те)?(-ка)?$",
    )

    /** Вопрос или просьба: годится, только когда маленькая модель услышала само имя. */
    private val ASK = Regex("^(как[а-я]{0,3}|сколько|где|когда|почему|зачем|поехали|едем|домой|можешь|можно|помоги|пожалуйста|спасибо|пауза|стоп|дальше)$")

    private fun clean(w: String) = w.lowercase().replace('ё', 'е').replace('t', 'т').replace('o', 'о').trim { !it.isLetterOrDigit() }
    private fun split(t: String) = t.trim().split(Regex("\\s+")).map(::clean).filter { it.isNotEmpty() }

    /**
     * Ищет имя или похожее слово в начале фразы и после паузы. [now]: сколько звука уже разобрано, с. [past]: место, до
     * которого всё уже проверено. null: имени нет или рано решать.
     */
    fun find(words: List<Word>, now: Float, past: Hit? = null): Hit? {
        for (i in words.indices) {
            val w = clean(words[i].text)
            val name = w in NAMES
            val fused = FUSED.matches(w)
            if (!name && !fused && w !in NEAR && w !in ALIKE && w !in MAYBE && w !in WEAK) continue
            val prev = if (i > 0) clean(words[i - 1].text) else ""
            val call = prev in CALLS
            val joint = name && prev in JOINTS
            val from = if (call || joint) i - 1 else i
            if (past != null && words[from].start < past.start - 0.01f) continue
            if (from > 0 && words[from].start - words[from - 1].end < GAP) continue
            val next = words.getOrNull(i + 1)
            if (next == null && now - words[i].end < SETTLE) return null
            if (next != null && PRONOUN.matches(clean(next.text))) continue
            if (next != null && w == "то" && UNION.matches(clean(next.text))) {
                if (clean(next.text) !in LINK) continue
                val order = words.getOrNull(i + 2) ?: return null
                if (now - order.end < SETTLE && i + 2 == words.lastIndex) return null // слово ещё звучит
                if (!CAR.matches(clean(order.text)) && !PLEA_FIRST.matches(clean(order.text))) continue
            }
            // Точной модели нужен отрезок не короче секунды: на коротком она ошибается чаще.
            if (now - words[from].start < CLIP) return null
            val hit = Hit(words[from].start, words.drop(i + 1).joinToString(" ") { it.text }, name && !joint, call)
            if (past == null || hit.better(past)) return hit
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

    /** После срабатывания имя в записи точно есть, но точная модель могла услышать «то» или «стой»: убирается и оно. */
    fun stripHeard(text: String): String {
        after(text)?.let { return it }
        val words = text.trim().split(Regex("\\s+"))
        val i = if (clean(words[0]) in CALLS) 1 else 0
        val w = clean(words.getOrNull(i) ?: return text.trim())
        val two = words.getOrNull(i + 1)?.let(::clean)
        if (two != null && (w in JOINTS && two in NAMES || w == "то" && two in LINK)) return words.drop(i + 2).joinToString(" ")
        val name = w in NEAR || w in ALIKE || w in MAYBE || w in WEAK || w == "так" || FUSED.matches(w)
        return if (name) words.drop(i + 1).joinToString(" ") else text.trim()
    }

    /**
     * Вторая проверка. [listen] даёт услышанное точной моделью, если начать за столько секунд до имени; null: она занята или
     * не готова. Начал два: на одном отрезке имя теряется, на другом слышно.
     */
    fun check(f: Found, listen: (Float) -> String?): Verdict {
        val heard = listen(LEADS[0]) ?: return if (f.sure) Verdict.YES else Verdict.NO
        val first = judge(f, heard)
        if (first == Verdict.YES || first == Verdict.NO && !f.sure) return first
        val second = judge(f, listen(LEADS[1]) ?: return first)
        return if (second == Verdict.NO) first else second
    }

    /** [heard]: то же место записи, услышанное точной моделью. */
    fun judge(f: Found, heard: String): Verdict {
        val w = split(heard)
        val said = w.isNotEmpty() && w[0] in CALLS
        val i = if (said) 1 else 0
        val name = w.getOrNull(i)
        val next = w.getOrNull(i + 1)
        if (name != null && next != null && PRONOUN.matches(next)) return Verdict.NO
        if (name != null && name in NAMES && (f.sure || next == null)) return Verdict.YES
        if (f.whole) return if (name != null && ordered(f, w, i)) Verdict.YES else Verdict.NO
        // «Стой! Там машина»: имя услышала только точная модель, решает то, что сказано следом.
        if (name != null && name in NAMES) return if (ORDER.matches(next!!)) Verdict.YES else Verdict.LATER
        val alone = f.rest.isBlank()
        if (name == null) return if (f.sure && !alone) Verdict.LATER else Verdict.NO
        val joint = name in JOINTS && next != null && next in NAMES
        if (joint && w.getOrNull(i + 2)?.let(PRONOUN::matches) == true) return Verdict.NO
        val alike = name in ALIKE || name == "тай" || name == "толь" || FUSED.matches(name) || joint
        if (name == "то" && next != null && next in LINK) return if (f.sure || !alone) Verdict.LATER else Verdict.NO
        if (alike || name == "то" && !(next != null && UNION.matches(next))) {
            if (f.sure || alone && alike) return Verdict.YES
            return if (alone) Verdict.NO else Verdict.LATER
        }
        // «Привет, Той» слитно слышится как «приветствуй».
        if (f.sure && f.call && (said && name in MAYBE || name.startsWith("приветств") || name.startsWith("приветв"))) return Verdict.YES
        if (alone) return Verdict.NO
        return if (f.sure || said || name in MAYBE) Verdict.LATER else Verdict.NO
    }

    /** Фраза целиком: за похожим на имя словом стоит команда. Слово [i] это имя, возможно неузнанное. */
    private fun ordered(f: Found, w: List<String>, i: Int): Boolean {
        val name = w[i]
        if (f.sure && ORDER.matches(name)) return true
        val joint = name in JOINTS && w.getOrNull(i + 1)?.let { it in NAMES } == true
        val link = name == "то" && w.getOrNull(i + 1)?.let { it in LINK } == true
        val next = w.getOrNull(if (joint || link) i + 2 else i + 1) ?: return false
        val heard = name in NAMES || joint
        if (!f.sure && !heard && name !in NEAR && name !in ALIKE && name !in MAYBE && !FUSED.matches(name) && !(i > 0 && name in WEAK)) return false
        if (name.length > 6) return false
        if ((if (link) CAR else ORDER).matches(next) || !link && (f.sure || heard) && ASK.matches(next)) return true
        return name !in MAYBE && PLEA.matches(w.drop(if (joint || link) i + 2 else i + 1).joinToString(" "))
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

    /** За сколько до имени начинать отрезок для точной модели, с. */
    val LEADS = floatArrayOf(0.25f, 0.5f)
    private const val GAP = 0.45f
    private const val SETTLE = 0.45f
    private const val CLIP = 0.95f
    private const val TOKEN = 0.08f
}
