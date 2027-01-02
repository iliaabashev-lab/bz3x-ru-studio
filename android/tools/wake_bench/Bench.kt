import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import ru.bz3x.assistant.voice.Dsp
import ru.bz3x.assistant.voice.ExactEar
import ru.bz3x.assistant.voice.Found
import ru.bz3x.assistant.voice.HighPass
import ru.bz3x.assistant.voice.PcmRing
import ru.bz3x.assistant.voice.Resampler
import ru.bz3x.assistant.voice.SteadyAgc
import ru.bz3x.assistant.voice.WakeEar
import ru.bz3x.assistant.voice.WakeWord
import java.io.File
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.system.exitProcess

/**
 * Слово «Той» на настоящих моделях приложения: тот же код слуха, что в машине (WakeEar, ExactEar, WakeWord, обработка звука),
 * синтезированные голоса, шум дороги и часы живой русской речи. Считает пропуски и ложные срабатывания.
 * java BenchKt <папка models> <папка голосов> <речь.s16 или -> <отчёт>
 */
const val MIC = 0.03f        // громкость речи на входе, как у микрофона в потолке
val out = StringBuilder()
@Synchronized fun say(s: String) { println(s); out.appendLine(s) }

/** [text]: команда, разобранная с места имени до конца записи; как в машине после срабатывания. */
class Hit(val at: Float, val now: Float, val rest: String, val heard: String, val sure: Boolean, val from: Long)

fun db(x: Double) = 10.0.pow(x / 20).toFloat()

/** Шум дороги: низкий гул и широкий шелест шин. */
fun road(n: Int, level: Float, seed: Long): FloatArray {
    val r = Random(seed); var low = 0.0; var mid = 0.0
    val x = FloatArray(n) { val w = r.nextGaussian(); low += (w - low) * 0.02; mid += (w - mid) * 0.25; (low * 6 + mid).toFloat() }
    val k = level / Dsp.rms(x); for (i in x.indices) x[i] *= k
    return x
}

fun level(x: FloatArray, to: Float): FloatArray {
    // Громкость по громким кадрам: паузы не в счёт.
    val loud = (0 until x.size / 320).map { Dsp.rms(x.copyOfRange(it * 320, it * 320 + 320)) }.sortedDescending()
    val k = to / maxOf(1e-5f, loud.take(maxOf(1, loud.size / 2)).average().toFloat())
    return FloatArray(x.size) { x[it] * k }
}

/** Путь звука как в MicEngine: фильтр гула, громкость, порции по 30 мс. После срабатывания слух молчит 3 с, как в разговоре. */
fun listen(ear: WakeEar, exact: ExactEar, x: FloatArray): List<Hit> {
    val hp = HighPass(); val agc = SteadyAgc(); val ring = PcmRing(12f); val hits = ArrayList<Hit>()
    ear.drop()
    var deaf = 0L
    for (i in 0 until x.size / 480) {
        val v = x.copyOfRange(i * 480, i * 480 + 480)
        hp.process(v); ring.add(v); agc.process(v)
        if (ring.total < deaf) continue
        val f = ear.hear(v, ring.total) ?: continue
        val heard = ArrayList<String>()
        val d = WakeWord.check(f) { lead -> exact.text(Dsp.even(ring.since(f.at - (lead * Dsp.RATE).toLong()))).also { heard += it } }
        ear.answer(d)
        hits += Hit(f.at.toFloat() / Dsp.RATE, ring.total.toFloat() / Dsp.RATE, (if (f.sure) "той " else "похоже ") + (if (f.whole) "целиком " else "") + "+" + f.rest, heard.joinToString(" / "), d == WakeWord.Verdict.YES, f.at - Dsp.RATE / 4)
        if (hits.last().sure) deaf = ring.total + Dsp.RATE * 3
    }
    return hits
}

/** Звук после фильтра гула, как он лежит в записи приложения. */
fun tape(x: FloatArray) = x.copyOf().also { HighPass().process(it) }

/** Прежняя громкость приложения: менялась на ходу. Только для сравнения разбора команд. */
fun before(x: FloatArray): FloatArray {
    var gain = 1f; var level = 0f; val y = tape(x)
    for (k in 0 until y.size / 480) {
        val v = y.copyOfRange(k * 480, k * 480 + 480); val r = Dsp.rms(v)
        level += (r - level) * if (r > level) 0.5f else 0.03f
        val want = if (level < 0.0006f) gain else (0.12f / level).coerceIn(1f, 12f)
        var to = gain + (want - gain) * if (want < gain) 0.5f else 0.15f
        val peak = Dsp.peak(v); if (peak * maxOf(gain, to) > 0.9f) to = minOf(to, 0.9f / peak)
        for (i in v.indices) y[k * 480 + i] = (v[i] * (gain + (to - gain) * i / 480)).coerceIn(-1f, 1f)
        gain = to
    }
    return y
}

