package ru.bz3x.assistant.screen

/**
 * Память вида: один раз снятая надпись при следующем открытии экрана и после перезагрузки сразу получает свои цвета и
 * начертание, без снимка. Ключ включает текст и размер: у соседних надписей вид не занимается никогда.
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
    private fun exact(w: Word, night: Boolean) = name(w) + tail(w, night) + "|${w.box.w}x${w.box.h}|" + clean(w.text)
    private fun clean(s: String) = s.replace(Regex("[\\t\\r\\n]"), " ").take(40)

    /** Вид именно этой надписи, снятый раньше. */
    fun find(w: Word, night: Boolean): Style? = map[exact(w, night)]

    fun learn(w: Word, night: Boolean, s: Style) {
        val e = exact(w, night)
        val old = map[e]
        if (old == s) return
        // Вкладка выглядит по-разному, пока выбрана и пока нет, а сообщает об этом не каждое приложение: помнятся оба вида.
        if (old != null && Tint.far(old.bg, s.bg) > 15) map[other(e, old.bg)] = old
        map[e] = s
        dirty = true
    }

    /** Вид этой же надписи на таком фоне, если она уже бывала на нём: например, выбранная вкладка. */
    fun again(w: Word, night: Boolean, bg: Int): Style? {
        val e = exact(w, night)
        return map.entries.lastOrNull { it.value.sure && it.key.startsWith(e) && Tint.far(it.value.bg, bg) <= 15 }?.value
    }

    fun dump(): String {
        dirty = false
        return map.entries.joinToString("\n") { (k, s) -> listOf(k, hex(s.bg), hex(s.fg), hex(s.bg2), if (s.down) 1 else 0, s.radius, s.padL, s.padR, if (s.sure) 1 else 0, if (s.bold) 1 else 0).joinToString("\t") }
    }

    fun load(lines: Sequence<String>) {
        for (x in lines) {
            val p = x.split('\t')
            if (p.size != 10) continue
            try {
                map[p[0]] = Style(num(p[1]), num(p[2]), num(p[3]), p[4] == "1", p[5].toInt(), p[6].toInt(), p[7].toInt(), p[8] == "1", p[9] == "1")
            } catch (_: NumberFormatException) {
                // Строка оборвана выключением питания: цвет снимется заново.
            }
        }
        dirty = false
    }

    private fun other(e: String, bg: Int) = "$e|${hex(bg)}"
    private fun hex(c: Int) = "%06x".format(c and 0xFFFFFF)
    private fun num(s: String) = s.toInt(16) or (0xFF shl 24)
}
