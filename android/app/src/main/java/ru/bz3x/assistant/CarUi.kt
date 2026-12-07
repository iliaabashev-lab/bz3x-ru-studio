package ru.bz3x.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Кнопки родных экранов машины (путь B в docs/FUNCTIONS.md). Что и где нажимать, описано в carui.json: файл
 * кладёт студия после обучения на настоящей машине (формат в docs/CARUI.md). Каждое действие проверяет результат
 * на экране, поэтому «включил» Той говорит только когда видит, что включилось.
 */
class CarUi : AccessibilityService() {
    class Result(val ok: Boolean, val note: String = "")

    private val bg = Executors.newSingleThreadExecutor()
    private var lastDump = 0L
    private val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)

    override fun onServiceConnected() {
        self = this
        Journal.w("carui", "служба кнопок подключена, привязок: ${map().optJSONObject("actions")?.length() ?: 0}")
    }

    override fun onDestroy() {
        if (self === this) self = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (System.currentTimeMillis() > Prefs.learnUntil) return
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val src = e.source
                val rec = JSONObject().put("t", stamp.format(Date())).put("pkg", e.packageName?.toString()).put("cls", e.className?.toString())
                if (src != null) rec.put("node", node(src, 0))
                bg.execute { append("learn.jsonl", rec.toString()) }
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val now = System.currentTimeMillis()
                if (now - lastDump > 1500) {
                    lastDump = now
                    bg.execute { Thread.sleep(700); dump("learn") }
                }
            }
        }
    }

    // ---------- выполнение привязок ----------

    fun map(): JSONObject {
        val f = File(getExternalFilesDir(null), "carui.json")
        return try {
            JSONObject(if (f.exists()) f.readText() else assets.open("carui.json").bufferedReader().readText())
        } catch (t: Throwable) {
            Journal.w("carui", "carui.json не читается: $t")
            JSONObject()
        }
    }

    fun has(type: String, target: String, value: Double?, text: String) = keyFor(map(), type, target, value, text) != null

    private fun keyFor(m: JSONObject, type: String, target: String, value: Double?, text: String): String? {
        val acts = m.optJSONObject("actions") ?: return null
        val state = when (value) { 1.0 -> "on"; 0.0 -> "off"; else -> "" }
        val keys = listOfNotNull(
            if (text.isNotBlank()) "$type.$target.${text.lowercase()}" else null,
            if (state.isNotEmpty()) "$type.$target.$state" else null,
            "$type.$target",
            if (state.isNotEmpty()) "$type.$state" else null,
            type,
        )
        return keys.firstOrNull { acts.has(it.replace("..", ".").trimEnd('.')) }?.replace("..", ".")?.trimEnd('.')
    }

    /** Выполнить действие по привязке. Вызывается не из главного потока: шаги ждут экраны. */
    fun run(type: String, target: String, value: Double?, text: String): Result {
        val m = map()
        val key = keyFor(m, type, target, value, text) ?: return Result(false, "нет привязки")
        val steps = m.getJSONObject("actions").getJSONObject(key).optJSONArray("steps") ?: return Result(false, "пустая привязка $key")
        Journal.w("carui", "выполняю $key ($value)")
        for (i in 0 until steps.length()) {
            val s = steps.getJSONObject(i)
            val r = step(s, value)
            if (!r.ok) {
                Journal.w("carui", "$key, шаг ${i + 1}: ${r.note}")
                if (!s.optBoolean("optional")) return r
            }
        }
        return Result(true)
    }

    private fun step(s: JSONObject, value: Double?): Result {
        s.optJSONObject("unless")?.let { if (check(it)) return Result(true) }
        when {
            s.has("open") -> return open(s.getJSONObject("open"))
            s.has("click") -> {
                val n = find(s.getJSONObject("click"), 2000) ?: return Result(false, "не нашёл ${s.getJSONObject("click")}")
                return Result(click(n))
            }
            s.has("tap") -> {
                val a = s.getJSONArray("tap")
                return Result(tap(a.getDouble(0).toFloat(), a.getDouble(1).toFloat()))
            }
            s.has("swipe") -> {
                val a = s.getJSONArray("swipe")
                return Result(gesture(a.getDouble(0).toFloat(), a.getDouble(1).toFloat(), a.getDouble(2).toFloat(), a.getDouble(3).toFloat(), a.optLong(4, 300)))
            }
            s.has("adjust") -> return adjust(s.getJSONObject("adjust"), value)
            s.has("expect") -> {
                val until = System.currentTimeMillis() + s.optLong("timeout", 1500)
                while (System.currentTimeMillis() < until) {
                    if (check(s.getJSONObject("expect"))) return Result(true)
                    Thread.sleep(150)
                }
                return Result(false, "на экране не то: ${s.getJSONObject("expect")}")
            }
            s.has("wait") -> Thread.sleep(s.getLong("wait"))
            s.optBoolean("back") -> performGlobalAction(GLOBAL_ACTION_BACK)
            s.optBoolean("home") -> performGlobalAction(GLOBAL_ACTION_HOME)
        }
        return Result(true)
    }

    private fun open(o: JSONObject): Result {
        val pkg = o.optString("package")
        val intent = when {
            o.has("activity") -> Intent().setClassName(pkg, o.getString("activity"))
            o.has("action") -> Intent(o.getString("action")).apply { if (pkg.isNotEmpty()) setPackage(pkg) }
            else -> packageManager.getLaunchIntentForPackage(pkg) ?: return Result(false, "нет приложения $pkg")
        }
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            return Result(false, "не открылось: $t")
        }
        val until = System.currentTimeMillis() + o.optLong("timeout", 3000)
        while (System.currentTimeMillis() < until) {
            if (pkg.isEmpty() || roots().any { it.packageName?.toString() == pkg }) {
                Thread.sleep(o.optLong("settle", 400))
                return Result(true)
            }
            Thread.sleep(120)
        }
        return Result(false, "экран $pkg не открылся")
    }

    /** Довести число на экране до нужного: «22 градуса» кнопками плюс и минус. */
    private fun adjust(a: JSONObject, value: Double?): Result {
        val goal = value ?: return Result(false, "нет числа")
        val step = a.optDouble("step", 0.5)
        repeat(a.optInt("max", 40)) {
            val cur = find(a.getJSONObject("read"), 1500)?.let { Words.number(text(it)) } ?: return Result(false, "не читается значение")
            if (kotlin.math.abs(cur - goal) < step / 2) return Result(true)
            val btn = find(a.getJSONObject(if (cur < goal) "up" else "down"), 1000) ?: return Result(false, "нет кнопки")
            if (!click(btn)) return Result(false, "кнопка не нажалась")
            Thread.sleep(a.optLong("pause", 180))
        }
        return Result(false, "не дошло до $goal")
    }

    private fun check(sel: JSONObject): Boolean {
        val n = find(sel, 0) ?: return false
        if (sel.has("checked") && n.isChecked != sel.getBoolean("checked")) return false
        if (sel.has("selected") && n.isSelected != sel.getBoolean("selected")) return false
        if (sel.has("textRe") && !Regex(sel.getString("textRe"), RegexOption.IGNORE_CASE).containsMatchIn(text(n))) return false
        return true
    }

    private fun roots(): List<AccessibilityNodeInfo> {
        val list = windows.mapNotNull { it.root }.toMutableList()
        rootInActiveWindow?.let { r -> if (list.none { it.windowId == r.windowId }) list += r }
        return list
    }

    private fun text(n: AccessibilityNodeInfo) = (n.text ?: n.contentDescription ?: "").toString()

    private fun matches(n: AccessibilityNodeInfo, sel: JSONObject): Boolean {
        if (sel.has("id")) {
            val id = n.viewIdResourceName ?: return false
            val want = sel.getString("id")
            if (id != want && !id.endsWith(":id/$want")) return false
        }
        if (sel.has("pkg") && n.packageName?.toString() != sel.getString("pkg")) return false
        if (sel.has("text") && !(n.text?.toString() ?: "").trim().equals(sel.getString("text"), true)) return false
        if (sel.has("textHas") && !(n.text?.toString() ?: "").contains(sel.getString("textHas"), true)) return false
        if (sel.has("desc") && !(n.contentDescription?.toString() ?: "").contains(sel.getString("desc"), true)) return false
        if (sel.has("cls") && !(n.className?.toString() ?: "").endsWith(sel.getString("cls"))) return false
        return sel.has("id") || sel.has("text") || sel.has("textHas") || sel.has("desc") || sel.has("cls")
    }

    private fun find(sel: JSONObject, waitMs: Long): AccessibilityNodeInfo? {
        val until = System.currentTimeMillis() + waitMs
        val index = sel.optInt("index", 0)
        while (true) {
            val found = mutableListOf<AccessibilityNodeInfo>()
            for (r in roots()) walk(r) { if (matches(it, sel)) found += it }
            found.getOrNull(index)?.let { return it }
            if (System.currentTimeMillis() >= until) return null
            Thread.sleep(150)
        }
    }

    private fun walk(n: AccessibilityNodeInfo, f: (AccessibilityNodeInfo) -> Unit) {
        f(n)
        for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, f) }
    }

    private fun click(n: AccessibilityNodeInfo): Boolean {
        var p: AccessibilityNodeInfo? = n
        while (p != null) {
            if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            p = p.parent
        }
        // Нарисованные кнопки без доступности: нажатие пальцем по центру элемента.
        val r = Rect()
        n.getBoundsInScreen(r)
        return !r.isEmpty && tap(r.exactCenterX(), r.exactCenterY())
    }

    private fun tap(x: Float, y: Float) = gesture(x, y, x, y, 60)

    private fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        val done = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok = true; done.countDown() }
            override fun onCancelled(d: GestureDescription?) { done.countDown() }
        }, null)
        if (!sent) return false
        done.await(ms + 1500, TimeUnit.MILLISECONDS)
        Thread.sleep(150)
        return ok
    }

    // ---------- обучение: снимки экранов и нажатий ----------

    fun dump(reason: String): File? = try {
        val dir = File(getExternalFilesDir("ui"), "").apply { mkdirs() }
        val t = stamp.format(Date())
        val ws = JSONArray()
        for (w in windows) {
            val r = w.root ?: continue
            ws.put(JSONObject().put("pkg", r.packageName?.toString()).put("title", w.title?.toString()).put("type", w.type).put("layer", w.layer).put("tree", node(r, 0)))
        }
        val f = File(dir, "dump-$t.json")
        f.writeText(JSONObject().put("time", t).put("reason", reason).put("windows", ws).toString())
        shot(File(dir, "shot-$t.png"))
        f
    } catch (e: Throwable) {
        Journal.w("carui", "снимок экрана: $e")
        null
    }

    private fun shot(f: File) {
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(s: ScreenshotResult) {
                bg.execute {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace) ?: return@execute
                        val bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
                        s.hardwareBuffer.close()
                    } catch (t: Throwable) {
                        Journal.w("carui", "картинка экрана: $t")
                    }
                }
            }

            override fun onFailure(code: Int) {
                Journal.w("carui", "снимок экрана не дали: $code")
            }
        })
    }

    private fun node(n: AccessibilityNodeInfo, depth: Int): JSONObject {
        val r = Rect().also { n.getBoundsInScreen(it) }
        val o = JSONObject()
            .put("c", n.className?.toString()?.substringAfterLast('.'))
            .put("b", JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
        n.viewIdResourceName?.let { o.put("i", it) }
        n.text?.let { o.put("t", it.toString()) }
        n.contentDescription?.let { o.put("d", it.toString()) }
        if (n.isClickable) o.put("k", true)
        if (n.isCheckable) o.put("h", n.isChecked)
        if (n.isSelected) o.put("s", true)
        if (depth < 40 && n.childCount > 0) {
            val kids = JSONArray()
            for (i in 0 until n.childCount) n.getChild(i)?.let { kids.put(node(it, depth + 1)) }
            o.put("n", kids)
        }
        return o
    }

    private fun append(name: String, line: String) {
        try {
            File(getExternalFilesDir("ui"), name).appendText(line + "\n")
        } catch (_: Throwable) {
        }
    }

    companion object {
        @Volatile
        var self: CarUi? = null
    }
}
