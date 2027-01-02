package ru.bz3x.assistant.screen

import ru.bz3x.assistant.Zh

/**
 * Надписи, которых нет в словаре приложения: переводит облако, ответ хранится на диске всегда. Спрашивается редко и
 * понемногу, только по Wi-Fi и не во время разговора. Числа заменяются метками: «剩余80公里» и «剩余35公里» это один
 * перевод. Чистый Kotlin без Android: проверяется обычным тестом (LearnedTest).
 */
class Learned(private val now: () -> Long) {
    private val known = LinkedHashMap<String, String>()
    private val refused = HashMap<String, Long>()
    private val queue = LinkedHashSet<String>()
    private var nextAt = 0L
    private var day = 0L
    private var asked = 0
    private var fails = 0
    var dirty = false
        private set
    val size @Synchronized get() = known.size
    val waiting @Synchronized get() = queue.isNotEmpty()

    /** Надпись без пробелов и с метками вместо чисел, сами числа отдельно. */
    private fun shape(text: String): Pair<String, List<String>> {
        val nums = ArrayList<String>()
        return NUM.replace(Zh.key(text)) { nums += it.value; "{${nums.size}}" } to nums
    }

    @Synchronized
    fun tr(text: String): String? {
        if (known.isEmpty()) return null
        val (key, nums) = shape(text)
        val ru = known[key] ?: return null
        return MARK.replace(ru) { nums.getOrNull(it.groupValues[1].toInt() - 1) ?: "" }
    }

    /** Поставить в очередь. Личное, чужое и длинное не отправляется. */
    @Synchronized
    fun want(pkg: String, text: String): Boolean {
        if (!open(pkg) || '\n' in text.trim()) return false
        val (key, nums) = shape(text)
        // Длинная цепочка цифр это номер телефона, VIN или код, а не показание машины.
        if (key.length > 80 || key.count { Zh.cjk(it) } !in 1..LONGEST || nums.size > 4 || nums.any { n -> n.count(Char::isDigit) > 4 }) return false
        if (key in known || (refused[key] ?: 0) > now() || queue.size >= 300) return false
        if (!queue.add(key)) return false
        if (queue.size == 1) nextAt = maxOf(nextAt, now() + COLLECT_MS)
        return true
    }

    /** Порция для облака или пусто, если спрашивать нечего или рано. */
    @Synchronized
    fun batch(): List<String> {
        val t = now()
        if (t / DAY_MS != day) { day = t / DAY_MS; asked = 0 }
        if (queue.isEmpty() || t < nextAt || asked >= DAY_BATCHES) return emptyList()
        asked++
        nextAt = t + GAP_MS
        var left = SYMBOLS
        return queue.take(BATCH).takeWhile { left -= it.length; left >= 0 }
    }

    /** Ответ облака. Принимается только короткий русский текст с теми же метками, остальное не показывается. */
    @Synchronized
    fun accept(sent: List<String>, got: List<String?>): Int {
        var n = 0
        fails = 0
        sent.forEachIndexed { i, key ->
            queue.remove(key)
            val ru = got.getOrNull(i)?.trim().orEmpty()
            if (good(key, ru)) { known[key] = ru; n++ } else refused[key] = now() + REFUSED_MS
        }
        while (known.size > MAX) known.remove(known.keys.first())
        dirty = true
        return n
    }

    /** Облако не ответило: пауза растёт от пяти минут до часа. [waitS]: сколько попросило подождать само облако. */
    @Synchronized
    fun failed(waitS: Int = 0) {
        fails++
        nextAt = now() + maxOf(waitS * 1000L, minOf(FAIL_MS shl minOf(fails - 1, 4), FAIL_MAX_MS))
    }

    private fun good(key: String, ru: String): Boolean {
        fun marks(s: String) = MARK.findAll(s).map { it.value }.sorted().toList()
        return ru.any { it in 'А'..'я' || it == 'ё' || it == 'Ё' } && !Zh.has(ru) && '\n' !in ru && "http" !in ru && marks(key) == marks(ru) &&
            ru.length <= maxOf(24, key.count { Zh.cjk(it) } * 5 + 14)
    }

    @Synchronized
    fun dump(): String {
        dirty = false
        val t = now()
        return (known.map { (k, v) -> "$k\t$v" } + refused.filter { it.value > t }.map { (k, v) -> "$k\t!$v" }).joinToString("\n")
    }

    @Synchronized
    fun load(lines: Sequence<String>) {
        for (x in lines) {
            val p = x.split('\t')
            if (p.size != 2 || p[0].isEmpty()) continue
            if (p[1].startsWith("!")) p[1].drop(1).toLongOrNull()?.let { refused[p[0]] = it } else if (good(p[0], p[1])) known[p[0]] = p[1]
        }
        dirty = false
    }

    companion object {
        const val BATCH = 20
        /** Сколько иероглифов бывает в одной надписи и знаков во всей порции: больше облако не примет. */
        const val LONGEST = 60
        private const val SYMBOLS = 850

        /** Штатный экран машины, где нет личного. */
        fun open(pkg: String) = OPEN.containsMatchIn(pkg) && !PRIVATE.containsMatchIn(pkg)

        private const val GAP_MS = 60_000L
        private const val COLLECT_MS = 5_000L
        private const val FAIL_MS = 300_000L
        private const val FAIL_MAX_MS = 3_600_000L
        private const val DAY_MS = 86_400_000L
        private const val REFUSED_MS = 7 * DAY_MS
        private const val DAY_BATCHES = 40
        private const val MAX = 6000
        private val NUM = Regex("\\d+(?:[.:,/]\\d+)*")
        private val MARK = Regex("\\{(\\d)\\}") // обе скобки с чертой: без второй выражение не читает Android
        /** Штатные экраны машины. Сторонние приложения и личное (звонки, сообщения, музыка, карты, снимки) не отправляются. */
        private val OPEN = Regex("^(com\\.gxa|com\\.gxatek|space\\.syncore|com\\.syncore|com\\.desaysv|com\\.autochips|com\\.iflytek\\.cutefly\\.speechclient\\.hmi|com\\.android\\.(car|systemui|settings|permissioncontroller|bluetooth|packageinstaller))")
        private val PRIVATE = Regex("dialer|call|contact|messag|msg|sms|wechat|wecom|account|media|music|radio|video|map|navi|gallery|photo|weather|input|browser|news|ebcall", RegexOption.IGNORE_CASE)
    }
}
