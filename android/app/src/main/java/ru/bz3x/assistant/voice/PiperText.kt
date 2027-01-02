package ru.bz3x.assistant.voice

/**
 * Текст для офлайн-голоса. Piper произносит ровно то, что посчитал по буквам словарь eSpeak, поэтому слова, которые пишутся
 * не так, как звучат, даются ему по звучанию, а латиница русскими буквами: иначе посреди фразы включается английский акцент.
 * Ударения этих слов лежат в android/tools/stress.txt и при сборке вписываются в словарь голоса.
 */
object PiperText {
    private val SOUND = listOf(
        "конечно" to "конешно", "сегодня" to "севодня", "сегодняшн" to "севодняшн", "чтобы" to "штобы", "пожалуйста" to "пожалуста", "помощник" to "помошник", "скучно" to "скушно",
        "солнц" to "сонц", "счёт" to "щёт", "счита" to "щита", "счасть" to "щасть", "счастлив" to "щаслив", "праздн" to "празн", "поздн" to "позн", "звёздн" to "звёзн", "чувств" to "чуств",
        "мужчин" to "мущин", "модел" to "модэл", "сервис" to "сэрвис", "сервер" to "сэрвер", "отел" to "отэл", "тоннел" to "тоннэл", "компьютер" to "компьютэр", "менеджер" to "мэнэджер", "тест" to "тэст",
    ).map { (a, b) -> Regex("(?<![А-Яа-яЁё])$a", RegexOption.IGNORE_CASE) to b }

    fun of(text: String): String {
        var t = text
        for ((re, to) in SOUND) t = re.replace(t) { m -> if (m.value[0].isUpperCase()) RuText.upper(to) else to }
        return RuText.closed(LATIN.replace(t) { cyrillic(it.value) })
    }

    private val LATIN = Regex("[A-Za-z][A-Za-z']*")
    private val PAIRS = listOf(
        "tion" to "шен", "sion" to "жен", "ight" to "айт", "ough" to "оу", "sch" to "ш", "tch" to "ч", "sh" to "ш", "ch" to "ч", "ph" to "ф", "th" to "т", "ck" to "к", "qu" to "кв", "ee" to "и", "ea" to "и",
        "oo" to "у", "ou" to "ау", "ow" to "оу", "ay" to "эй", "ai" to "эй", "ey" to "и", "oy" to "ой", "ew" to "ью", "zh" to "ж", "kh" to "х", "ya" to "я", "yu" to "ю", "yo" to "ё", "wh" to "у", "wr" to "р", "kn" to "н",
        "ce" to "се", "ci" to "си", "cy" to "си", "a" to "а", "b" to "б", "c" to "к", "d" to "д", "e" to "е", "f" to "ф", "g" to "г", "h" to "х", "i" to "и", "j" to "дж", "k" to "к", "l" to "л", "m" to "м", "n" to "н",
        "o" to "о", "p" to "п", "q" to "к", "r" to "р", "s" to "с", "t" to "т", "u" to "у", "v" to "в", "w" to "в", "x" to "кс", "y" to "и", "z" to "з",
    )

    private fun cyrillic(word: String): String {
        val w = word.lowercase().replace("'", "")
        if (w.length == 1) return TtsTextNormalizer.letter(word[0].uppercaseChar())
        // Немая «e» в конце английского слова: «Drive», «Live».
        val body = if (w.length > 3 && w.endsWith("e") && w[w.length - 2] !in "aeiouy") w.dropLast(1) else w
        val out = StringBuilder()
        var i = 0
        while (i < body.length) {
            val (k, v) = PAIRS.firstOrNull { body.startsWith(it.first, i) } ?: (body.substring(i, i + 1) to "")
            out.append(if (i == 0 && v == "е") "э" else v)
            i += if (k.length == 1 && i + 1 < body.length && body[i + 1] == body[i]) 2 else k.length
        }
        return if (word[0].isUpperCase()) RuText.upper(out.toString()) else out.toString()
    }
}
