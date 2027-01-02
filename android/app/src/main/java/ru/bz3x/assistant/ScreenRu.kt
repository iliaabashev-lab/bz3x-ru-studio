package ru.bz3x.assistant

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.RegionIterator
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.icu.text.Transliterator
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import ru.bz3x.assistant.screen.Box
import ru.bz3x.assistant.screen.Fit
import ru.bz3x.assistant.screen.Grid
import ru.bz3x.assistant.screen.Kind
import ru.bz3x.assistant.screen.Learned
import ru.bz3x.assistant.screen.Past
import ru.bz3x.assistant.screen.Plane
import ru.bz3x.assistant.screen.Stack
import ru.bz3x.assistant.screen.Style
import ru.bz3x.assistant.screen.Styles
import ru.bz3x.assistant.screen.Tint
import ru.bz3x.assistant.screen.Word
import ru.bz3x.assistant.screen.Words
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Перевод остатков: надписи, которые не перевели ни оверлеи (RRO), ни bz3xtool. Штатные приложения не меняются, поверх
 * каждой китайской надписи рисуется русская, нажатия проходят сквозь слой к настоящим кнопкам. На экране без иероглифов
 * не рисуется ничего, а китайской не остаётся ни одна надпись: цвета, кегль и жирность берутся у неё же самой.
 *
 * Здесь только работа с Android: окна, узлы, снимок, рисование. Решения лежат в пакете screen и проверяются тестами:
 * Stack (что чем закрыто), Tint (цвета), Fit (место и кегль), Styles (память вида),
 * Words (русский текст для любой надписи), Learned (перевод из облака).
 */
class ScreenRu(private val svc: CarUi, private val broken: (Throwable) -> Unit) {
    private class Label(var word: Word, val plane: Plane) {
        val role = Fit.role(word)
        /** null: вид ещё неизвестен, надпись ждёт снимка. */
        var style: Style? = null
        /** Чистое место вокруг букв по снимку, если он был. */
        var free: Box? = null
        var cell = word.box
        /** Граница с соседними надписями. */
        var room = word.box
        var patch = word.box
        var layout: StaticLayout? = null
        var x = 0f
        var y = 0f
        var covers: List<Box> = emptyList()
        var kept = false
        /** На снимке надписи нет: её закрывает шапка списка или другой элемент. */
        var hidden = false
        var tries = 0
        /** Когда надпись прочитана: снимок раньше, чем экран её нарисует, показал бы прежний экран. */
        val born = SystemClock.uptimeMillis()
        /** Перевод сейчас на экране: китайских букв под ним на снимке уже не видно. */
        var drawn = false
        /** Цвета подобраны, а не сняты: перед следующим снимком перевод на пару кадров убирается. Делается не больше двух раз. */
        var redo = false
        var redos = 0
        /** Цвета из палитры машины: своих ещё никто не видел. */
        var guess = false
        /** Нарисованный перевод уже сверен со снимком: фон вокруг тот же, место определено верно. */
        var checked = false
        /** Кегль заметно меньше китайского. */
        var tight = false
        /** Как перевод выглядел на экране. Пока он виден на снимке, китайских букв там нет. */
        var face: Tint.Face? = null
    }

    private val ui = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("screen-ru").apply {
        setUncaughtExceptionHandler { _, t -> broken(t) } // иначе ошибка перевода закрыла бы и голос
        start()
    }
    private val work = Handler(thread.looper)
    private val layer = Layer(svc, broken)
    private var added = false
    private var layerAfter = 0L
    @Volatile private var closed = false
    private var zh: Zh? = null
    private val styles = Styles()
    private val learned = Learned { System.currentTimeMillis() }
    private var tongue: Words? = null
    /** Чтение иероглифов для имён и названий: есть в самом Android. */
    private val han by lazy { try { Transliterator.getInstance("Han-Latin") } catch (t: Throwable) { Journal.w("screen", "чтение иероглифов: $t"); null } }

    // ---------- состояние потока screen-ru ----------
    private var labels: Map<String, Label> = emptyMap()
    /** Последнее чтение каждого окна: окно без новых событий заново не читается. */
    private val reads = HashMap<Int, Plane>()
    private val readAt = HashMap<Int, Long>()
    private val past = Past()
    private val bornAt = HashMap<Int, Long>() // когда окно замечено впервые
    /** С какого времени окно отвечает пустотой. */
    private val muteAt = HashMap<Int, Long>()
    /** Окна, которые ещё могут быть на экране, хотя система их не отдаёт (под диалогом). */
    private val rights = HashSet<Int>()
    private val memory = LinkedHashMap<Int, Plane>()
    private val prints = HashMap<Int, Tint.Print>()
    /** С каким содержимым окна и когда снят его отпечаток. */
    private val printed = HashMap<Int, Pair<Int, Long>>()
    /** Какие окна лежали под этим, когда система показывала его в последний раз. */
    private val below = HashMap<Int, Set<Int>>()
    /** Окна под нынешним верхним, которые сверены со снимком: «верхнее/нижнее». */
    private val proved = HashSet<String>()
    /** Отпечаток не сошёлся: перевод такого окна убран до второй сверки, по самим иероглифам. */
    private val doubted = HashSet<String>()
    /** Сколько снимков подряд прежний экран под диалогом не узнан. */
    private val strangers = HashMap<String, Int>()
    /** Во сколько раз темнеет экран под окном с таким именем: «приложение/класс». Хранится на диске. */
    private val veils = HashMap<String, Float>()
    private var veilsDirty = false
    /** То же для уже открытых окон, 0: окно во весь экран непрозрачное. */
    private val shades = HashMap<Int, Float>()
    private var shape: List<Pair<Int, Box>> = emptyList()
    private var scene: Stack.Scene? = null
    private var passes = 0L
    @Volatile private var gap = MIN_GAP
    @Volatile private var lastScan = 0L
    private var backing = false
    private var backingAt = 0L
    private var lastShot = 0L
    private val shots = ArrayDeque<Long>()
    /** Раньше этого времени снимать нельзя: экран ещё не показал кадр без перевода. */
    private var clearAt = 0L
    private var failures = 0
    private var blackShots = 0
    private var dark = true
    private var saving = false
    private var asking = false
    private val missed = HashSet<String>()
    /** Сколько раз окно не сказало, где стоят буквы: после третьего место ищется на снимке. */
    private val weak = HashMap<Int, Int>()
    /** Последняя нажатая надпись каждого вида: при следующем нажатии она могла погаснуть. */
    private val pressed = HashMap<String, String>()
    /** Снимок экрана не даётся: цвета берутся из запасной палитры. */
    private var blind = false
    private val shoot = Runnable { if (!closed) take() }
    private var shotPlanned = false

    // ---------- общее с главным потоком ----------
    private val dirty: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val names = ConcurrentHashMap<Int, String>()
    private val solid: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val scrolls = ConcurrentHashMap<Int, List<Box>>()
    private val kinds = HashMap<String, Boolean>()
    /** Экран сменился: проход и снимок, начатые до этого, уже не показываются. */
    @Volatile private var epoch = 0
    @Volatile private var recolor = false
    private var plannedAt = 0L

