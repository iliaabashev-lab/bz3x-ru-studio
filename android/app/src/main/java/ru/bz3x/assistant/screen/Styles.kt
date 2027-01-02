package ru.bz3x.assistant.screen

/**
 * Память цветов: один раз снятый вид элемента подходит и при следующем открытии экрана, и после перезагрузки, поэтому
 * перевод появляется сразу в нужных цветах, без снимка. Точный ключ включает текст. Общий описывает только элемент
 * (приложение, имя, состояние, ночь): он годится на ту секунду, пока новой надписи ещё нет на снимке. У элемента без
 * имени общего ключа нет: под одним классом TextView живут и заголовки, и подписи, и кнопки.
 */
class Styles(private val limit: Int = 4000) {
    private val map = object : LinkedHashMap<String, Style>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Style>) = size > limit
    }
    /** Есть что записать на диск. */
    var dirty = false
        private set
    val size get() = map.size

    private fun name(w: Word) = "${w.pkg}|${w.id.substringAfterLast('/').ifEmpty { "#" + w.cls.substringAfterLast('.') }}|"
    private fun tail(w: Word, night: Boolean) = "${w.state}|${if (night) 1 else 0}"
    private fun common(w: Word, night: Boolean) = if (w.id.isEmpty()) null else name(w) + tail(w, night)
    private fun exact(w: Word, night: Boolean) = name(w) + tail(w, night) + "|${w.box.w}x${w.box.h}|" + clean(w.text)
    private fun clean(s: String) = s.replace(Regex("[\\t\\r\\n]"), " ").take(40)

    /** Вид именно этой надписи, снятый раньше. */
    fun find(w: Word, night: Boolean): Style? = map[exact(w, night)]

    /** Вид другой надписи того же элемента: цвета, скорее всего, те же, рисунок у края может быть другим. */
    fun like(w: Word, night: Boolean): Style? = common(w, night)?.let { map[it] }?.copy(padL = 0, padR = 0, sure = false)

    fun learn(w: Word, night: Boolean, s: Style) {
        val e = exact(w, night)
        if (map[e] != s) { map[e] = s; dirty = true }
        // Переход цвета зависит от места и длины надписи, соседям он не подходит.
        if (s.sure && s.bg == s.bg2) common(w, night)?.let { if (map[it] != s) { map[it] = s; dirty = true } }
    }

    /** Тот же элемент на таком же фоне: например, активная вкладка, уже снятая раньше. */
    fun mate(w: Word, bg: Int): Style? = if (w.id.isEmpty()) null else map.entries.lastOrNull { it.value.sure && it.key.startsWith(name(w)) && Tint.far(it.value.bg, bg) <= 15 }?.value

    fun dump(): String {
        dirty = false
        return map.entries.joinToString("\n") { (k, s) -> listOf(k, hex(s.bg), hex(s.fg), hex(s.bg2), if (s.down) 1 else 0, s.radius, s.padL, s.padR, if (s.sure) 1 else 0).joinToString("\t") }
    }

    fun load(lines: Sequence<String>) {
        for (x in lines) {
            val p = x.split('\t')
            if (p.size != 9) continue
            try {
                map[p[0]] = Style(num(p[1]), num(p[2]), num(p[3]), p[4] == "1", p[5].toInt(), p[6].toInt(), p[7].toInt(), p[8] == "1")
            } catch (_: NumberFormatException) {
                // Строка оборвана выключением питания: цвет снимется заново.
            }
        }
        dirty = false
    }

    private fun hex(c: Int) = "%06x".format(c and 0xFFFFFF)
    private fun num(s: String) = s.toInt(16) or (0xFF shl 24)
}
