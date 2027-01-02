package ru.bz3x.assistant.screen

import ru.bz3x.assistant.Zh

/**
 * Русский текст для любой китайской надписи: на экране не должно оставаться ни одного иероглифа.
 *
 * По порядку: словарь, перевод из облака, то же по предложениям. Чего нет нигде, ставится в очередь к облаку, а до ответа
 * собирается из известных слов. Имена, названия песен и адреса в облако не уходят и пишутся русскими буквами по звучанию.
 * [pinyin]: чтение иероглифов латиницей, в машине его даёт сам Android. Чистый Kotlin: проверяется обычным тестом (WordsTest).
 */
class Words(private val zh: Zh, private val learned: Learned, private val pinyin: (String) -> String) {
    /** [known]: перевод готовый, а не собранный на месте. */
    class Said(val text: String, val known: Boolean)

    private var at = -1
    private val made = object : LinkedHashMap<String, Said>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Said>) = size > 1000
    }

    fun ru(pkg: String, text: String): Said {
        (zh.tr(text) ?: learned.tr(text))?.let { return Said(it, true) }
        if (text.length > LONG) return Said(NOTE, false)
        if (at != learned.size) { at = learned.size; made.clear() }
        val names = !Learned.open(pkg)
        return made.getOrPut("$names|$text") { build(pkg, text, names) }
    }

    private fun build(pkg: String, text: String, names: Boolean): Said {
        var known = true
        val out = StringBuilder()
        for (part in pieces(text)) {
            val t = part.trim()
            if (out.isNotEmpty() && t.isNotEmpty() && out.last() != '\n') out.append(' ')
            out.append(if (!Zh.has(t)) t else zh.tr(t) ?: learned.tr(t) ?: run { known = false; learned.want(pkg, t); rough(t, names) })
            if (part.endsWith('\n')) out.append('\n')
        }
        return Said(out.toString().trim(), known)
    }

    /** Предложения, а слишком длинные для облака ещё и по запятым. */
    private fun pieces(text: String) = text.split(SENTENCE).flatMap { s -> if (s.count { Zh.cjk(it) } > Learned.LONGEST) s.split(CLAUSE) else listOf(s) }.filter { it.isNotEmpty() }

    /** Черновой перевод: известные слова по порядку, остальное по звучанию. Цифры, латиница и знаки остаются. */
    private fun rough(text: String, names: Boolean): String {
        var s = RUN.replace(text) { m ->
            val words = if (names) emptyList() else zh.words(m.value)
            val got = words.sumOf { (z, r) -> if (r != null) z.length else 0 }
            val said = if (got >= m.value.length * 0.6f) words.joinToString(" ") { (z, r) -> r?.let(::low) ?: sound(z) } else sound(m.value)
            " $said "
        }
        s = s.replace(WIDE) { MARKS[it.value[0]] ?: " " }.replace(Regex("\\s+"), " ").replace(Regex(" ([,.:;!?)»\\]])"), "$1").replace(Regex("([(«\\[]) "), "$1").trim()
        return s.replace(Regex("^\\P{L}*\\p{L}|«\\p{L}")) { it.value.uppercase() }.ifEmpty { "…" }
    }

    /** «Сиденья» в середине строки пишется с маленькой буквы, «Bluetooth» и «ESP» как есть. */
    private fun low(r: String) = if (r.length > 1 && r[0] in 'А'..'Я' && r[1] in 'а'..'ё') r[0].lowercaseChar() + r.substring(1) else r

    private fun sound(run: String): String {
        val list = pinyin(run).trim().split(Regex("[\\s']+")).filter { it.isNotEmpty() }.map(Pinyin::ru).filter { it.isNotEmpty() }
        return if (list.size <= 4) list.joinToString("") else list.joinToString(" ")
    }

    companion object {
        /** Соглашения и политики: по словам их не собрать. */
        private const val LONG = 600
        const val NOTE = "Длинный текст на китайском (соглашение или справка). Перевода для него нет."
        private val SENTENCE = Regex("(?<=[。！？；\\n])")
        private val CLAUSE = Regex("(?<=[，、])")
        private val RUN = Regex("(?:[\\u3400-\\u9fff\\uf900-\\ufaff]|[\\ud840-\\ud887][\\udc00-\\udfff])+")
        private val WIDE = Regex("[（）：，！？；。～“”【】、《》「」　]")
        private val MARKS = mapOf('（' to " (", '）' to ") ", '：' to ": ", '，' to ", ", '！' to "! ", '？' to "? ", '；' to "; ", '。' to ". ", '、' to ", ",
            '～' to "~", '“' to " «", '”' to "» ", '《' to " «", '》' to "» ", '「' to " «", '」' to "» ", '【' to " [", '】' to "] ")
    }
}

