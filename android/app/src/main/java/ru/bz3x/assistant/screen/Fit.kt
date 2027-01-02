package ru.bz3x.assistant.screen

import ru.bz3x.assistant.Zh
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Место и кегль русской надписи. Чистый Kotlin без Android: проверяется обычным тестом (FitTest). */
object Fit {
    enum class Side { START, CENTER, END }

    /**
     * [cell]: место под перевод. [room]: граница с соседними надписями, за неё не выходит даже подложка: рисование
     * обрезано по ней, поэтому два перевода друг на друга не попадают.
     */
    class Place(val cell: Box, val side: Side, val room: Box)

    class Pick(val size: Float, val rows: Int, val cut: Boolean)

    private val TITLE = Regex("title|header|caption_main|(^|_)name", RegexOption.IGNORE_CASE)
    private val NOTE = Regex("desc|summary|sub_?title|tips?($|_)|hint|remark|content|second", RegexOption.IGNORE_CASE)

    fun role(w: Word): Role {
        val id = w.id.substringAfterLast('/')
        val tight = w.button != null && w.button.h <= max(w.size * 3.6f, w.box.h * 1.6f)
        return when {
            w.cls.endsWith("Button") || w.active && tight -> Role.BUTTON
            NOTE.containsMatchIn(id) -> Role.NOTE
            TITLE.containsMatchIn(id) -> Role.TITLE
            tight && w.button!!.w <= w.box.w * 4 -> Role.BUTTON
            else -> Role.BODY
        }
    }

    /**
     * Русский длиннее китайского, а рамка надписи часто сделана ровно под иероглифы. Место добавляется внутри её же
     * контейнера [Word.home], до соседних элементов [solid]; промежуток до другой китайской надписи делится пополам.
     * [window]: окно надписи, за его край она не выходит.
     */
    fun place(w: Word, solid: List<Box>, words: List<Word>, window: Box, padL: Int = 0, padR: Int = 0): Place {
        val b = w.box
        val ink = w.ink
        // Рамка сделана по иероглифам. Если место букв неизвестно, у кнопки рамка это сама кнопка.
        val hug = if (w.exact) (ink.l - b.l) + (b.r - ink.r) < b.w * 0.15f + 8 else w.button != b
        // Перевод не выходит за кнопку: её край виден. Нажимаемая надпись без своей подложки кнопкой не считается.
        val btn = w.button?.takeIf { it.holds(b) && !(it == b && hug) }
        val home = if (btn != null && btn.area < w.home.area) btn else w.home
        val frame = if (hug) home else b
        val gapL = max(0, ink.l - frame.l)
        val gapR = max(0, frame.r - ink.r)
        val side = when {
            !w.exact && ink == b -> if (w.button == b) Side.CENTER else Side.START
            max(gapL, gapR) < frame.w * 0.06f && w.button == null -> Side.START
            abs(gapL - gapR) < max(frame.w * 0.12f, 6f) -> Side.CENTER
            gapR < gapL * 0.35f && gapR < frame.w * 0.15f -> Side.END
            else -> Side.START
        }
        val own = b.join(ink)
        val pad = if (btn != null && home == btn) (btn.w * 0.05f).toInt().coerceIn(4, 16) else (home.w / 50).coerceIn(2, 12)
        var limL = min(ink.l, home.l + pad)
        var limR = max(ink.r, home.r - pad)
        var limT = min(own.t, home.t + 1)
        var limB = max(own.b, home.b - 1)
        val twins = words.mapTo(HashSet()) { it.box }
        for (s in solid) {
            if (s == b || s.holds(b) || b.holds(s)) continue
            val beside = min(s.b, b.b) - max(s.t, b.t) >= min(b.h, s.h) * 0.3f
            val half = s in twins
            if (beside) {
                if (s.r <= b.l + 2) limL = max(limL, if (half) (s.r + b.l + 1) / 2 + 2 else s.r + 4)
                if (s.l >= b.r - 2) limR = min(limR, if (half) (b.r + s.l) / 2 - 2 else s.l - 4)
            } else if (min(s.r, b.r) - max(s.l, b.l) > 0) {
                if (s.b <= b.t + 2) limT = max(limT, if (half) (s.b + b.t + 1) / 2 else s.b + 1)
                if (s.t >= b.b - 2) limB = min(limB, if (half) (b.b + s.t) / 2 else s.t - 1)
            }
        }
        limL = min(limL, ink.l); limR = max(limR, ink.r); limT = min(limT, own.t); limB = max(limB, own.b)
        var l = ink.l
        var r = ink.r
        when (side) {
            Side.CENTER -> min(ink.l - limL, limR - ink.r).let { l -= it; r += it }
            Side.START -> { l = ink.l; r = limR }
            Side.END -> { l = limL; r = ink.r }
        }
        if (padL > 0) l = max(l, min(b.l + padL, ink.l))
        if (padR > 0) r = min(r, max(b.r - padR, ink.r))
        // По высоте рамка остаётся ровно вокруг прежней строки, не больше двух с половиной строк.
        val up = min(ink.cy - limT, limB - ink.cy)
        val half = max((ink.h + 1) / 2, min(up, (max(w.size, ink.h * 0.6f) * 1.35f).toInt()))
        val room = room(w, words, window)
        return Place(Box(l, max(ink.cy - half, min(limT, ink.t)), r, min(ink.cy + half, max(limB, ink.b))).join(ink).cut(room), side, room)
    }