    private val scan = Runnable {
        synchronized(this) { plannedAt = 0L }
        if (closed) return@Runnable
        try {
            pass()
            failures = 0
        } catch (t: Throwable) {
            // Чужой экран мог исчезнуть посреди чтения. Старые надписи убираются: они могли быть от него.
            show(emptyMap())
            reads.clear()
            failures++
            if (failures == 1) Journal.w("screen", "чтение экрана: $t")
            lastScan = SystemClock.uptimeMillis()
            if (failures >= 20) {
                // Не насовсем: машина может неделями не выключаться полностью, а сбой чужого экрана проходит.
                failures = 0
                gap = PAUSE
                Journal.w("screen", "перевод экрана: пауза ${PAUSE / 1000} с после повторных ошибок")
            }
            plan(0)
        }
    }

    /** Камера заднего вида бывает и без отдельного окна: при передаче R остаётся только перевод самой камеры. */
    private val guard = object : Runnable {
        override fun run() {
            if (closed) return
            val was = backing
            val now = reversing()
            if (now && !was) { epoch++; ui.post { layer.drop { !it.camera } } }
            if (now != was) plan(0, true)
            if (now || labels.isNotEmpty()) work.postDelayed(this, GUARD_MS)
        }
    }

    init {
        work.post {
            try {
                val own = svc.assets.open("zh-ru.tsv").bufferedReader().useLines { Zh(it) }
                zh = own
                tongue = Words(own, learned) { han?.transliterate(it).orEmpty() }
                file(STYLES).takeIf { it.exists() }?.useLines { styles.load(it) }
                file(WORDS).takeIf { it.exists() }?.useLines { learned.load(it) }
                words = learned.size
                file(VEILS).takeIf { it.exists() }?.forEachLine { x -> x.split('\t').let { p -> p.getOrNull(1)?.toFloatOrNull()?.let { veils[p[0]] = it } } }
                Journal.w("screen", "перевод экрана: словарь ${zh?.size}, из облака ${learned.size}, цветов ${styles.size}, включён: ${Prefs.screenRu}")
            } catch (t: Throwable) {
                Journal.w("screen", "словарь не читается: $t")
            }
        }
        plan(500)
    }

    fun close() {
        closed = true
        work.removeCallbacksAndMessages(null)
        ui.post {
            if (added) try { manager().removeViewImmediate(layer) } catch (_: Exception) {}
            added = false
        }
        shown = 0
        misses = 0
        work.post { save() }
        thread.quitSafely()
    }

    /** Переключатель на экране Той, смена дня и ночи, пробуждение: всё читается заново. */
    fun refresh() {
        work.post {
            reads.clear()
            memory.clear()
            rights.clear()
            prints.clear()
            shades.clear()
            blind = false
            blackShots = 0
            show(emptyMap())
        }
        recolor = true
        plan(100)
    }

    // ---------- события (главный поток) ----------