/** Слог пиньиня русскими буквами по системе Палладия: «zhōng» «чжун», «xué» «сюэ». */
object Pinyin {
    private const val PLAIN = "aaaaooooeeeeiiiiuuuuvvvvv"
    private const val TONED = "āáǎàōóǒòēéěèīíǐìūúǔùǖǘǚǜü"
    private val FIRST = listOf(
        "zh" to "чж", "ch" to "ч", "sh" to "ш", "b" to "б", "p" to "п", "m" to "м", "f" to "ф", "d" to "д", "t" to "т", "n" to "н", "l" to "л", "g" to "г",
        "k" to "к", "h" to "х", "j" to "цз", "q" to "ц", "x" to "с", "r" to "ж", "z" to "цз", "c" to "ц", "s" to "с",
    )
    private val LAST = mapOf(
        "a" to "а", "o" to "о", "e" to "э", "ai" to "ай", "ei" to "эй", "ao" to "ао", "ou" to "оу", "an" to "ань", "ang" to "ан", "en" to "энь", "eng" to "эн",
        "ong" to "ун", "i" to "и", "ia" to "я", "ie" to "е", "iao" to "яо", "iu" to "ю", "ian" to "янь", "iang" to "ян", "in" to "инь", "ing" to "ин", "iong" to "юн",
        "u" to "у", "ua" to "уа", "uo" to "о", "uai" to "уай", "ui" to "уй", "uan" to "уань", "uang" to "уан", "un" to "унь", "v" to "юй", "ve" to "юэ", "van" to "юань",
        "vn" to "юнь", "er" to "эр",
    )
    private val WHOLE = mapOf(
        "zhi" to "чжи", "chi" to "чи", "shi" to "ши", "ri" to "жи", "zi" to "цзы", "ci" to "цы", "si" to "сы", "hui" to "хуэй", "er" to "эр", "r" to "р",
        "ya" to "я", "yan" to "янь", "yang" to "ян", "yao" to "яо", "ye" to "е", "yi" to "и", "yin" to "инь", "ying" to "ин", "yo" to "йо", "yong" to "юн", "you" to "ю",
        "yu" to "юй", "yuan" to "юань", "yue" to "юэ", "yun" to "юнь", "wa" to "ва", "wai" to "вай", "wan" to "вань", "wang" to "ван", "wei" to "вэй", "wen" to "вэнь",
        "weng" to "вэн", "wo" to "во", "wu" to "у",
    )

    fun ru(syllable: String): String {
        val s = syllable.lowercase().map { c -> TONED.indexOf(c).let { if (it < 0) c else PLAIN[it] } }.filter { it in 'a'..'z' }.joinToString("")
        if (s.isEmpty()) return ""
        (WHOLE[s] ?: LAST[s])?.let { return it }
        val (a, b) = FIRST.firstOrNull { s.startsWith(it.first) } ?: return s
        var end = s.substring(a.length)
        if (a in "jqx" && end.startsWith("u")) end = "v" + end.substring(1)
        return LAST[end]?.let { b + it } ?: s
    }
}
