package ru.bz3x.assistant.screen

import ru.bz3x.assistant.Ink
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Вид надписи. [bg2] отличается от [bg], если фон переходит в другой цвет: слева направо или, при [down], сверху вниз.
 * [padL], [padR]: сколько точек у края самого элемента занято его рисунком (стрелка списка, значок). [sure]: цвет букв
 * снят с экрана, а не подобран. [bold]: у китайских букв жирный штрих, русские рисуются таким же.
 */
data class Style(
    val bg: Int, val fg: Int, val bg2: Int = bg, val down: Boolean = false, val radius: Int = 0,
    val padL: Int = 0, val padR: Int = 0, val sure: Boolean = true, val bold: Boolean = false,
)

/** Кусок снимка экрана; [x], [y]: его левый верхний угол на экране. */
class Grid(val x: Int, val y: Int, val w: Int, val h: Int, val px: IntArray) {
    val box = Box(x, y, x + w, y + h)
    operator fun get(sx: Int, sy: Int) = px[(sy - y) * w + (sx - x)]

    /** Тот же кусок без затемнения в [k] раз. Цвет снимается с него: на тёмном снимке бледный текст подправило бы правило о контрасте. */
    fun light(k: Float) = if (k >= 1f || k <= 0f) this else Grid(x, y, w, h, IntArray(px.size) { Tint.undim(px[it], k) })
}

/** Кем служит надпись на экране: от этого зависят начертание и запасные цвета. */
enum class Role { TITLE, BUTTON, BODY, NOTE }

/** Цвета надписей по снимку экрана. Чистый Kotlin без Android: проверяется обычным тестом (TintTest). */
object Tint {
    const val WHITE = -0x1
    private const val OPAQUE = -0x1000000
    private const val INK = 0xFF0A1532.toInt()
    /** Контраст настоящего цвета букв поднимается, только если надпись почти сливается с фоном. */
    private const val REAL_MIN = 2.0
    private const val GUESS_MIN = 4.0

    private fun r(c: Int) = c shr 16 and 255
    private fun g(c: Int) = c shr 8 and 255
    private fun b(c: Int) = c and 255
    private fun rgb(r: Int, g: Int, b: Int) = OPAQUE or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    /** Сумма отличий по трём цветам. */
    fun far(a: Int, c: Int) = abs(r(a) - r(c)) + abs(g(a) - g(c)) + abs(b(a) - b(c))

    /** Прозрачный цвет поверх фона: в ресурсах машины почти все цвета текста и кнопок заданы так. */
    fun over(top: Int, under: Int): Int = mix(under, top, (top ushr 24) / 255f)

    fun mix(a: Int, c: Int, k: Float) =
        rgb((r(a) + (r(c) - r(a)) * k + 0.5f).toInt(), (g(a) + (g(c) - g(a)) * k + 0.5f).toInt(), (b(a) + (b(c) - b(a)) * k + 0.5f).toInt())

    fun dim(c: Int, k: Float) = if (k >= 1f) c else mix(OPAQUE, c, k)

