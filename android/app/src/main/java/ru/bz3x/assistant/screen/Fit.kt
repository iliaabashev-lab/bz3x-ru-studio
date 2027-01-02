package ru.bz3x.assistant.screen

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
        val hug = (ink.l - b.l) + (b.r - ink.r) < b.w * 0.15f + 8
        val frame = if (hug) w.home else b
        val gapL = max(0, ink.l - frame.l)
        val gapR = max(0, frame.r - ink.r)
        val side = when {
            max(gapL, gapR) < frame.w * 0.06f && w.button == null -> Side.START
            abs(gapL - gapR) < max(frame.w * 0.12f, 6f) -> Side.CENTER
            gapR < gapL * 0.35f && gapR < frame.w * 0.15f -> Side.END
            else -> Side.START
        }
        val own = b.join(ink)
        var limL = min(own.l, w.home.l + 2)
        var limR = max(own.r, w.home.r - 2)
        var limT = min(own.t, w.home.t + 1)
        var limB = max(own.b, w.home.b - 1)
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
        limL = min(limL, own.l); limR = max(limR, own.r); limT = min(limT, own.t); limB = max(limB, own.b)
        var l = own.l
        var r = own.r
        when (side) {
            Side.CENTER -> min(own.l - limL, limR - own.r).let { l -= it; r += it }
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
     * Часть окна, отведённая надписи. Граница с каждой другой проходит посередине промежутка между китайскими буквами, по
     * той стороне, где он шире. Правило одно для обеих, поэтому их места не пересекаются никогда.
     */
    fun room(w: Word, words: List<Word>, window: Box): Box {
        var (l, t, r, b) = window
        val a = w.ink
        for (o in words) {
            val c = o.ink
            if (o === w || a.hits(c)) continue
            val across = max(c.l - a.r, a.l - c.r)
            val along = max(c.t - a.b, a.t - c.b)
            if (across >= along) {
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
