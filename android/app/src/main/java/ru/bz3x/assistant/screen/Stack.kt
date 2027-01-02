package ru.bz3x.assistant.screen

import kotlin.math.max
import kotlin.math.min

/** Прямоугольник на экране в точках. Свой, а не android.graphics.Rect: весь расчёт проверяется обычным тестом. */
data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
    val w get() = r - l
    val h get() = b - t
    val empty get() = w <= 0 || h <= 0
    val area get() = if (empty) 0L else w.toLong() * h
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2

    fun hits(o: Box) = l < o.r && o.l < r && t < o.b && o.t < b
    fun holds(o: Box) = l <= o.l && t <= o.t && r >= o.r && b >= o.b
    fun cut(o: Box) = Box(max(l, o.l), max(t, o.t), min(r, o.r), min(b, o.b))
    fun join(o: Box) = Box(min(l, o.l), min(t, o.t), max(r, o.r), max(b, o.b))
    fun grow(x: Int, y: Int = x) = Box(l - x, t - y, r + x, b + y)

    /** Части прямоугольника, которые не закрыты ни одним из [covers]. */
    fun minus(covers: List<Box>): List<Box> {
        var left = if (empty) emptyList() else listOf(this)
        for (c in covers) {
            if (c.empty || left.none { it.hits(c) }) continue
            left = left.flatMap { p ->
                if (!p.hits(c)) return@flatMap listOf(p)
                val top = max(p.t, c.t)
                val bottom = min(p.b, c.b)
                listOf(Box(p.l, p.t, p.r, top), Box(p.l, bottom, p.r, p.b), Box(p.l, top, c.l, bottom), Box(c.r, top, p.r, bottom)).filter { !it.empty }
            }
        }
        return left
    }

    /** Какая доля прямоугольника видна под [covers]: от 0 до 1. */
    fun seen(covers: List<Box>): Float = if (empty) 0f else minus(covers).sumOf { it.area }.toFloat() / area
}

/**
 * Китайская надпись, прочитанная с экрана. Узла Android внутри нет: он возвращён системе сразу после чтения.
 * [ink]: где стоят буквы, [size]: размер шрифта, [line]: высота строки или 0, если она неизвестна, [home]: ближайший
 * контейнер шире самой надписи, [button]: кнопка или строка списка, в которой она лежит, [ru]: готовый перевод.
 * [exact]: место букв назвал сам элемент; иначе [ink] это вся его рамка, а буквы ищутся на снимке.
 */
class Word(
    val text: String, val box: Box, val ink: Box, val size: Float, val line: Float, val home: Box, val pkg: String,
    val id: String = "", val cls: String = "", val state: Int = ON, val button: Box? = null, val ru: String = "",
    val exact: Boolean = true,
) {
    fun at(ink: Box, size: Float) = Word(text, box, ink, size, line, home, pkg, id, cls, state, button, ru, exact)

    val on get() = state and ON != 0
    val active get() = state and (SELECTED or CHECKED) != 0

    companion object {
        const val ON = 1
        const val SELECTED = 2
        const val CHECKED = 4
    }
}

enum class Kind { APP, SYSTEM, KEYBOARD, CAMERA, OWN }

/**
 * Одно окно экрана. [cards]: его непрозрачные части, если само окно во весь экран прозрачное. [veil]: видно ли сквозь
 * окно во весь экран то, что под ним; null, пока не проверено. [seen]: номер прохода, когда система показывала окно.
 */
class Plane(
    val id: Int, val layer: Int, val kind: Kind, val pkg: String, val box: Box, val focused: Boolean = false,
    val touch: List<Box> = listOf(box), val cards: List<Box> = emptyList(), val veil: Boolean? = null,
    val words: List<Word> = emptyList(), val solid: List<Box> = emptyList(), val scrolls: List<Box> = emptyList(),
    val seen: Long = 0, val name: String = "",
) {
    /** То же содержимое при новом положении среди окон. */
    fun moved(f: Plane) = Plane(id, f.layer, kind, pkg, f.box, f.focused, f.touch, cards, f.veil, words, solid, scrolls, f.seen, f.name)
}

/**
 * Порядок окон: что чем закрыто. Переводятся надписи всех видимых окон сразу, а не только верхнего.
 *
 * Когда открывается диалог, Android 11 убирает окно под ним из списка для спецвозможностей, хотя на экране оно видно.
 * Поэтому надписи заднего экрана не стираются, а держатся из прошлого чтения, пока впереди диалог или прозрачное окно.
 */
object Stack {
    /**
     * [covers]: что лежит поверх надписей окна. [kept]: окно видно под диалогом, но система его не отдаёт. [strict]:
     * клавиатура и камера над этим окном, его надписи не должны задевать их даже краем.
     */
    class Layer(val plane: Plane, val covers: List<Box>, val kept: Boolean, val strict: List<Box> = emptyList())

    /** [doubt]: непроверенное окно во весь экран. */
    class Scene(val layers: List<Layer>, val doubt: Plane?, val lost: List<Plane>) {
        /** Передача R: остаются только надписи самой камеры и того, что поверх неё. Камера без своего окна: ничего. */
        fun backing() = layers.take(layers.indexOfLast { it.plane.kind == Kind.CAMERA } + 1)
    }

    /** Окно занимает почти весь экран. */
    fun full(p: Plane, screen: Box) = p.box.cut(screen).area >= screen.area * 0.95

