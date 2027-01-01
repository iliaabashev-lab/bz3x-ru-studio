package ru.bz3x.assistant.voice

/** Русский текст: числа словами и цифрами, склонения, подготовка ответа к озвучке. Без Android. */
object RuText {
    private val ONES = mapOf(
        "ноль" to 0, "один" to 1, "одну" to 1, "одна" to 1, "одно" to 1, "два" to 2, "две" to 2, "три" to 3, "четыре" to 4,
        "пять" to 5, "шесть" to 6, "семь" to 7, "восемь" to 8, "девять" to 9,
    )
    private val TEENS = mapOf(
        "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12, "тринадцать" to 13, "четырнадцать" to 14, "пятнадцать" to 15,
        "шестнадцать" to 16, "семнадцать" to 17, "восемнадцать" to 18, "девятнадцать" to 19,
    )
    private val TENS = mapOf(
        "двадцать" to 20, "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50, "шестьдесят" to 60, "семьдесят" to 70,
        "восемьдесят" to 80, "девяносто" to 90, "сто" to 100,
    )
    // Порядковые и косвенные формы: «на двадцати двух», «второе положение», «на тройку».
    private val FORMS = mapOf(
        "одного" to 1, "одной" to 1, "двух" to 2, "двум" to 2, "трех" to 3, "трем" to 3, "четырех" to 4, "пяти" to 5, "шести" to 6,
        "семи" to 7, "восьми" to 8, "девяти" to 9, "десяти" to 10, "пятнадцати" to 15, "шестнадцати" to 16, "семнадцати" to 17,
        "восемнадцати" to 18, "девятнадцати" to 19, "двадцати" to 20, "тридцати" to 30, "сорока" to 40, "пятидесяти" to 50,
        "единицу" to 1, "двойку" to 2, "тройку" to 3, "четверку" to 4, "пятерку" to 5, "шестерку" to 6, "семерку" to 7,
    )
    private val ORDINALS = listOf(1 to "перв", 2 to "втор", 3 to "трет")

    /** Строчные буквы, «ё» как «е», без знаков, числа цифрами: «Двадцать два с половиной» → «22.5». */
    fun norm(text: String): String {
        val cleaned = text.lowercase().replace('ё', 'е')
            .replace(Regex("(\\d)[.,](\\d)"), "$1·$2")
            .replace("wi-fi", "wifi").replace("вай-фай", "вайфай").replace(Regex("чуть-чуть"), "чуть чуть")
            .replace("%", " процентов ").replace("°", " градусов ")
            .replace(Regex("[^a-zа-я0-9·]+"), " ").trim()
        if (cleaned.isEmpty()) return ""
        val words = cleaned.split(' ')
        val out = ArrayList<String>()
        var i = 0
        while (i < words.size) {
            val w = words[i]
            val tens = TENS[w] ?: FORMS[w]?.takeIf { it >= 20 }
            var n: Double? = null
            if (tens != null) {
                n = tens.toDouble()
                val next = words.getOrNull(i + 1)
                val one = next?.let { ONES[it] ?: FORMS[it] }?.takeIf { it in 1..9 }
                // «сорок пять»: пара; «двадцать один» так же. «сто двадцать» роутеру не нужно.
                if (one != null && tens < 100) { n += one; i++ }
            } else if (w in TEENS || w in ONES || w in FORMS) {
                n = (TEENS[w] ?: ONES[w] ?: FORMS.getValue(w)).toDouble()
            } else if (w == "полтора") {
                n = 1.5
            } else if (Regex("\\d+(·\\d+)?").matches(w)) {
                n = w.replace('·', '.').toDouble()
            }
            if (n == null) {
                out += w.replace('·', ' ')
            } else {
                if (words.getOrNull(i + 1) == "с" && words.getOrNull(i + 2) == "половиной") { n += 0.5; i += 2 }
                out += if (n == Math.rint(n)) n.toLong().toString() else n.toString()
            }
            i++
        }
        return out.joinToString(" ")
    }