    /**
     * Место под перевод с учётом чистого фона [free] на снимке. Надпись по центру остаётся по центру: если с одной стороны
     * что-то мешает, место убавляется с обеих.
     */
    fun cell(p: Place, ink: Box, free: Box?): Box {
        val c = (if (free == null) p.cell else p.cell.cut(free)).join(ink).cut(p.room)
        if (p.side != Side.CENTER) return c
        val half = max(min(ink.cx - c.l, c.r - ink.cx), (ink.w + 1) / 2)
        return Box(ink.cx - half, c.t, ink.cx + half, c.b).cut(p.room)
    }

    /** Надпись поверх картинки с камеры: место только у самих иероглифов, чуть шире и выше, чтобы картинка оставалась видна. */
    fun near(cell: Box, ink: Box): Box = cell.cut(ink.grow(max(ink.h, ink.w * 2 / 5), ink.h * 2 / 5)).join(ink)

    private val SHORT = mapOf(
        "Включить" to "Вкл.", "Включено" to "Вкл.", "Выключить" to "Выкл.", "Выключено" to "Выкл.", "Отключить" to "Выкл.",
        "Автоматически" to "Авто", "Автоматический" to "Авто", "Максимум" to "Макс.", "Минимум" to "Мин.", "Температура" to "Темп.",
    )

    /** Принятое сокращение для места, где полное слово вышло бы слишком мелким. */
    fun short(ru: String): String? = SHORT[ru]

    /** Размер шрифта по следу букв на снимке: иероглиф занимает квадрат, остальные знаки около половины. */
    fun size(text: String, ink: Box): Float {
        val n = text.sumOf { if (Zh.cjk(it)) 1.0 else if (it == '\n') 0.0 else 0.55 }.toFloat().coerceAtLeast(1f)
        val one = ink.w / n * 1.03f
        return if (ink.h > one * 1.6f) kotlin.math.sqrt(ink.w * ink.h / (n * 1.3f)) else min(one, ink.h * 1.15f)
    }

    /**
     * Часть окна, отведённая надписи. Граница с каждой другой проходит посередине промежутка между китайскими буквами.
     * Строки одна над другой делятся по высоте, чтобы длинному переводу оставалась вся ширина, соседи в одной строке по
     * ширине. Правило одно для обеих надписей, поэтому их места не пересекаются никогда.
     */
    fun room(w: Word, words: List<Word>, window: Box): Box {
        var (l, t, r, b) = window
        val a = w.ink
        for (o in words) {
            val c = o.ink
            if (o === w || a.hits(c)) continue
            val across = max(c.l - a.r, a.l - c.r)
            val along = max(c.t - a.b, a.t - c.b)
            if (along < min(a.h, c.h) * 0.3f && across >= 0) {
                if (c.l >= a.r) r = min(r, (a.r + c.l) / 2) else l = max(l, (c.r + a.l) / 2)
            } else if (c.t >= a.b) b = min(b, (a.b + c.t) / 2) else t = max(t, (c.b + a.t) / 2)
        }
        return Box(l, t, r, b)
    }

    /**
     * Две надписи на одном месте (например, кнопка и текст внутри неё): рисуется только верхняя, то есть последняя в
     * порядке экрана. Возвращает номера лишних.
     */
    fun spare(inks: List<Box>): Set<Int> = inks.indices.filterTo(HashSet()) { i -> (i + 1 until inks.size).any { inks[it].hits(inks[i]) } }

    /**
     * Самый крупный кегль от [least] до [full], при котором текст помещается целиком: сначала одна строка, вторая и третья
     * только если они заметно крупнее. [fits]: помещается ли текст при таком кегле в столько строк без разорванных слов.
     */
    fun best(full: Float, least: Float, rows: Int, fits: (Float, Int) -> Boolean): Pick {
        fun top(n: Int): Float {
            if (fits(full, n)) return full
            if (!fits(least, n)) return 0f
            var lo = least
            var hi = full
            repeat(7) { val mid = (lo + hi) / 2; if (fits(mid, n)) lo = mid else hi = mid }
            return lo
        }
        var best = Pick(top(1), 1, false)
        if (best.size >= full * 0.86f) return best
        for (n in 2..rows) top(n).let { if (it > best.size * 1.12f) best = Pick(it, n, false) }
        return if (best.size > 0f) best else Pick(least, max(1, rows), true)
    }
}