    fun onEvent(e: AccessibilityEvent) {
        if (closed || !Prefs.screenRu) return
        val pkg = e.packageName?.toString().orEmpty()
        val win = e.windowId
        if (win >= 0) dirty += win
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                recolor = true
                if (Ink.camera(pkg)) {
                    epoch++
                    layer.drop { true }
                } else if (e.contentChangeTypes == 0 && win >= 0) {
                    val cls = e.className?.toString().orEmpty()
                    names[win] = "$pkg/$cls"
                    if (opaque(pkg, cls)) {
                        // Новый экран закрыл прежний целиком: его надписи уходят сразу. Под диалогом они остаются.
                        solid += win
                        epoch++
                        layer.drop { it.app && it.win != win }
                        work.post { rights.retainAll(setOf(win)); memory.keys.retainAll(rights); prints.keys.retainAll(rights); proved.clear(); doubted.clear(); strangers.clear() }
                    }
                }
                plan(0, true)
                // Экран часто доезжает анимацией: второй проход ставит надписи на окончательные места.
                work.postDelayed({ dirty += win; plan(0) }, 600)
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // Уходят только надписи внутри того, что прокручивают.
                val areas = scrolls[win]
                epoch++
                layer.drop { it.win == win && (areas.isNullOrEmpty() || areas.any { a -> a.hits(it.ink) }) }
                plan(180, later = true)
            }
            // Нажатая вкладка меняет цвет фона.
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                recolor = true
                val said = e.text.joinToString(" ")
                if (Zh.has(said)) work.post { click(win, said) }
                plan(250)
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> plan(0, true)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> plan(60)
        }
    }

    /**
     * Закрывает ли окно с таким классом весь экран. Имя обычного экрана это имя его Activity с непрозрачной темой, у
     * диалога, шторки и всплывающего меню здесь класс диалога или разметки.
     */
    private fun opaque(pkg: String, cls: String): Boolean = kinds.getOrPut("$pkg/$cls") {
        try {
            val info = svc.packageManager.getActivityInfo(android.content.ComponentName(pkg, cls), 0)
            val theme = svc.createPackageContext(pkg, 0).resources.newTheme().apply { applyStyle(info.themeResource, true) }
            val a = theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsFloating, android.R.attr.windowIsTranslucent)) // по возрастанию номеров
            try { !a.getBoolean(0, false) && !a.getBoolean(1, false) } finally { a.recycle() }
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: RuntimeException) {
            true // экран есть, но тема не читается: обычный экран непрозрачный
        }
    }

    /**
     * Проход не чаще gap: чтение большого экрана занимает десятки миллисекунд, магнитола не должна тормозить. [urgent]:
     * сменились окна, ждать нельзя. [later]: отложить уже назначенный проход, пока экран прокручивают.
     */
    private fun plan(delay: Long, urgent: Boolean = false, later: Boolean = false) {
        if (closed) return
        synchronized(this) {
            val now = SystemClock.uptimeMillis()
            val at = max(now + delay, lastScan + if (urgent) URGENT_GAP else gap)
            if (plannedAt != 0L && !later && plannedAt <= at) return
            work.removeCallbacks(scan)
            plannedAt = at
            work.postAtTime(scan, at)
        }
    }

    /**
     * Нажали вкладку. Часть приложений меняет ей только цвет букв и не сообщает, что она выбрана. Тогда эта вкладка и та,
     * что была нажата до неё, снимаются заново.
     */
    private fun click(win: Int, said: String) {
        val mine = labels.values.filter { it.plane.id == win }
        if (mine.any { it.word.active }) return
        val l = mine.firstOrNull { it.word.text == said } ?: return
        val kind = "$win|${l.word.id}|${l.word.box.h}"
        val last = pressed.put(kind, said)
        if (pressed.size > 60) pressed.clear()
        for (x in mine) if (x.word.text == said || x.word.text == last && "$win|${x.word.id}|${x.word.box.h}" == kind) { x.redo = true; x.redos = 0 }
    }

    // ---------- чтение экрана ----------

    private fun night() = svc.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_NO

    /** Передача R. Спрашивается у машины не чаще двух раз в секунду. */
    private fun reversing(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - backingAt >= GUARD_MS / 2) { backingAt = now; backing = VoiceService.self?.reversing() == true }
        return backing
    }

    @Suppress("DEPRECATION")
    private fun pass() {
        if (zh == null) return
        if (!Prefs.screenRu) { if (labels.isNotEmpty()) show(emptyMap()); return }
        val mark = epoch
        val started = SystemClock.uptimeMillis()
        passes++
        val windows = svc.windows
        val now = ArrayList<Plane>()
        val screen: Box
        var again = false
        try {
            val own = windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            val frames = own.map { frame(it) }
            // Не по окнам: под диалогом экран из списка пропадает, и самым большим оказался бы сам диалог.
            screen = display() ?: frames.map { it.box }.maxByOrNull { it.area } ?: Box(0, 0, 0, 0)
            val form = frames.map { it.id to it.box }
            if (form != shape && labels.isNotEmpty() && mark == epoch) {
                // Окна сменились: прежние надписи обрезаются по ним сразу, само чтение экрана идёт следом.
                show(arrange(frames.map { f -> (reads[f.id] ?: memory[f.id])?.moved(f) ?: f }, screen, false))
            }
            shape = form
            for ((w, f) in own.zip(frames)) {
                val old = reads[f.id]
                val fresh = dirty.remove(f.id) || old == null || old.box != f.box || started - (readAt[f.id] ?: 0) > STALE_MS
                val got = if (fresh) read(w, f, old ?: memory[f.id], Stack.sight(f, frames)) else old!!.moved(f)
                // Окно не ответило или отдало пустоту, так бывает, пока над ним открывается диалог: секунду верим прежнему
                // чтению, а в следующий проход спрашиваем снова.
                val mute = fresh && got.words.isEmpty() && got.solid.isEmpty() && got.cards.isEmpty()
                if (!mute) muteAt -= f.id
                val last = memory[f.id]?.takeIf { mute && it.words.isNotEmpty() && started - muteAt.getOrPut(f.id) { started } < MUTE_MS }
                val p = last?.moved(f) ?: got
                if (last != null) { dirty += f.id; again = true }
                if (got === f || last != null) readAt -= f.id else if (fresh) readAt[f.id] = started
                reads[f.id] = p
                if (fresh && p.words.any { !it.exact }) {
                    val n = (weak[f.id] ?: 0) + 1
                    weak[f.id] = n
                    if (n < WEAK) { dirty += f.id; again = true }
                }
                scrolls[f.id] = p.scrolls
                now += p
            }
        } finally {
            for (w in windows) w.recycle()
        }
        val ids = now.mapTo(HashSet()) { it.id }
        reads.keys.retainAll(ids)
        readAt.keys.retainAll(ids)
        muteAt.keys.retainAll(ids)
        past.retain(ids)
        bornAt.keys.retainAll(ids)
        for (id in ids) bornAt.getOrPut(id) { SystemClock.uptimeMillis() }
        scrolls.keys.retainAll(ids)
        weak.keys.retainAll(ids)
        val took = SystemClock.uptimeMillis() - started
        // Чтение экрана занимает не больше пятой части времени одного ядра.
        gap = (took * 4).coerceIn(MIN_GAP, 1000)
        lastScan = SystemClock.uptimeMillis()
        if (mark != epoch) {
            // Новый проход уже назначен тем событием, которое сменило экран.
            if (synchronized(this) { plannedAt == 0L }) plan(60)
            return
        }
        rights -= Stack.closed(now.filter { it.focused && it.kind != Kind.KEYBOARD }.maxByOrNull { it.layer }, ids, rights, below, (memory.values + now).associate { it.id to it.pkg })
        for (p in now) if (p.kind == Kind.APP) { rights += p.id; memory[p.id] = p; below[p.id] = now.filter { it.layer < p.layer }.mapTo(HashSet()) { it.id } }
        memory.keys.retainAll(rights)
        for (m in listOf(prints, printed, below)) m.keys.retainAll(rights)
        shades.keys.retainAll(ids)
        // Имя окна приходит с событием раньше, чем само окно появляется в списке, поэтому лишнее убирается не сразу.
        if (names.size > 64) { names.keys.retainAll(ids + rights); solid.retainAll(ids + rights) }
        settle(arrange(now, screen, true))
        if (again) plan(300)
        ask()
        if (styles.dirty || learned.dirty || veilsDirty || learned.waiting) later()
    }

    @Suppress("DEPRECATION")
    private fun display(): Box? {
        val d = svc.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val p = Point().also { d.getRealSize(it) }
        return if (p.x > 0 && p.y > 0) Box(0, 0, p.x, p.y) else null
    }

    /** Окно без содержимого: место, порядок и область касаний. */
    private fun frame(w: AccessibilityWindowInfo): Plane {
        val box = Rect().also { w.getBoundsInScreen(it) }.box()
        val region = Region().also { w.getRegionInScreen(it) }
        val touch = ArrayList<Box>()
        val it = RegionIterator(region)
        val r = Rect()
        while (it.next(r)) touch += r.box()
        val kind = when (w.type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> Kind.APP
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> Kind.KEYBOARD
            else -> Kind.SYSTEM
        }
        val name = names[w.id].orEmpty()
        val veil = if (w.id in solid) false else (shades[w.id] ?: veils[name])?.let { k -> k > 0f }
        return Plane(w.id, w.layer, kind, "", box, w.isFocused, touch.ifEmpty { listOf(box) }, veil = veil, seen = passes, name = name)
    }

    private class Reading(val area: Box, old: Plane?, val tired: Boolean) {
        val words = ArrayList<Word>()
        val solid = ArrayList<Box>()
        val scrolls = ArrayList<Box>()
        val cards = ArrayList<Box>()
        val path = ArrayList<Box>()
        val before = old?.words?.associateBy { key(it.box, it.text) } ?: emptyMap()
    }

    /** Узлы экрана берутся из общего запаса Android и возвращаются в него сразу, как прочитаны. */
    @Suppress("DEPRECATION")
    private fun read(w: AccessibilityWindowInfo, f: Plane, old: Plane?, sight: Box): Plane {
        val root = w.root ?: return f
        try {
            val pkg = root.packageName?.toString().orEmpty()
            val kind = if (pkg == svc.packageName) Kind.OWN else if (Ink.camera(pkg)) Kind.CAMERA else f.kind
            val r = Reading(f.box, old, (weak[f.id] ?: 0) >= WEAK)
            if (kind != Kind.OWN && kind != Kind.KEYBOARD) visit(root, null, false, r, 0)
            return past.read(Plane(f.id, f.layer, kind, pkg, f.box, f.focused, f.touch, r.cards, f.veil, r.words, r.solid, r.scrolls, f.seen, f.name), old, sight, SystemClock.uptimeMillis())
                .also { p -> trail { "окно ${f.id}: открыто $sight из ${f.box}, прочитано ${r.words.size}, было ${old?.words?.size}, стало ${p.words.size}" } }
        } finally {
            root.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun visit(n: AccessibilityNodeInfo, button: Box?, carded: Boolean, r: Reading, depth: Int) {
        if (depth > 60 || !n.isVisibleToUser) return
        val b = Rect().also { n.getBoundsInScreen(it) }.box()
        val text = n.text?.toString().orEmpty()
        val kids = n.childCount
        var press = button
        var inside = carded
        if (!b.empty && b.hits(r.area)) {
            if (!carded && b.area < r.area.area * 0.9) { r.cards += b; inside = true }
            if (kids == 0 || text.isNotEmpty()) r.solid += b
            if (n.isScrollable) r.scrolls += b
            if (n.isClickable && b.h <= r.area.h / 4) press = b
            // Строгий отбор: узел без иероглифов дальше этой строки не идёт. Поле ввода трогается, только пока в нём подсказка.
            if (text.isNotEmpty() && Zh.has(text) && !n.isPassword && (!n.isEditable || n.isShowingHintText && !n.isFocused)) word(n, text, b, press, r)?.let { r.words += it }
        }
        r.path += b
        for (i in 0 until kids) {
            val child = n.getChild(i) ?: continue
            try { visit(child, press, inside, r, depth + 1) } finally { child.recycle() }
        }
        r.path.removeAt(r.path.size - 1)
    }

    private fun word(n: AccessibilityNodeInfo, text: String, b: Box, button: Box?, r: Reading): Word? {
        val pkg = n.packageName?.toString().orEmpty()
        val id = n.viewIdResourceName.orEmpty()
        val said = tongue?.ru(pkg, text) ?: return null
        if (!said.known) miss(pkg, id, text)
        val ru = said.text
        val old = r.before[key(b, text)]
        val cls = n.className?.toString().orEmpty()
        val state = (if (n.isEnabled) Word.ON else 0) or (if (n.isSelected) Word.SELECTED else 0) or (if (n.isChecked) Word.CHECKED else 0)
        val home = r.path.lastOrNull { it.holds(b) && it.w > b.w + 8 } ?: r.path.lastOrNull()?.takeIf { it.holds(b) } ?: b
        if (old != null && (old.exact || r.tired)) return Word(text, b, old.ink, old.size, old.line, home, pkg, id, cls, state, button, ru, old.exact)
        val (ink, size, line) = measure(n, text, b)
        return Word(text, b, ink, size, line, home, pkg, id, cls, state, button, ru, line > 0f)
    }

    /** Где на самом деле стоят буквы и какого они размера: TextView отдаёт рамку каждой и свой кегль. */
    @Suppress("DEPRECATION")
    private fun measure(n: AccessibilityNodeInfo, text: String, b: Box): Triple<Box, Float, Float> {
        val can = n.availableExtraData
        var size = 0f
        if (RENDER in can && n.refreshWithExtraData(RENDER, Bundle())) size = n.extraRenderingInfo?.textSizeInPx ?: 0f
        if (PLACES in can) {
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, min(text.length, 200))
            }
            if (n.refreshWithExtraData(PLACES, args)) {
                val at = n.extras.getParcelableArray(PLACES)?.map { it as? RectF }.orEmpty()
                val seen = at.filterNotNull().filter { it.width() > 0 && it.height() > 0 }
                if (seen.isNotEmpty()) {
                    val u = RectF(seen[0]).apply { seen.forEach { union(it) } }
                    val ink = Rect().also { u.roundOut(it) }.box().cut(b)
                    val line = seen[0].height()
                    // Иероглиф квадратный: его ширина и есть кегль.
                    if (size <= 0f) size = at.withIndex().filter { (i, c) -> c != null && i < text.length && Zh.cjk(text[i]) }.maxOfOrNull { it.value!!.width() } ?: (line * 0.78f)
                    if (!ink.empty) return Triple(ink, size, line)
                }
            }
        }
        val guess = min(b.h.toFloat(), 40 * svc.resources.displayMetrics.density)
        return Triple(b, if (size > 0f) size else guess * 0.74f, 0f)
    }

    /** Надписи вне словаря пишутся в папку Той, облако переводит их потом. Звонки и сообщения не пишутся. */
    private fun miss(pkg: String, id: String, text: String) {
        if (learned.waiting) ask()
        if (missed.size >= 3000 || text.length > 200 || PRIVATE.containsMatchIn(pkg) || !missed.add(pkg + text)) return
        misses = missed.size
        try {
            File(svc.getExternalFilesDir("ui"), "untranslated.jsonl").apply { if (length() > 1_000_000) delete() }
                .appendText(JSONObject().put("pkg", pkg).put("id", id).put("t", text).toString() + "\n")
        } catch (_: Exception) {
        }
    }

    // ---------- раскладка ----------

    /** Надписи всех видимых окон по порядку окон. [whole]: содержимое прочитано, иначе только обрезаются прежние. */
    private fun arrange(now: List<Plane>, screen: Box, whole: Boolean): Map<String, Label> {
        val s = Stack.build(now, memory.values.toList(), rights, screen)
        scene = s
        val next = LinkedHashMap<String, Label>()
        for (p in if (reversing()) s.backing() else s.layers) for (w in p.plane.words) {
            if (p.strict.any { it.hits(w.ink) } || w.ink.h < 8 || w.ink.w < 8 || w.ink.h < w.line * 0.6f) continue
            if (w.ink.seen(p.covers) < 0.05f) continue
            val key = "${p.plane.id}|${w.state}|${w.ru}|" + key(w.box, w.text)
            val l = labels[key]?.takeIf { it.word.exact || !w.exact || !whole } ?: if (whole) make(w, p.plane) else continue
            l.covers = p.covers.filter { it.hits(l.patch) }
            l.kept = p.kept
            next[key] = l
        }
        return next
    }

    private fun make(w: Word, p: Plane): Label {
        val l = Label(w, p)
        // Где стоят буквы, неизвестно: сначала снимок, иначе подложка закрыла бы элемент целиком.
        if (w.exact) l.style = styles.find(w, night())
        fit(l)
        return l
    }

    private fun fit(l: Label) {
        val w = l.word
        val place = Fit.place(w, l.plane.solid, l.plane.words, l.plane.box, l.style?.padL ?: 0, l.style?.padR ?: 0)
        val cell = Fit.cell(place, w.ink, l.free).let { if (l.plane.kind == Kind.CAMERA && w.button == null) Fit.near(it, w.ink) else it }
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
        paint.typeface = if (l.style?.bold == true) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val full = w.size.coerceIn(12f, 160f)
        val least = max(full * 0.52f, 12f)
        val align = when (place.side) {
            Fit.Side.START -> Layout.Alignment.ALIGN_NORMAL
            Fit.Side.CENTER -> Layout.Alignment.ALIGN_CENTER
            Fit.Side.END -> Layout.Alignment.ALIGN_OPPOSITE
        }
        // Надпись в несколько строк остаётся такой, однострочная переносится не больше чем на три.
        val most = if (w.line > 0 && w.ink.h > w.line * 1.6f) 12 else 3
        val rows = (cell.h * 1.04f / (least * 1.17f)).toInt().coerceIn(1, most)
        var text = w.ru
        fun parts() = text.split(' ', '\n', '-')
        fun best() = Fit.best(full, least, rows) { size, n ->
            paint.textSize = size
            val one = paint.fontMetrics.let { it.descent - it.ascent }
            if (one * n > cell.h * 1.04f && n > 1 || one > cell.h * 1.3f) false
            else if (n == 1) '\n' !in text && paint.measureText(text) <= cell.w
            else parts().all { paint.measureText(it) <= cell.w } && build(text, paint, cell.w, align, 99).let { it.lineCount <= n && it.height <= cell.h * 1.04f }
        }
        var pick = best()
        if (pick.cut || pick.size < full * 0.8f) Fit.short(text)?.let { text = it; pick = best() }
        l.tight = pick.cut || pick.size < full * 0.86f || pick.rows > 1
        paint.textSize = pick.size
        // Слово длиннее места даже самым мелким шрифтом: многоточие в одной строке, а не разорванное слово.
        val lines = if (pick.cut && parts().any { paint.measureText(it) > cell.w }) 1 else pick.rows
        val made = build(text, paint, max(cell.w, 1), align, lines)
        var tl = Float.MAX_VALUE
        var tr = 0f
        for (i in 0 until made.lineCount) { tl = min(tl, made.getLineLeft(i)); tr = max(tr, made.getLineRight(i)) }
        l.cell = cell
        l.room = place.room
        l.layout = made
        l.x = cell.l.toFloat()
        l.y = w.ink.cy - made.height / 2f
        l.patch = Box((l.x + tl).toInt(), l.y.toInt(), (l.x + tr).toInt() + 1, (l.y + made.height).toInt() + 1).cut(cell).join(w.ink).grow(2, 1).cut(place.room)
    }

    private fun build(t: String, p: TextPaint, width: Int, a: Layout.Alignment, rows: Int) =
        StaticLayout.Builder.obtain(t, 0, t.length, TextPaint(p), width).setAlignment(a).setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED).setMaxLines(rows).setEllipsize(TextUtils.TruncateAt.END).build()

    // ---------- показ ----------

    /** Что делать с надписями прохода: показать сразу, подождать снимок или обойтись палитрой. */
    private fun settle(next: Map<String, Label>) {
        val now = SystemClock.uptimeMillis()
        // Android 11 даёт снимок экрана не чаще раза в секунду.
        // Надписи меняются без конца (счётчик, таймер): снимки идут реже.
        val busy = shots.size >= SHOTS && now - shots.first() < 30_000
        val wait = max(0L, lastShot + (if (busy) BUSY_GAP else SHOT_GAP) - now)
        // Под диалогом показалась надпись, которую раньше закрывала панель: её цвета берёт ближайший снимок.
        val bare = next.values.filter { it.kept && it.style == null && vouched(it.plane) }
        bare.filter { blind || wait > PATIENCE || it.tries >= 2 }.forEach(::provisional)
        val unknown = next.values.filter { !it.kept && it.style?.sure != true && !it.drawn && it.tries < TRIES }
        // Ждать недолго: надпись сразу появляется в своих цветах. Снимок не скоро: пока цвета палитры машины, потом свои.
        // Если неизвестно и то, где стоят буквы, снимка ждут всегда: подложка без него закрыла бы кнопку целиком.
        if (blind || wait > PATIENCE) unknown.filter { it.style == null && it.face == null && (blind || it.word.exact || it.word.ink != it.word.box) }.forEach(::provisional)
        next.values.filter { it.style == null && it.tries >= TRIES }.forEach(::provisional)
        show(next)
        trail { "окна " + scene?.layers.orEmpty().joinToString(" ") { "${it.plane.id}${if (it.kept) "*" else ""}:${it.plane.words.size}" } + ", показано ${next.values.count { it.drawn }}, ждут: " +
            next.values.filter { !it.drawn }.joinToString { "${it.word.ru}[${if (it.style == null) "нет цвета" else if (it.hidden) "закрыта" else "спорная"} ${it.tries}]" } }
        for (l in scene?.layers.orEmpty()) if (l.kept && !vouched(l.plane)) trail {
            val id = l.plane.id
            "окно $id ждёт сверки: отпечаток ${if (prints[id] == null) "не снят" else if (fresh(l.plane)) "годен" else "от другого содержимого"}${if (pair(id) in doubted) ", не сошёлся" else ""}"
        }
        val s = scene
        val check = s != null && (s.doubt != null || s.layers.any { it.kept && pair(it.plane.id) !in proved })
        val need = unknown.isNotEmpty() || check || recolor && next.isNotEmpty() || next.values.any { it.hidden && it.tries < TRIES || it.drawn && (if (it.kept) it.guess && it.redo else it.redo || !it.checked) } || bare.any { it.style == null } || contested(next.values).isNotEmpty()
        if (need && !blind) shot(max(wait, if (unknown.isNotEmpty() && !check) unknown.maxOf { it.born } + READY_MS - now else SETTLE_MS))
        if (need || blind || shotPlanned || s == null) return
        // Цвета известны, но страница новая: нужен её отпечаток, иначе под диалогом её было бы не узнать.
        val stale = s.layers.filter { !it.kept && it.plane.kind == Kind.APP && it.plane.words.isNotEmpty() && !fresh(it.plane) }
        if (stale.isNotEmpty()) shot(max(max(wait, SETTLE_MS), stale.minOf { printed[it.plane.id]?.second ?: 0L } + PRINT_GAP - now))
    }

    /** Подробный журнал для разбора: adb shell setprop log.tag.ToyScreen DEBUG, потом adb logcat -s ToyScreen. */
    private inline fun trail(text: () -> String) { if (Log.isLoggable("ToyScreen", Log.DEBUG)) Log.d("ToyScreen", text()) }

    /** Содержимое окна одним числом. Порядок надписей не важен: под панелью он другой, а экран тот же. */
    private fun sign(p: Plane) = p.words.fold(p.words.size) { h, w -> h + w.text.hashCode() * 31 + w.box.hashCode() }

    /** Отпечаток окна снят с нынешнего содержимого. */
    private fun fresh(p: Plane) = printed[p.id]?.first == sign(p)

    /** Можно ли показывать перевод окна, которое система уже не отдаёт: оно то же самое и всё ещё видно. */
    private fun vouched(p: Plane) = pair(p.id).let { it !in doubted && (it in proved || prints[p.id] != null && fresh(p)) }

    private fun front(s: Stack.Scene?) = s?.layers?.firstOrNull { it.plane.focused }?.plane

    private fun pair(back: Int) = "${front(scene)?.id}/$back"

    /** Надписи, которые стоят одна на другой: строка списка под шапкой. Какая видна, покажет только снимок. */
    private fun contested(all: Collection<Label>) = all.filter { a -> a.tries == 0 && !a.drawn && !blind && all.any { it !== a && !it.hidden && it.word.ink.hits(a.word.ink) } }

    /** Вид, пока свой ещё не снят: плашка камеры или цвета из ресурсов машины. У соседних надписей ничего не занимается. */
    private fun provisional(l: Label) {
        val w = l.word
        l.redo = !blind && l.redos < 2
        l.guess = true
        l.checked = false
        l.style = if (l.plane.kind == Kind.CAMERA) Tint.CHIP.copy(sure = false) else Tint.fallback(l.role, dark, scene?.layers?.any { it.plane.box.area > l.plane.box.area * 1.2 } == true, w.active, w.on)
    }

    /** [shown]: позвать, когда кадр с этими надписями отдан на экран. */
    private fun show(next: Map<String, Label>, done: Runnable? = null) {
        val before = labels
        labels = next
        val unsure = contested(next.values).toSet()
        val k = veil()
        val list = ArrayList<Drawn>()
        val known = HashMap<Int, Boolean>()
        val ready = next.values.filter { it.style != null && it.layout != null && !it.hidden && it !in unsure && (!it.kept || known.getOrPut(it.plane.id) { vouched(it.plane) }) }
        // Две надписи одного окна на одном месте: остаётся верхняя.
        val spare = ready.groupBy { it.plane.id }.values.flatMapTo(HashSet()) { same -> Fit.spare(same.map { it.word.ink }).map { same[it] } }
        for (l in next.values) l.drawn = false
        // Надписи идут от верхнего окна к нижнему: перевод заднего обрезается и по окнам перед ним, и по их переводам.
        val upper = ArrayList<Box>()
        val own = ArrayList<Box>()
        var window = -1
        for (l in ready) {
            if (l in spare) continue
            l.drawn = true
            if (l.plane.id != window) { upper += own; own.clear(); window = l.plane.id }
            own += l.patch
            val s = l.style!!
            val dim = if (l.kept) k else 1f
            list += Drawn(
                l.plane.id, l.plane.kind == Kind.APP, l.plane.kind == Kind.CAMERA, l.word.ink, l.patch, l.cell.grow(2, 1).cut(l.room), l.covers + upper.filter { it.hits(l.patch) }, Tint.dim(s.bg, dim), Tint.dim(s.bg2, dim), s.down,
                // Скругление нужно, только если подложка доходит до угла самой кнопки.
                if (l.word.button?.let { b -> !b.grow(-s.radius / 3).holds(l.patch) } == true) s.radius.toFloat() else 2f, Tint.dim(s.fg, dim), l.layout!!, l.x, l.y,
            )
        }
        shown = list.size
        if (before.isEmpty() && next.isNotEmpty()) { work.removeCallbacks(guard); work.postDelayed(guard, GUARD_MS) }
        val mark = epoch
        ui.post {
            if (closed || mark != epoch) return@post
            if (!added && list.isNotEmpty() && SystemClock.uptimeMillis() >= layerAfter) {
                try {
                    manager().addView(layer, layer.params())
                    added = true
                } catch (t: Throwable) {
                    Journal.w("screen", "слой перевода не открылся: $t")
                    layerAfter = SystemClock.uptimeMillis() + PAUSE
                    return@post
                }
            }
            if (done != null && added) layer.viewTreeObserver.registerFrameCommitCallback(done)
            layer.items = list
        }
    }

    /** Затемнение заднего экрана под нынешним диалогом: сверенное раньше или обычное для Android. */
    private fun veil(): Float {
        val front = front(scene) ?: return 1f
        return (shades[front.id] ?: veils[front.name])?.takeIf { it > 0f } ?: if ("Popup" in front.name) 1f else 0.4f
    }

    private fun manager() = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    // ---------- снимок и цвета ----------

    private fun shot(delay: Long) {
        if (shotPlanned) work.removeCallbacks(shoot)
        shotPlanned = true
        work.postDelayed(shoot, max(delay, clearAt - SystemClock.uptimeMillis()))
    }

    private fun take() {
        shotPlanned = false
        if (labels.isEmpty() && scene?.doubt == null) return
        // Под нарисованным переводом букв не видно: на один снимок он убирается, на экране это несколько кадров.
        val again = labels.values.filter { it.redo && it.drawn && (if (it.kept) it.guess else it.face != null) }
        if (again.isNotEmpty()) {
            for (l in again) { l.redo = false; l.redos++; l.style = null; l.free = null; l.tries = 0; l.drawn = false }
            clearAt = SystemClock.uptimeMillis() + LATE_MS
            show(labels) { work.post { if (shotPlanned && !closed) { clearAt = SystemClock.uptimeMillis() + CLEAR_MS; shot(0) } } }
            shot(0)
            return
        }
        lastShot = SystemClock.uptimeMillis()
        shots.addLast(lastShot)
        while (shots.size > SHOTS) shots.removeFirst()
        recolor = false
        val mark = epoch
        val drawn = labels.values.filter { it.drawn }.toSet()
        svc.takeScreenshot(Display.DEFAULT_DISPLAY, { work.post(it) }, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(s: AccessibilityService.ScreenshotResult) {
                val buffer = s.hardwareBuffer
                var bmp: Bitmap? = null
                var same = true
                try {
                    val hw = Bitmap.wrapHardwareBuffer(buffer, s.colorSpace)
                    bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    // Окно открылось, пока снимок делался: его точки нельзя принять за прежний экран.
                    same = mark == epoch && shape == form()
                    if (bmp != null && same && !closed) study(bmp, drawn)
                } catch (t: Throwable) {
                    Journal.w("screen", "цвета экрана: $t")
                } finally {
                    bmp?.recycle()
                    buffer.close()
                }
                if (closed) return
                // Пока снимок делался, экран сменился: цвета подхватит новый проход.
                if (mark != epoch || !same) plan(0) else settle(labels)
            }

            override fun onFailure(code: Int) {
                if (closed) return
                if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) { plan(300); return }
                blind = true
                settle(labels)
            }
        })
    }

    /** Какие окна стоят на экране прямо сейчас. */
    private fun form(): List<Pair<Int, Box>> {
        val windows = svc.windows
        try {
            return windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }.map { frame(it) }.map { it.id to it.box }
        } finally {
            for (w in windows) w.recycle()
        }
    }

    private fun study(bmp: Bitmap, drawn: Set<Label>) {
        blind = false
        val at = { x: Int, y: Int -> if (x in 0 until bmp.width && y in 0 until bmp.height) bmp.getPixel(x, y) else 0 }
        val patches = drawn.map { it.patch }
        val s = scene ?: return
        under(bmp, s, drawn, at)
        var black = 0
        var looked = 0
        for (l in labels.values) {
            if (l.kept) continue
            if (l in drawn) { verify(bmp, l); continue }
            if (l.style?.sure == true && !l.hidden && l.tries > 0) continue
            looked++
            if (!sample(bmp, l, patches)) black++
        }
        // Защищённый экран на снимке целиком чёрный, по нему о надписях судить нельзя: цвета берутся из палитры.
        blackShots = if (looked > 0 && black == looked) blackShots + 1 else 0
        if (blackShots >= 2) for (l in labels.values) if (l.hidden) { l.hidden = false; l.tries = TRIES; provisional(l) }
        for (p in s.layers) {
            if (p.kept || p.plane.kind != Kind.APP) continue
            val print = Tint.print(p.plane.box, p.covers + patches, at)
            printed[p.plane.id] = sign(p.plane) to SystemClock.uptimeMillis()
            if (print == null) { prints -= p.plane.id; continue }
            prints[p.plane.id] = print
            if (print.c.size > print.marks) dark = Tint.ratio(print.c.last(), Tint.WHITE) > 4.5
        }
    }

    /**
     * Затемнение под только что открытым окном ещё нарастает, а следующий снимок система даст через секунду. Берётся то, до
     * которого оно дойдёт, иначе надписи позади всю эту секунду светлее фона. Второй снимок проверяет.
     */
    private fun ripe(front: Plane, k: Float): Float {
        val age = SystemClock.uptimeMillis() - (bornAt[front.id] ?: 0L)
        val full = veil()
        if (age > FADE_MS || k > 0.985f || k <= full + 0.03f) return k
        work.postDelayed({ recolor = true; plan(0) }, FADE_MS)
        return full
    }

    /** Какие из прежних экранов ещё видны под верхним окном и насколько они затемнены. */
    private fun under(bmp: Bitmap, s: Stack.Scene, drawn: Set<Label>, at: (Int, Int) -> Int) {
        val front = front(s) ?: return
        if (s.doubt != null) {
            val back = s.lost.firstOrNull() ?: return
            // Непрозрачное окно запоминается только до закрытия: снимок мог попасть на середину анимации.
            shade(front, trace(bmp, back, front.cards, drawn, at) ?: 0f)
            plan(0, true)
            return
        }
        val kept = s.layers.filter { it.kept }
        for ((n, l) in kept.withIndex()) {
            val id = l.plane.id
            val k = trace(bmp, l.plane, l.covers, drawn, at)?.let { ripe(front, it) }
            // На месте этого окна уже видны надписи того, что было под ним: его закрыли.
            val gone = k == null && pair(id) !in proved && kept.getOrNull(n + 1)?.let { b ->
                glyphs(bmp, b.plane, l.covers + Stack.around(l.plane.box, Box(0, 0, bmp.width, bmp.height)), drawn) != null
            } == true
            trail { "под окном ${front.id} окно $id: ${if (k != null) "узнано, затемнение $k" else if (gone) "закрыто" else "не узнано, раз ${(strangers[pair(id)] ?: 0) + 1}"}" }
            when {
                k != null -> { shade(front, k); proved += pair(id); doubted -= pair(id); strangers -= pair(id) }
                // Перевод на экране, и отпечаток не сошёлся. Он убирается, следующий снимок ищет под ним иероглифы.
                doubted.add(pair(id)) && drawn.any { it.plane.id == id } -> proved -= pair(id)
                // Диалог ещё выезжает или темнеет: один неудачный снимок ничего не значит, перевод пока не рисуется.
                !gone && strangers.merge(pair(id), 1, Int::plus)!! < STRANGE -> {}
                // Под окном уже другой экран: прежние надписи к нему не относятся.
                else -> {
                    Journal.w("screen", "под окном ${front.name.ifEmpty { front.pkg }} ${if (gone) "этого окна уже нет" else "другой экран"}, прежний перевод забыт: надписей ${l.plane.words.size}, отпечаток ${if (prints[id] == null) "не снят" else if (fresh(l.plane)) "не сошёлся" else "устарел"}")
                    rights -= id; memory -= id; plan(0, true)
                }
            }
        }
    }

    private fun shade(front: Plane, k: Float) {
        shades[front.id] = k
        if (k > 0f && front.name.isNotEmpty() && veils[front.name] != k) { veils[front.name] = k; veilsDirty = true }
    }

    /** Во сколько раз затемнён прежний экран [back]; null, если его под [covers] больше нет. */
    private fun trace(bmp: Bitmap, back: Plane, covers: List<Box>, drawn: Set<Label>, at: (Int, Int) -> Int): Float? {
        val patches = drawn.map { it.patch }
        val k = if (fresh(back) && pair(back.id) !in doubted) prints[back.id]?.let { Tint.through(it, patches + covers, at) } else null
        // Экран узнан. Снять осталось только надписи, которые раньше были чем-то закрыты: их цвета ещё неизвестны.
        if (k != null) { if (labels.values.any { it.plane.id == back.id && it.style?.sure != true && !it.drawn }) glyphs(bmp, back, covers, drawn, k); return k }
        return glyphs(bmp, back, covers, drawn)
    }

    /** То же по самим иероглифам на своих местах. [known]: затемнение уже известно, нужны только цвета новых надписей. */
    private fun glyphs(bmp: Bitmap, back: Plane, covers: List<Box>, drawn: Set<Label>, known: Float? = null): Float? {
        val patches = drawn.map { it.patch }
        val own = labels.values.filter { it.plane.id == back.id }.associateBy { key(it.word.box, it.word.text) }
        class Spot(val label: Label?, val word: Word, val grid: Grid, val style: Style?) {
            fun look(k: Float) = Tint.look(grid.light(k), word, word.ink, emptyList())
        }
        val seen = ArrayList<Spot>()
        for (w in back.words) {
            val l = own[key(w.box, w.text)]
            if (known != null && (l == null || l.drawn || l.style?.sure == true)) continue
            if (known != null) l!!.tries++
            val word = l?.word ?: w
            if (!word.exact && word.ink == word.box || word.ink.seen(covers + patches) < 0.95f) continue
            val g = crop(bmp, word.ink.grow(6)) ?: continue
            seen += Spot(l, word, g, l?.style ?: styles.find(word, night()))
            if (seen.size >= (if (known != null) 60 else 24)) break
        }
        val k = known ?: Tint.under(seen.map { it.look(1f) to it.style }, veil()) ?: return null
        // Цвета остальных берутся прямо отсюда: после затемнения получится ровно то, что на снимке.
        for (s in seen) {
            val l = s.label ?: continue
            if (s.style?.sure == true) continue
            val look = s.look(k)?.takeIf { it.seen } ?: continue
            l.style = look.style.copy(padL = 0, padR = 0, sure = false)
            l.redo = true
            l.guess = false
            fit(l)
        }
        return k
    }

    private fun crop(bmp: Bitmap, area: Box): Grid? {
        val a = area.cut(Box(0, 0, bmp.width, bmp.height))
        if (a.empty) return null
        val px = IntArray(a.w * a.h)
        bmp.getPixels(px, 0, a.w, a.l, a.t, a.w, a.h)
        return Grid(a.l, a.t, a.w, a.h, px)
    }

    /** Цвета китайской надписи, пока она ещё не закрыта. false: снимок на этом месте пустой. */
    private fun sample(bmp: Bitmap, l: Label, patches: List<Box>): Boolean {
        l.tries++
        if (l.face?.let { f -> Tint.still(f) { x, y -> if (x in 0 until bmp.width && y in 0 until bmp.height) bmp.getPixel(x, y) else 0 } } == true) return true
        var w = l.word
        if (!w.exact && w.ink == w.box) {
            val near = crop(bmp, w.box) ?: return true
            val ink = Tint.glyphs(near, w.box, l.covers + patches) ?: return true
            w = w.at(ink, Fit.size(w.text, ink))
            l.word = w
        }
        val cell = Fit.place(w, l.plane.solid, l.plane.words, l.plane.box).cell
        val g = crop(bmp, cell.join(w.button?.takeIf { it.area < cell.area * 12 } ?: cell).grow(6)) ?: return true
        val taken = (l.covers + patches).filter { it.hits(cell) }
        if (w.ink.seen(taken) < 0.6f) return true
        val look = Tint.look(g, w, cell, taken) ?: return true
        l.hidden = !look.seen
        if (l.hidden) return look.most > 0
        // Поверх живой картинки цвета фона нет: сейчас там одно, через секунду другое.
        val film = l.plane.kind == Kind.CAMERA && !look.style.sure
        l.style = if (film) Tint.CHIP else look.style
        l.free = look.free
        l.redo = false
        l.guess = false
        l.checked = false
        l.face = null
        fit(l)
        if (film) { l.checked = true; return true }
        if (w.button == null || look.style.bg != look.style.bg2) l.style = Tint.ends(g, look.style, l.patch, w.ink, taken)
        return true
    }

    /** Надпись уже закрыта переводом: виден только фон вокруг. Сменился он, меняются подложка и буквы. */
    private fun verify(bmp: Bitmap, l: Label) {
        val s = l.style ?: return
        val first = !l.checked
        l.checked = true
        if (s == Tint.CHIP) return
        if (l.covers.any { it.hits(l.patch.grow(4)) }) return
        val cell = Fit.place(l.word, l.plane.solid, l.plane.words, l.plane.box).cell
        val g = crop(bmp, (if (l.tight) l.patch.join(cell) else l.patch).grow(6)) ?: return
        l.face = Tint.face(g, l.patch, s)
        val within = (l.word.button ?: l.word.home).join(l.patch)
        if (Tint.match(g, l.patch, within, s) >= 0.3f) {
            // Запоминается только сверенное: снимок мог застать экран посреди смены.
            if (first && s.sure) styles.learn(l.word, night(), s)
            if (first && l.tight && l.redos < 2 && Tint.wider(g, l.patch, cell, s)) l.redo = true
            return
        }
        val (bg, share) = Tint.ring(g, l.patch, within) ?: return
        val twin = if (share >= 0.45f) styles.again(l.word, night(), bg) else null
        // Цвет букв на новом фоне неизвестен: до следующего снимка подбирается читаемый, потом снимается настоящий.
        if (share >= 0.45f) { l.style = Tint.recolor(s, bg, twin); l.face = null }
        if (twin != null) styles.learn(l.word, night(), l.style!!) else l.redo = l.redos < 2
    }

    // ---------- облако и диск ----------

    /** Надписи вне словаря переводит облако: порциями, по Wi-Fi и только пока Той молчит. */
    private fun ask() {
        if (asking || closed) return
        val voice = VoiceService.self
        if (voice == null || !voice.quiet()) return
        val batch = learned.batch()
        if (batch.isEmpty()) return
        asking = true
        Thread({
            val got = voice.translate(batch)
            if (closed) return@Thread
            work.post {
                asking = false
                if (got.texts == null) learned.failed(got.retryS) else {
                    val n = learned.accept(batch, got.texts)
                    words = learned.size
                    Journal.w("screen", "перевод из облака: $n из ${batch.size}")
                    if (n > 0) { reads.clear(); plan(0) }
                }
                later()
            }
        }, "toy-words").start()
    }

    private fun later() {
        if (saving || closed) return
        saving = true
        work.postDelayed({ saving = false; save(); ask(); if (learned.waiting) later() }, SAVE_MS)
    }

    private fun save() {
        fun put(name: String, text: String) {
            try {
                val tmp = File(svc.filesDir, "$name.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file(name))) tmp.delete()
            } catch (e: Exception) {
                Journal.w("screen", "$name не записан: $e")
            }
        }
        if (styles.dirty) put(STYLES, styles.dump())
        if (learned.dirty) put(WORDS, learned.dump())
        if (veilsDirty) { veilsDirty = false; put(VEILS, veils.entries.joinToString("\n") { "${it.key}\t${it.value}" }) }
    }

    private fun file(name: String) = File(svc.filesDir, name)

    // ---------- рисование ----------

    /** Готовая к рисованию надпись: [clip] жёсткая рамка, [holes] то, что лежит поверх неё. */
    private data class Drawn(
        val win: Int, val app: Boolean, val camera: Boolean, val ink: Box, val patch: Box, val clip: Box, val holes: List<Box>, val bg: Int, val bg2: Int, val down: Boolean,
        val radius: Float, val fg: Int, val layout: StaticLayout, val x: Float, val y: Float,
    ) {
        val rect = RectF(patch.l.toFloat(), patch.t.toFloat(), patch.r.toFloat(), patch.b.toFloat())
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bg
            if (bg2 != bg) shader = LinearGradient(rect.left, rect.top, if (down) rect.left else rect.right, if (down) rect.bottom else rect.top, bg, bg2, Shader.TileMode.CLAMP)
        }
    }

    /** Слой поверх экрана: нажатия проходят сквозь него, для спецвозможностей он невидим. */
    private class Layer(ctx: Context, private val broken: (Throwable) -> Unit) : View(ctx) {
        var items: List<Drawn> = emptyList()
            set(v) {
                if (field == v) return
                field = v
                invalidate()
            }
        private val at = IntArray(2)

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        fun drop(gone: (Drawn) -> Boolean) {
            if (items.isNotEmpty()) items = items.filterNot(gone)
        }

        fun params() = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = "Той: перевод экрана"
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        private inline fun Canvas.inside(d: Drawn, draw: () -> Unit) {
            val s = save()
            clipRect(d.clip.l, d.clip.t, d.clip.r, d.clip.b)
            for (h in d.holes) clipOutRect(h.l, h.t, h.r, h.b)
            draw()
            restoreToCount(s)
        }

        override fun onDraw(c: Canvas) {
            if (items.isEmpty()) return
            val saved = c.save()
            try { paint(c) } catch (t: Throwable) { c.restoreToCount(saved); items = emptyList(); broken(t) }
        }

        private fun paint(c: Canvas) {
            getLocationOnScreen(at)
            c.translate(-at[0].toFloat(), -at[1].toFloat())
            // Сначала все подложки, потом тексты: подложка соседа не закрывает готовую надпись.
            for (d in items) c.inside(d) { c.drawRoundRect(d.rect, d.radius, d.radius, d.fill) }
            for (d in items) c.inside(d) {
                d.layout.paint.color = d.fg
                c.translate(d.x, d.y)
                d.layout.draw(c)
            }
        }
    }

    companion object {
        /** Для StatusReceiver: сколько надписей закрыто сейчас и сколько встретилось без перевода. */
        @Volatile var shown = 0
            private set
        @Volatile var misses = 0
            private set
        /** Сколько надписей перевело облако за всё время. */
        @Volatile var words = 0
            private set
        private const val RENDER = AccessibilityNodeInfo.EXTRA_DATA_RENDERING_INFO_KEY
        private const val PLACES = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
        private const val STYLES = "screen_styles.tsv"
        private const val WORDS = "screen_words.tsv"
        private const val FADE_MS = 600L
        private const val VEILS = "screen_veils.tsv"
        private const val TRIES = 4
        private const val WEAK = 3
        private const val STRANGE = 4
        /** Снимок ради одного отпечатка делается не чаще. */
        private const val PRINT_GAP = 3000L
        /** После того как кадр без перевода нарисован, экрану нужно ещё несколько кадров, чтобы его показать. */
        private const val CLEAR_MS = 70L
        /** Система не сообщила о кадре: снимок делается без её ответа. */
        private const val LATE_MS = 600L
        /** Больше стольких снимков за полминуты не бывает, дальше они идут раз в две секунды. */
        private const val SHOTS = 20
        private const val BUSY_GAP = 2_000L
        /** За это время новая надпись успевает появиться на экране. */
        private const val READY_MS = 180L
        private const val PAUSE = 30_000L
        private const val MIN_GAP = 120L
        private const val URGENT_GAP = 40L
        private const val STALE_MS = 5_000L
        private const val MUTE_MS = 1_500L
        private const val SHOT_GAP = 1_050L
        private const val PATIENCE = 400L
        private const val SETTLE_MS = 250L
        private const val GUARD_MS = 1_000L
        private const val SAVE_MS = 20_000L
        private val PRIVATE = Regex("dialer|call|contact|messag|sms|wechat|wwecom", RegexOption.IGNORE_CASE)

        private fun Rect.box() = Box(left, top, right, bottom)
        private fun key(b: Box, text: String) = "${b.l},${b.t},${b.r},${b.b}|$text"
    }
}