    /** Первое число нормализованной фразы. */
    fun number(norm: String): Double? = Regex("(?:^| )(\\d+(?:\\.\\d+)?)(?= |$)").find(norm)?.groupValues?.get(1)?.toDoubleOrNull()

    /** «первое положение», «вторую»: 1..3. */
    fun ordinal(norm: String): Int? = norm.split(' ').firstNotNullOfOrNull { w -> ORDINALS.firstOrNull { w.startsWith(it.second) }?.first }

    fun plural(n: Long, one: String, few: String, many: String): String {
        val a = Math.abs(n) % 100
        val b = a % 10
        return when {
            a in 11..14 -> many
            b == 1L -> one
            b in 2..4 -> few
            else -> many
        }
    }

    fun deg(n: Int) = "$n " + plural(n.toLong(), "градус", "градуса", "градусов")
    fun km(n: Int) = "$n " + plural(n.toLong(), "километр", "километра", "километров")
    fun percent(n: Int) = "$n " + plural(n.toLong(), "процент", "процента", "процентов")

    /** «22», «22 и 5», «2 и 4»: синтезатор читает десятичную запятую неровно. */
    fun tenth(v: Double): String {
        val t = Math.round(v * 10)
        return if (t % 10 == 0L) (t / 10).toString() else "${t / 10} и ${Math.abs(t % 10)}"
    }

    private val MD = Regex("[*_#`>|]")

    /** Текст к озвучке: без ссылок и разметки, знаки словами. */
    fun forSpeech(src: String): String {
        var t = src.replace(Regex("https?://\\S+"), "").replace(MD, " ")
        t = t.replace(Regex("(^|[\\s(])[-−](\\d)"), "$1минус $2")
        t = units(t, "\\s*°\\s*[CС]?(?![а-яёa-z])", "градус", "градуса", "градусов")
        t = units(t, "\\s*%", "процент", "процента", "процентов")
        t = units(t, "\\s*км/ч", "километр в час", "километра в час", "километров в час")
        t = units(t, "\\s*м/с", "метр в секунду", "метра в секунду", "метров в секунду")
        t = units(t, "\\s*км(?![а-яё])", "километр", "километра", "километров")
        t = units(t, "\\s*₽", "рубль", "рубля", "рублей")
        t = Regex("\\$\\s*(\\d+)").replace(t) { m -> m.groupValues[1] + " " + plural(m.groupValues[1].toLong(), "доллар", "доллара", "долларов") }
        t = t.replace(Regex("\\s+[—–-]\\s+"), ", ").replace(Regex("\\s+([,.!?])"), "$1")
        return t.replace(Regex("\\s+"), " ").trim()
    }

    private fun units(t: String, sign: String, one: String, few: String, many: String) =
        Regex("(\\d+(?:[.,]\\d+)?)$sign").replace(t) { m ->
            val n = m.groupValues[1]
            val whole = n.toLongOrNull()
            // Дробь требует родительного: «2,5 градуса».
            n + " " + if (whole == null) few else plural(whole, one, few, many)
        }

    /** Предложения по одному: первое звучит, пока готовится следующее. */
    fun sentences(t: String): List<String> =
        Regex("[^.!?…]+(?:[.!?…](?=\\d)[^.!?…]*)*[.!?…]*").findAll(t).map { it.value.trim() }.filter { it.any { c -> c.isLetterOrDigit() } }.toList()

    /** Ключ записи в кэше голоса: регистр, «ё» и знак в конце на звук не влияют. */
    fun cacheKey(voice: String, text: String): String {
        val n = forSpeech(text).lowercase().replace('ё', 'е').trim().trimEnd('.', '!').trim()
        val h = java.security.MessageDigest.getInstance("SHA-256").digest("$voice|$n".toByteArray(Charsets.UTF_8))
        return h.joinToString("") { "%02x".format(it) }
    }
}