fun plain(t: String) = t.lowercase().replace('ё', 'е').split(Regex("[^а-яa-z0-9]+")).filter { it.isNotEmpty() }.joinToString(" ")

val BARE = setOf("Той.", "Эй, Той.", "Привет, Той.")
val CALLS = listOf(
    "Той, включи климат.", "Той, открой окно водителя.", "Той, сделай потеплее.", "Той, какая погода завтра?", "Той, поехали домой.",
    "Той, включи подогрев сиденья.", "Той, сколько осталось заряда?", "Той, позвони маме.", "Той, следующая песня.", "Той, закрой все окна.",
    "Той.", "Эй, Той.", "Привет, Той.", "Слушай, Той, найди кафе рядом.", "Той, включи обдув лобового.", "Той, найди зарядку рядом.",
)
// Похоже на имя, но обращения нет.
val TRAPS = listOf(
    "Той ночью мы почти не спали.", "Той зимой выпало много снега.", "Постой, не закрывай дверь.", "Стой! Там машина.", "Так, поехали дальше.", "Ты слышал новости?",
    "То есть мы опоздаем?", "Толя, передай воду.", "Твой телефон звонит.", "Твоя очередь платить.", "Тоня приедет вечером.", "Тот самый фильм идёт в субботу.", "Той же дорогой вернулись назад.",
    "Тойота выпустила новую модель.", "Дай мне зарядку.", "Домой приедем к девяти.", "Ой, я забыл ключи.", "Тайга горит третью неделю.", "Второй поворот направо.", "Простой ремонт занял день.",
    "Мы ехали по той дороге.", "На той неделе будет дождь.", "Такой хороший день сегодня.", "Тройка по математике.", "Той стороне улицы повезло больше.", "Пустой багажник гремит.", "Герой вернулся домой.",
    "Тогда давай завтра.", "То холодно, то жарко.", "Толком никто не объяснил.", "Танцуй, пока молодой.", "Чай или кофе?", "Там стоит знак.", "Достой до конца.", "Строй стоит на плацу.", "С той поры прошло пять лет.",
)

/** Каждая фраза каждым голосом в каждом темпе: фраза, кто говорит, звук 16 кГц. */
fun speakAll(pool: ExecutorService, voices: List<File>, texts: List<String>, speeds: List<Float>) = voices.flatMap { dir ->
    val onnx = dir.listFiles()!!.first { it.name.endsWith(".onnx") }.path
    speeds.map { speed ->
        pool.submit(Callable {
            val tts = OfflineTts(null, OfflineTtsConfig(OfflineTtsModelConfig(vits = OfflineTtsVitsModelConfig(model = onnx, tokens = "$dir/tokens.txt", dataDir = "$dir/espeak-ng-data"), numThreads = 1)))
            texts.map { t -> val g = tts.generate(t, 0, speed); Triple(t, "${dir.name.removePrefix("vits-piper-ru_RU-").removeSuffix("-medium")} x$speed", Resampler(g.sampleRate).let { r -> r.process(g.samples + FloatArray(4000)) }) }
                .also { tts.release() }
        })
    }
}.flatMap { it.get() }

