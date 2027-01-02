package ru.bz3x.assistant.screen

/**
 * Память цветов: один раз снятый вид элемента подходит и при следующем открытии экрана, и после перезагрузки, поэтому
 * перевод появляется сразу в нужных цветах, без снимка. Общий ключ описывает элемент (приложение, имя, состояние, ночь),
 * точный добавляет текст: он нужен, когда под одним именем встречаются разные цвета.
 */
class Styles(private val limit: Int = 4000) {
    private val map = object : LinkedHashMap<String, Style>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Style>) = size > limit
    }
    /** Есть что записать на диск. */
    var dirty = false
        private set
    val size get() = map.size

    private fun common(w: Word, night: Boolean) = "${w.pkg}|${w.id.substringAfterLast('/').ifEmpty { w.cls }}|${w.state}|${if (night) 1 else 0}|${(w.size / 6).toInt()}"
    private fun exact(w: Word, night: Boolean) = common(w, night) + "|" + clean(w.text)
    private fun clean(s: String) = s.replace(Regex("[\\t\\r\\n]"), " ").take(40)

    fun find(w: Word, night: Boolean): Style? = map[exact(w, night)] ?: map[common(w, night)]

    fun learn(w: Word, night: Boolean, s: Style) {
        val c = common(w, night)
        val e = exact(w, night)
        val had = map[c]
        if (had == null && s.sure) map[c] = s
        else if (had != null && alike(had, s) && s.sure) { if (map.remove(e) == null) return } else if (map[e] == s) return else map[e] = s
        dirty = true
    }

    private fun alike(a: Style, b: Style) =
        Tint.far(a.bg, b.bg) <= 12 && Tint.far(a.bg2, b.bg2) <= 12 && Tint.far(a.fg, b.fg) <= 45 && a.radius / 4 == b.radius / 4 && a.padL == b.padL && a.padR == b.padR

    /** Вид соседнего элемента того же приложения с таким же фоном: например, активная вкладка, уже снятая раньше. */
    fun mate(pkg: String, bg: Int): Style? = map.entries.lastOrNull { it.value.sure && it.key.startsWith("$pkg|") && Tint.far(it.value.bg, bg) <= 15 }?.value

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