    /** Область, сквозь которую нижние окна не видны. */
    fun mask(p: Plane, screen: Box): List<Box> {
        if (!full(p, screen)) return listOf(p.box)
        // Касания мимо окна уходят вниз: значит, и рисует оно только там, где их принимает.
        val part = p.touch.sumOf { it.cut(p.box).area } < p.box.area * 0.95
        return when {
            p.veil == true || part -> p.cards + if (part) p.touch.filter { !it.empty } else emptyList()
            // Прозрачное служебное окно без содержимого ничего не закрывает.
            p.veil == null && p.kind == Kind.SYSTEM && p.cards.isEmpty() && p.words.isEmpty() -> emptyList()
            else -> listOf(p.box)
        }
    }

    /**
     * Какие из пропавших окон закрыты насовсем. Окно прячет только то, что лежит над ним, и сразу все окна своей программы.
     * Если нынешнее переднее [front] лежало под пропавшим ([below]: что было под каждым окном), прятать его нечему. Так же,
     * если система отдаёт хоть одно окно той же программы, которое лежало под ним. [app]: чьё окно.
     */
    fun closed(front: Plane?, ids: Set<Int>, rights: Set<Int>, below: Map<Int, Set<Int>>, app: Map<Int, String> = emptyMap()): Set<Int> =
        rights.filterTo(HashSet()) { lost ->
            val under = below[lost].orEmpty()
            lost !in ids && (front != null && front.id in under || app[lost]?.let { a -> a.isNotEmpty() && under.any { it in ids && app[it] == a } } == true)
        }

    /** Открытая часть окна: рамка вокруг всего, что не закрыто окнами выше него. Вне её Android 11 надписей не отдаёт. */
    fun sight(f: Plane, all: List<Plane>): Box =
        f.box.minus(all.filter { it.layer > f.layer }.flatMap { it.touch }).reduceOrNull(Box::join) ?: Box(0, 0, 0, 0)

    /**
     * Новое чтение экрана вместе с тем, что сейчас закрыто панелью. Android 11 помечает закрытые надписи невидимыми и в
     * чтение они не попадают, а когда панель закроют, под диалогом понадобятся. Берутся из прежнего чтения того же экрана.
     * [sight]: открытая часть окна.
     */
    fun whole(p: Plane, old: Plane?, sight: Box): Plane {
        if (old == null || sight.holds(p.box) || !same(p, old)) return p
        val has = p.words.mapTo(HashSet()) { it.text to it.box }
        val words = old.words.filter { !it.box.hits(sight) && (it.text to it.box) !in has }
        if (words.isEmpty()) return p
        return Plane(p.id, p.layer, p.kind, p.pkg, p.box, p.focused, p.touch, p.cards, p.veil, p.words + words, (p.solid + old.solid.filter { !it.hits(sight) }).distinct(), p.scrolls, p.seen, p.name)
    }

    /** Тот же экран того же окна: большая часть прочитанных надписей уже была на своих местах. */
    fun same(p: Plane, old: Plane): Boolean {
        if (old.box != p.box || p.words.isEmpty()) return false
        val before = old.words.mapTo(HashSet()) { it.text to it.box }
        return p.words.count { (it.text to it.box) in before } >= p.words.size * 0.6f
    }

    /** Всё, кроме [part]: чтобы смотреть на снимке только на это место. */
    fun around(part: Box, screen: Box): List<Box> = screen.minus(listOf(part))

    /** [now]: окна, которые отдаёт система; [before]: прочитанные раньше; [rights]: какие из них ещё могут быть на экране. */
    fun build(now: List<Plane>, before: List<Plane>, rights: Set<Int>, screen: Box): Scene {
        val top = now.sortedByDescending { it.layer }
        val ids = now.mapTo(HashSet()) { it.id }
        val lost = before.filter { it.kind == Kind.APP && it.id !in ids && it.id in rights }
            .sortedWith(compareByDescending<Plane> { it.seen }.thenByDescending { it.layer })
        val front = top.firstOrNull { it.focused && it.kind != Kind.KEYBOARD }
        val through = front != null && lost.isNotEmpty() && front.kind != Kind.CAMERA && (!full(front, screen) || front.veil == true)
        val covers = ArrayList<Box>()
        val strict = ArrayList<Box>()
        val layers = ArrayList<Layer>()
        for (p in if (through) top + lost else top) {
            if (p.kind == Kind.KEYBOARD) { strict += p.box; continue }
            layers += Layer(p, covers.toList(), p.id !in ids, strict.toList())
            if (p.kind == Kind.CAMERA) strict += p.box
            covers += if (p.kind == Kind.CAMERA) listOf(p.box) else mask(p, screen)
        }
        val doubt = front?.takeIf { lost.isNotEmpty() && it.kind != Kind.CAMERA && it.kind != Kind.OWN && full(it, screen) && it.veil == null }
        return Scene(layers, doubt, lost)
    }
}

/**
 * Чтения окон вместе с тем, что закрыто панелью ([Stack.whole]). Панель появляется не разом: надписи под ней система уже
 * прячет, а самой её в списке окон ещё нет. Такое чтение выглядит полным, поэтому предыдущее помнится ещё [keepMs].
 */
class Past(private val keepMs: Long = 2_000) {
    private val rich = HashMap<Int, Pair<Plane, Long>>()

    fun read(p: Plane, old: Plane?, sight: Box, now: Long): Plane {
        rich[p.id]?.let { if (now - it.second > keepMs) rich -= p.id }
        if (old != null && sight.holds(p.box) && p.words.size < old.words.size && Stack.same(p, old)) rich.getOrPut(p.id) { old to now }
        return Stack.whole(Stack.whole(p, old, sight), rich[p.id]?.first, sight)
    }

    fun retain(ids: Set<Int>) { rich.keys.retainAll(ids) }
}