fun main(a: Array<String>) {
    val models = a[0]; val report = File(a[3])
    val voices = File(a[1]).listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }
    val pool = Executors.newFixedThreadPool(4) { Thread(it).apply { isDaemon = true } }
    val ears = ThreadLocal.withInitial { WakeEar(null, models) }
    val exacts = ThreadLocal.withInitial { ExactEar(null, models) }

    // Речь: каждая фраза каждым голосом в трёх темпах.
    fun speak(texts: List<String>) = speakAll(pool, voices, texts, listOf(0.9f, 1.0f, 1.25f))

    val rooms = listOf("тихо" to -40.0, "город, шум −15 дБ" to -15.0, "трасса, шум −8 дБ" to -8.0, "трасса с окном, шум −3 дБ" to -3.0)
    val calls = speak(CALLS); val traps = speak(TRAPS)
    var bad = false
    say("Голоса: ${voices.size}, обращений ${calls.size}, ловушек ${traps.size} на каждый шум")
    for ((room, n) in rooms) {
        val unheard = ConcurrentHashMap<String, String>()
        val all = AtomicInteger(); val was = AtomicInteger(); val now = AtomicInteger(); val woke = AtomicInteger(); val fine = AtomicInteger()
        fun run(set: List<Triple<String, String, FloatArray>>) = set.mapIndexed { k, (t, who, pcm) ->
            pool.submit(Callable {
                val body = FloatArray(Dsp.RATE * 2) + level(pcm, MIC) + FloatArray(Dsp.RATE * 2)
                val noise = road(body.size, MIC * db(n), k.toLong())
                for (i in body.indices) body[i] += noise[i]
                val h = listen(ears.get(), exacts.get(), body)
                // Та же команда без имени, как по кнопке руля: прежняя громкость и нынешняя.
                val want = plain(WakeWord.strip(t)); val from = h.firstOrNull { it.sure }?.from
                if (set === calls && want.isNotEmpty() && n in listOf(-15.0, -8.0)) {
                    if (plain(WakeWord.stripHeard(exacts.get().text(before(body)))) == want) was.incrementAndGet()
                    if (plain(WakeWord.stripHeard(exacts.get().text(Dsp.even(tape(body))))) == want) now.incrementAndGet()
                    if (from != null) { woke.incrementAndGet(); if (plain(WakeWord.stripHeard(exacts.get().text(Dsp.even(tape(body).let { it.copyOfRange(maxOf(0, from.toInt()), it.size) })))) == want) fine.incrementAndGet() }
                    all.incrementAndGet()
                }
                if (set === calls && h.none { it.sure }) unheard["$t|$who"] = ears.get().text(Dsp.even(tape(body)))
                Triple(t, who, h)
            })
        }.map { it.get() }
        val c = run(calls); val t = run(traps)
        val first = c.count { it.third.isNotEmpty() }; val both = c.count { x -> x.third.any { it.sure } }
        val f1 = t.count { it.third.isNotEmpty() }; val f2 = t.count { x -> x.third.any { it.sure } }
        say("\n## $room: услышан ${pct(first, c.size)}, после проверки ${pct(both, c.size)}; ложных на ловушках $f1 из ${t.size}, после проверки $f2")
        if (all.get() > 0) say("  команда разобрана дословно: прежняя громкость ${pct(was.get(), all.get())}, нынешняя ${pct(now.get(), all.get())}; после срабатывания на имя ${pct(fine.get(), woke.get())}")
        val late = c.mapNotNull { x -> x.third.firstOrNull { it.sure }?.let { it.now - 2f } }.sorted()
        if (late.isNotEmpty()) say("  от начала имени до решения: половина за %.1f с, 95%% за %.1f с".format(late[late.size / 2], late[late.size * 95 / 100]))
        // Одиночное «Той» часть голосов синтеза произносит как «пой» и «таре»: фразы с командой считаются ещё и отдельно.
        val long = c.filter { it.first !in BARE }; say("  обращения с командой: ${pct(long.count { x -> x.third.any { it.sure } }, long.size)}")
        for ((who, l) in c.groupBy { it.second }) say("    $who: ${pct(l.count { x -> x.third.any { it.sure } }, l.size)}")
        for ((text, who, h) in c) if (h.none { it.sure }) say("  пропуск | $text | $who | " + (h.joinToString { it.heard }.ifEmpty { "слух молчит" }) + " | на слух: " + (unheard["$text|$who"] ?: ""))
        for ((text, who, h) in t) for (x in h) say("  ${if (x.sure) "ЛОЖНОЕ" else "отсеяно"} | $text | $who | +${x.rest} | ${x.heard}")
        // Сторож от ухудшений, а не цель: ниже этого новая версия слуха хуже нынешней.
        val least = when (n) { -40.0 -> 0.85; -15.0 -> 0.75; -8.0 -> 0.6; else -> 0.0 }
        if (both < c.size * least) bad = true
        if (f2 > t.size / 50) bad = true
    }

    // Живая речь: читают разные люди, обращений к Тою нет.
    if (a[2] != "-") {
        val b = File(a[2]).readBytes(); val total = b.size / 2
        val part = Dsp.RATE * 600
        for (n in listOf(-40.0, -12.0)) {
            val jobs = (0 until (total + part - 1) / part).map { k ->
                pool.submit(Callable {
                    val from = k * part; val size = minOf(part, total - from)
                    val x = FloatArray(size) { i -> ((b[2 * (from + i) + 1].toInt() shl 8) or (b[2 * (from + i)].toInt() and 255)) / 32768f }
                    val y = level(x, MIC); val noise = road(size, MIC * db(n), 100L + k)
                    for (i in y.indices) y[i] += noise[i]
                    listen(ears.get(), exacts.get(), y).map { k * 600 to it }
                })
            }.flatMap { it.get() }
            val hours = total / 3600.0 / Dsp.RATE; val f2 = jobs.count { it.second.sure }
            say("\n## Живая речь %.1f ч, шум %.0f дБ: слух сработал %d раз, после проверки %d (%.2f в час)".format(hours, n, jobs.size, f2, f2 / hours))
            for ((t0, x) in jobs) say("  ${if (x.sure) "ЛОЖНОЕ" else "отсеяно"} | ${t0 + x.at} с | +${x.rest} | ${x.heard}")
            if (f2 / hours > 1.0) bad = true
        }
    }
    report.writeText(out.toString())
    exitProcess(if (bad) 1 else 0)
}

fun pct(n: Int, of: Int) = "$n из $of (${"%.1f".format(100.0 * n / of)}%)"