    private fun luma(c: Int): Double {
        fun ch(v: Int) = (v / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * ch(r(c)) + 0.7152 * ch(g(c)) + 0.0722 * ch(b(c))
    }

    /** Контраст двух цветов по WCAG: от 1 до 21. */
    fun ratio(a: Int, c: Int): Double {
        val (x, y) = luma(a) to luma(c)
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }

    /** Цвет букв с контрастом не ниже [least]: оттенок сохраняется, добавляется ровно столько белого или тёмного, сколько нужно. */
    fun legible(fg: Int, bg: Int, least: Double): Int {
        if (ratio(fg, bg) >= least) return fg or OPAQUE
        val to = if (ratio(WHITE, bg) >= ratio(INK, bg)) WHITE else INK
        for (i in 1..10) mix(fg, to, i / 10f).let { if (ratio(it, bg) >= least) return it }
        return to
    }

    /** Самый частый цвет в [zone] и доля точек этого цвета. Закрытое [taken] не считается. [near]: только оттенки этого фона, без букв. */
    fun common(g: Grid, zone: List<Box>, taken: List<Box> = emptyList(), near: Int? = null): Pair<Int, Float>? {
        val count = IntArray(4096)
        val points = ArrayList<Int>()
        for (z in zone) {
            val a = z.cut(g.box)
            if (a.empty) continue
            val step = if (a.area > 6000) 2 else 1
            for (y in a.t until a.b step step) for (x in a.l until a.r step step) {
                if (taken.any { x in it.l until it.r && y in it.t until it.b }) continue
                val c = g[x, y]
                points += c
                if (near != null && far(c, near) > 180) continue
                count[(c shr 12 and 0xF00) or (c shr 8 and 0xF0) or (c shr 4 and 0xF)]++
            }
        }
        if (points.isEmpty()) return null
        val best = count.indices.maxByOrNull { count[it] } ?: return null
        val seed = rgb((best shr 8 and 15) * 17, (best shr 4 and 15) * 17, (best and 15) * 17)
        // Цвет на границе ячеек делится между соседними: среднее берётся по близким точкам, а не по одной ячейке.
        var mean = average(points, seed, 48) ?: seed
        mean = average(points, mean, 24) ?: mean
        return mean to points.count { far(it, mean) <= 24 }.toFloat() / points.size
    }

    /** Доля точек, близких к цвету [bg] по оттенку: фон с плавным переходом проходит, фотография нет. */
    private fun tone(g: Grid, zone: List<Box>, taken: List<Box>, bg: Int): Float {
        var n = 0
        var all = 0
        for (z in zone) for (y in z.t until z.b) for (x in z.l until z.r step 2) {
            if (taken.any { x in it.l until it.r && y in it.t until it.b }) continue
            all++
            if (far(g[x, y], bg) <= 90) n++
        }
        return if (all == 0) 0f else n.toFloat() / all
    }

    private fun average(points: List<Int>, near: Int, span: Int): Int? {
        var n = 0
        var x = 0L
        var y = 0L
        var z = 0L
        for (c in points) if (far(c, near) <= span) { n++; x += r(c); y += g(c); z += b(c) }
        return if (n == 0) null else rgb(((x + n / 2) / n).toInt(), ((y + n / 2) / n).toInt(), ((z + n / 2) / n).toInt())
    }

    /** [seen]: китайская надпись на снимке есть. [free]: докуда вокруг неё тянется чистый фон, не дальше cell. [most]: 0 на пустом снимке. */
    class Look(val style: Style, val seen: Boolean, val free: Box, val most: Int)

    /**
     * Фон и буквы ещё не закрытой надписи. Фон берётся по точкам между буквами и вокруг них внутри элемента, цвет букв:
     * среднее по самым далёким от фона точкам, то есть по серединам штрихов без сглаженных краёв.
     */
    fun look(g: Grid, w: Word, cell: Box, taken: List<Box> = emptyList()): Look? {
        val zone = w.ink.grow(3).cut(w.box.join(w.ink)).cut(g.box)
        if (zone.empty) return null
        val (most0, share) = common(g, listOf(zone), taken) ?: return null
        // На переходе цвета одинаковых точек фона мало, и самым частым оказывается цвет букв. Вокруг них букв нет.
        val rim = zone.minus(listOf(w.ink))
        val outside = common(g, rim, taken)?.first?.takeIf { far(it, most0) > 90 && tone(g, rim, taken, it) >= 0.6f }
        val bg = outside ?: most0
        val plain = share >= 0.3f || tone(g, listOf(zone), taken, bg) >= 0.45f
        var bg2 = bg
        var from = bg
        var down = false
        if (share >= 0.08f) {
            val side = max(3, zone.w / 6)
            val edge = max(2, zone.h / 5)
            fun one(z: Box) = common(g, listOf(z), taken, bg)?.takeIf { it.second >= 0.25f }?.first
            val (x0, x1) = one(Box(zone.l, zone.t, zone.l + side, zone.b)) to one(Box(zone.r - side, zone.t, zone.r, zone.b))
            val (y0, y1) = one(Box(zone.l, zone.t, zone.r, zone.t + edge)) to one(Box(zone.l, zone.b - edge, zone.r, zone.b))
            val across = if (x0 != null && x1 != null) far(x0, x1) else 0
            val along = if (y0 != null && y1 != null) far(y0, y1) else 0
            // Плавный переход, а не две разные плашки: середина лежит между краями.
            if (max(across, along) in 12..180) {
                val (a, c) = if (across >= along) x0!! to x1!! else y0!! to y1!!
                if (far(mix(a, c, 0.5f), bg) <= max(across, along)) { from = a; bg2 = c; down = along > across }
            }
        }
        fun at(x: Int, y: Int): Int = if (bg2 == from) from else
            mix(from, bg2, (if (down) (y - zone.t).toFloat() / zone.h else (x - zone.l).toFloat() / zone.w).coerceIn(0f, 1f))

        val ink = w.ink.cut(g.box)
        val rows = IntArray(max(1, ink.h))
        var most = 0
        for (y in ink.t until ink.b) for (x in ink.l until ink.r) {
            if (taken.any { x in it.l until it.r && y in it.t until it.b }) continue
            val d = far(g[x, y], at(x, y))
            if (d > rows[y - ink.t]) rows[y - ink.t] = d
            if (d > most) most = d
        }
        var n = 0
        var sr = 0L
        var sg = 0L
        var sb = 0L
        if (most > 0) for (y in ink.t until ink.b) for (x in ink.l until ink.r) {
            if (taken.any { x in it.l until it.r && y in it.t until it.b }) continue
            val c = g[x, y]
            if (far(c, at(x, y)) >= most * 0.85f) { n++; sr += r(c); sg += g(c); sb += b(c) }
        }
        val mid = mix(from, bg2, 0.5f)
        val fg = if (n == 0) WHITE else rgb((sr / n).toInt(), (sg / n).toInt(), (sb / n).toInt())
        val clean = { x: Int, y: Int -> far(g[x, y], at(x, y)) <= 40 }
        val free = if (plain) spread(g, w.ink, cell, clean) else w.ink
        val style = Style(
            from, legible(if (most < 60) text(mid) else fg, mid, if (most < 60) GUESS_MIN else REAL_MIN), bg2, down,
            radius = w.button?.let { corner(g, it, from, bg2) } ?: 0,
            padL = if (free.l > w.box.l && cell.l <= w.box.l) free.l - w.box.l else 0,
            padR = if (free.r < w.box.r && cell.r >= w.box.r) w.box.r - free.r else 0,
            sure = plain && most >= 60,
            bold = plain && most >= 60 && bold(ink, w.size, taken) { x, y -> far(g[x, y], at(x, y)) >= most * 0.5f },
        )
        return Look(style, !Ink.hidden(rows, most, w.line), free, most)
    }

    /**
     * Жирный ли штрих: средняя толщина вертикальных линий в долях кегля. У обычных иероглифов на экране 1920x1080 она от
     * 0,07 до 0,095, у жирных от 0,11. Мельче 20 точек штрих в одну-две точки об этом не говорит.
     */
    private fun bold(ink: Box, size: Float, taken: List<Box>, on: (Int, Int) -> Boolean): Boolean {
        if (size < 20f) return false
        var n = 0
        var sum = 0
        for (y in ink.t until ink.b) {
            var run = 0
            for (x in ink.l..ink.r) {
                if (x < ink.r && taken.none { x in it.l until it.r && y in it.t until it.b } && on(x, y)) { run++; continue }
                if (run in 1..(size * 0.25f).toInt()) { n++; sum += run }
                run = 0
            }
        }
        return n >= 12 && sum.toFloat() / n >= size * 0.105f
    }

    /** След букв внутри [box], когда элемент не сказал, где они: рамка всего, что заметно отличается от фона. Скруглённые углы не в счёт. */
    fun glyphs(g: Grid, box: Box, taken: List<Box> = emptyList()): Box? {
        val a = box.cut(g.box)
        val pad = (min(a.w, a.h) * 0.15f).toInt()
        val inner = Box(a.l + pad, a.t + pad, a.r - pad, a.b - pad)
        if (inner.empty) return null
        val (bg, share) = common(g, listOf(inner), taken) ?: return null
        if (share < 0.25f) return null
        fun each(f: (Int, Int, Int) -> Unit) {
            for (y in inner.t until inner.b) for (x in inner.l until inner.r) if (taken.none { x in it.l until it.r && y in it.t until it.b }) f(x, y, far(g[x, y], bg))
        }
        var most = 0
        each { _, _, d -> if (d > most) most = d }
        if (most < 60) return null
        var (l, t, r, b) = Box(Int.MAX_VALUE, Int.MAX_VALUE, 0, 0)
        each { x, y, d -> if (d >= most * 0.4f) { l = min(l, x); t = min(t, y); r = max(r, x + 1); b = max(b, y + 1) } }
        // Буквы доходят до края осмотренного: значит, продолжаются и за ним.
        return Box(if (l <= inner.l) a.l else l - 1, if (t <= inner.t) a.t else t - 1, if (r >= inner.r) a.r else r + 1, if (b >= inner.b) a.b else b + 1)
    }

    /** Насколько чистый фон тянется от букв во все стороны. */
    private fun spread(g: Grid, ink: Box, cell: Box, clean: (Int, Int) -> Boolean): Box {
        val lim = cell.cut(g.box)
        var (l, t, r, b) = ink.cut(lim)
        fun col(x: Int, y0: Int, y1: Int): Boolean { for (y in y0 until y1 step 2) if (!clean(x, y)) return false; return true }
        fun row(y: Int, x0: Int, x1: Int): Boolean { for (x in x0 until x1 step 2) if (!clean(x, y)) return false; return true }
        while (r < lim.r && col(r, t, b)) r++
        while (l > lim.l && col(l - 1, t, b)) l--
        while (b < lim.b && row(b, l, r)) b++
        while (t > lim.t && row(t - 1, l, r)) t--
        // До чужого рисунка остаётся зазор.
        return Box(if (l > lim.l) min(l + 3, ink.l) else l, if (t > lim.t) min(t + 1, ink.t) else t, if (r < lim.r) max(r - 3, ink.r) else r, if (b < lim.b) max(b - 1, ink.b) else b)
    }

    /** Радиус скругления кнопки: от угла по диагонали до первой точки её фона. 0: угол прямой или своего фона у неё нет. */
    fun corner(g: Grid, btn: Box, bg: Int, bg2: Int = bg): Int {
        if (!g.box.holds(btn)) return 0
        val half = min(btn.w, btn.h) / 2
        fun walk(x: Int, y: Int, dx: Int, dy: Int): Int {
            for (i in 0 until half) { val c = g[x + dx * i, y + dy * i]; if (far(c, bg) <= 40 || far(c, bg2) <= 40) return i }
            return half
        }
        val steps = listOf(walk(btn.l, btn.t, 1, 1), walk(btn.r - 1, btn.t, -1, 1), walk(btn.l, btn.b - 1, 1, -1), walk(btn.r - 1, btn.b - 1, -1, -1)).sorted()
        val at = (steps[1] + steps[2]) / 2f
        val radius = (at / 0.2929f + 0.5f).toInt()
        return if (radius > half + 3) 0 else radius
    }

    /** Фон вокруг уже нарисованного перевода: полоска за его краем, но внутри [within]. */
    fun ring(g: Grid, patch: Box, within: Box): Pair<Int, Float>? {
        val out = patch.grow(4).cut(within)
        val zone = listOf(Box(out.l, out.t, out.r, patch.t - 1), Box(out.l, patch.b + 1, out.r, out.b), Box(out.l, out.t, patch.l - 1, out.b), Box(patch.r + 1, out.t, out.r, out.b))
        return common(g, zone.filter { !it.empty })
    }

    /**
     * Переход цвета снимается заново по краям готовой подложки: она длиннее китайской надписи, и по цветам у букв её
     * дальний конец получился бы темнее или светлее фона. Китайские буквы [ink] ещё видны и в расчёт не идут.
     */
    fun ends(g: Grid, s: Style, patch: Box, ink: Box, taken: List<Box> = emptyList()): Style {
        val p = patch.cut(g.box)
        if (p.w < 12 || p.h < 12) return s
        val skip = taken + ink.grow(1)
        fun one(z: Box) = common(g, listOf(z), skip, mix(s.bg, s.bg2, 0.5f))?.takeIf { it.second >= 0.6f }?.first
        val (x0, x1) = one(Box(p.l, p.t, p.l + 4, p.b)) to one(Box(p.r - 4, p.t, p.r, p.b))
        val (y0, y1) = one(Box(p.l, p.t, p.r, p.t + 2)) to one(Box(p.l, p.b - 2, p.r, p.b))
        val across = if (x0 != null && x1 != null) far(x0, x1) else 0
        val along = if (y0 != null && y1 != null) far(y0, y1) else 0
        if (max(across, along) !in 6..240) return s
        val down = along > across
        val (a, c) = if (down) y0!! to y1!! else x0!! to x1!!
        // Переход настоящий, только если у китайских букв он проходит через тот цвет, который там снят.
        val k = if (down) (ink.cy - p.t).toFloat() / p.h else (ink.cx - p.l).toFloat() / p.w
        return if (far(mix(a, c, k.coerceIn(0f, 1f)), mix(s.bg, s.bg2, 0.5f)) <= 30) s.copy(bg = a, bg2 = c, down = down) else s
    }

    /** Приметные точки нарисованного перевода: по ним видно, успел ли он исчезнуть с экрана перед снимком. */
    class Face(val x: IntArray, val y: IntArray, val c: IntArray)

    fun face(g: Grid, patch: Box, s: Style): Face? {
        val a = patch.cut(g.box)
        val all = ArrayList<IntArray>()
        for (y in a.t until a.b) for (x in a.l until a.r) { val c = g[x, y]; if (min(far(c, s.bg), far(c, s.bg2)) > 90) all += intArrayOf(x, y, c) }
        if (all.size < 24) return null
        val some = List(64) { all[it * all.size / 64] }
        return Face(IntArray(64) { some[it][0] }, IntArray(64) { some[it][1] }, IntArray(64) { some[it][2] })
    }

    /** Перевод на снимке всё ещё виден: снимать с него цвета нельзя. */
    fun still(f: Face, at: (Int, Int) -> Int): Boolean = f.x.indices.count { far(at(f.x[it], f.y[it]), f.c[it]) <= 30 } >= f.x.size * 0.85f

    /** Вокруг мелкой надписи на самом деле свободно: место по прошлому снимку определено неверно. */
    fun wider(g: Grid, patch: Box, cell: Box, s: Style): Boolean {
        val free = spread(g, patch, cell.join(patch)) { x, y ->
            far(g[x, y], mix(s.bg, s.bg2, (if (s.down) (y - patch.t).toFloat() / patch.h else (x - patch.l).toFloat() / patch.w).coerceIn(0f, 1f))) <= 40
        }
        return free.w > patch.w * 1.15f + 4
    }

    /** Какая доля полоски вокруг перевода того же цвета, что и его подложка. */
    fun match(g: Grid, patch: Box, within: Box, s: Style): Float {
        val out = patch.grow(4).cut(within).cut(g.box)
        var n = 0
        var all = 0
        for (y in out.t until out.b) for (x in out.l until out.r) {
            if (x in patch.l - 1 until patch.r + 1 && y in patch.t - 1 until patch.b + 1) continue
            all++
            val k = if (s.down) (y - patch.t).toFloat() / patch.h else (x - patch.l).toFloat() / patch.w
            if (far(g[x, y], mix(s.bg, s.bg2, k.coerceIn(0f, 1f))) <= 30) n++
        }
        return if (all == 0) 1f else n.toFloat() / all
    }

    /** Фон вокруг перевода остался прежним: для перехода цвета подходит любая точка между его краями. */
    fun same(ring: Int, s: Style, k: Float = 1f): Boolean {
        val (a, c) = dim(s.bg, k) to dim(s.bg2, k)
        return min(far(ring, a), far(ring, c)) <= 30 || far(ring, mix(a, c, 0.5f)) <= 30 + far(a, c) / 2
    }

    /** Читаемый цвет букв на этом фоне, когда настоящий неизвестен. */
    fun text(bg: Int): Int = if (ratio(WHITE, bg) >= ratio(INK, bg)) over(0xE6FFFFFF.toInt(), bg) else over(0xE60A1532.toInt(), bg)

    /** Фон сменился под готовым переводом. [mate]: эта же надпись на таком фоне, если она уже снималась; иначе прежние буквы, если они читаются. */
    fun recolor(old: Style, bg: Int, mate: Style?): Style =
        Style(bg, mate?.fg ?: if (ratio(old.fg, bg) >= GUESS_MIN) old.fg else legible(text(bg), bg, GUESS_MIN), radius = old.radius, padL = old.padL, padR = old.padR, sure = false, bold = old.bold)

    /** Отпечаток экрана: точки рисунка (первые [marks]) и точки его фона. По нему видно, остался ли экран под диалогом. */
    class Print(val x: IntArray, val y: IntArray, val c: IntArray, val marks: Int)

    fun print(area: Box, avoid: List<Box>, at: (Int, Int) -> Int): Print? {
        val all = ArrayList<IntArray>()
        for (j in 0 until 24) for (i in 0 until 40) {
            val x = area.l + (area.w * (i + 0.5f) / 40).toInt()
            val y = area.t + (area.h * (j + 0.5f) / 24).toInt()
            if (avoid.none { x in it.l until it.r && y in it.t until it.b }) all += intArrayOf(x, y, at(x, y))
        }
        if (all.size < 40) return null
        val votes = all.groupingBy { it[2] and 0xF0F0F0 }.eachCount()
        val base = votes.maxByOrNull { it.value }!!.key
        val ground = all.first { it[2] and 0xF0F0F0 == base }[2]
        fun some(list: List<IntArray>, n: Int) = if (list.size <= n) list else List(n) { list[it * list.size / n] }
        val (flat, drawn) = all.partition { far(it[2], ground) <= 40 }
        val marks = some(drawn, 64)
        val list = marks + some(flat, 32)
        return Print(IntArray(list.size) { list[it][0] }, IntArray(list.size) { list[it][1] }, IntArray(list.size) { list[it][2] }, marks.size)
    }

    /**
     * Во сколько раз потемнел прежний экран, если он всё ещё виден под окном; null, если там уже другой. Одного фона мало:
     * у соседних экранов он одинаковый, поэтому должен совпасть и рисунок. [avoid]: что закрыто диалогом и переводами.
     */
    fun through(p: Print, avoid: List<Box>, at: (Int, Int) -> Int): Float? {
        val open = p.x.indices.filter { i -> avoid.none { p.x[i] in it.l until it.r && p.y[i] in it.t until it.b } }
        fun sum(c: Int) = r(c) + g(c) + b(c)
        val ks = open.filter { sum(p.c[it]) >= 90 }.map { sum(at(p.x[it], p.y[it])).toFloat() / sum(p.c[it]) }.sorted()
        if (ks.size < 4) return null
        val k = ks[ks.size / 2]
        if (k > 1.15f || k < 0.02f) return null
        fun good(list: List<Int>) = list.count { far(at(p.x[it], p.y[it]), dim(p.c[it], k)) <= 42 } >= list.size * 0.7f
        val marks = open.filter { it < p.marks }
        return if (marks.size >= 4 && good(marks) && good(open)) k.coerceAtMost(1f) else null
    }

    /** Цвет, который после затемнения в [k] раз станет [c]. */
    fun undim(c: Int, k: Float) = if (k >= 1f || k <= 0f) c else rgb((r(c) / k + 0.5f).toInt(), (g(c) / k + 0.5f).toInt(), (b(c) / k + 0.5f).toInt())

    /**
     * То же, что [through], когда отпечатка нет или он от прошлой страницы: прежний экран узнаётся по самим иероглифам
     * на своих местах. Пара: что видно на месте надписи и какой она была. [usual]: обычное затемнение под таким окном.
     */
    fun under(seen: List<Pair<Look?, Style?>>, usual: Float): Float? {
        val there = seen.mapNotNull { (l, s) -> if (l?.seen == true) l to s?.takeIf { it.sure } else null }
        if (there.isEmpty() || there.size < seen.size * 0.7f) return null
        fun sum(c: Int) = r(c) + g(c) + b(c)
        val ks = ArrayList<Float>()
        for ((l, s) in there) if (s != null) {
            if (sum(s.bg) >= 90) ks += sum(l.style.bg).toFloat() / sum(s.bg)
            if (sum(s.fg) >= 240) ks += sum(l.style.fg).toFloat() / sum(s.fg)
        }
        // Цвета прежнего экрана неизвестны: одной-двух надписей для вывода мало.
        if (ks.isEmpty()) return if (there.size >= 3) usual else null
        ks.sort()
        val k = ks[ks.size / 2]
        if (k !in 0.05f..1.15f) return null
        val known = there.filter { it.second != null }
        return if (known.count { (l, s) -> far(l.style.bg, dim(s!!.bg, k)) <= 42 } >= known.size * 0.7f) min(k, 1f) else null
    }

    /** Надпись прямо поверх картинки с камеры: фон под ней всё время меняется, поэтому плашка своя, тёмная, как у подсказок машины. */
    val CHIP = Style(0xFF1B1E26.toInt(), WHITE, radius = 6)

    /**
     * Запасные цвета, пока снимка нет. Значения из ресурсов штатных настроек bZ3X (car_settings, gxa_systemui): экран
     * #000000, окно #22252E, плитка #14CCE0FF поверх них, активная кнопка #0078D4, текст 85, 60 и 30 % белого; днём те
     * же доли #0A1532 на #F5F6FA.
     */
    fun fallback(role: Role, night: Boolean, panel: Boolean, active: Boolean, on: Boolean): Style {
        val base = if (night) (if (panel) 0xFF22252E else 0xFF000000).toInt() else (if (panel) 0xFFFFFFFF else 0xFFF5F6FA).toInt()
        if (role == Role.BUTTON && active) return Style(0xFF0078D4.toInt(), WHITE, sure = false)
        val bg = if (role == Role.BUTTON) over(if (night) 0x14CCE0FF else 0x0D000E20, base) else base
        val share = if (!on) 0x4D else if (role == Role.NOTE) 0x99 else 0xD9
        return Style(bg, over((share shl 24) or (if (night) 0xFFFFFF else 0x0A1532), bg), sure = false)
    }
}
