import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import ru.bz3x.assistant.voice.Dsp
import ru.bz3x.assistant.voice.ExactEar
import ru.bz3x.assistant.voice.HighPass
import ru.bz3x.assistant.voice.SoftAgc
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Подбор слуха: что слышат модели при разной обработке звука и разных настройках. Запускается, когда в сообщении коммита
 * есть «[подбор]». Таблица: вид | обработка | настройка | шум | голос | фраза | услышанное с отметками времени.
 * java TuneKt <папка models> <папка голосов> <речь.s16> <таблица>
 */
object Tune {
    const val LEAD = 1.2f

    /** Громкость держится в паузах и меняется только на речи: первый слог фразы не попадает под сброс усиления. */
    class HoldAgc(private val target: Float = 0.12f) {
        private var gain = 4f; private var floor = 0.001f; private var level = 0f
        fun process(x: FloatArray) {
            val r = Dsp.rms(x)
            floor += (r - floor) * if (r < floor) 0.2f else 0.004f
            val from = gain
            if (r > floor * 3 && r > 0.002f) {
                level = if (level == 0f) r else level + (r - level) * 0.08f
                gain += ((target / level).coerceIn(1f, 12f) - gain) * 0.1f
            }
            val peak = Dsp.peak(x); if (peak * gain > 0.9f) gain = 0.9f / peak
            for (i in x.indices) x[i] = (x[i] * (from + (gain - from) * i / x.size)).coerceIn(-1f, 1f)
        }
    }

    fun front(kind: String, x: FloatArray): FloatArray {
        val hp = HighPass(); val soft = SoftAgc(); val hold = HoldAgc()
        val y = FloatArray(x.size / 480 * 480)
        for (i in 0 until x.size / 480) {
            val v = x.copyOfRange(i * 480, i * 480 + 480)
            hp.process(v)
            when (kind) { "soft" -> soft.process(v); "hold" -> hold.process(v); else -> for (j in v.indices) v[j] *= 4f }
            v.copyInto(y, i * 480)
        }
        return y
    }

    fun model(d: String) = OnlineModelConfig(
        transducer = OnlineTransducerModelConfig("$d/kws/encoder.int8.onnx", "$d/kws/decoder.onnx", "$d/kws/joiner.int8.onnx"),
        tokens = "$d/kws/tokens.txt", numThreads = 1, modelType = "zipformer2",
    )

    fun flow(d: String, penalty: Float, beam: Boolean) = OnlineRecognizer(null, OnlineRecognizerConfig(
        featConfig = FeatureConfig(Dsp.RATE, 80), modelConfig = model(d), enableEndpoint = false,
        decodingMethod = if (beam) "modified_beam_search" else "greedy_search", blankPenalty = penalty))

    fun hear(r: OnlineRecognizer, x: FloatArray): String {
        val s = r.createStream()
        for (i in 0 until x.size / 480) { s.acceptWaveform(x.copyOfRange(i * 480, i * 480 + 480), Dsp.RATE); while (r.isReady(s)) r.decode(s) }
        val q = r.getResult(s); s.release()
        return q.tokens.indices.joinToString(" ") { "${q.tokens[it]}@%.2f".format(q.timestamps.getOrElse(it) { -1f }) }
    }

    fun spot(r: KeywordSpotter, x: FloatArray): String {
        val s = r.createStream(); val out = ArrayList<String>()
        for (i in 0 until x.size / 480) {
            s.acceptWaveform(x.copyOfRange(i * 480, i * 480 + 480), Dsp.RATE)
            while (r.isReady(s)) {
                r.decode(s)
                val q = r.getResult(s)
                if (q.keyword.isNotEmpty()) { out += "%.2f@%.2f".format(q.timestamps.firstOrNull() ?: -1f, (i + 1) * 0.03f); r.reset(s) }
            }
        }
        s.release(); return out.joinToString(" ")
    }

    /** Все способы сложить слово из кусочков словаря модели. */
    fun split(w: String, v: Set<String>): List<List<String>> = if (w.isEmpty()) listOf(emptyList()) else
        (1..w.length).filter { w.take(it) in v }.flatMap { n -> split(w.drop(n), v).map { listOf(w.take(n)) + it } }
}

fun main(a: Array<String>) {
    val d = a[0]; val table = File(a[3]).printWriter()
    val pool = Executors.newFixedThreadPool(4)
    val voices = File(a[1]).listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }
    val vocab = File("$d/kws/tokens.txt").readLines().map { it.substringBeforeLast(' ') }.toSet()
    println("кусочков ${vocab.size}: " + vocab.filter { "то" in it || "ой" in it || "т" == it.trimStart('▁') }.take(60))
    val ways = Tune.split("▁той", vocab) + Tune.split("▁ТОЙ", vocab); println("той: $ways")
    val exacts = ThreadLocal.withInitial { ExactEar(null, d) }
    val set = speakAll(pool, voices, CALLS, listOf(0.9f, 1.15f)).map { "зов" to it } + speakAll(pool, voices, TRAPS, listOf(1.0f)).map { "ловушка" to it }
    val bytes = File(a[2]).readBytes()
    // Живая речь: шесть кусков по пять минут из разных мест набора.
    val live = (0 until 6).map { k ->
        val from = (bytes.size / 2L * k / 6).toInt(); val n = Dsp.RATE * 300
        level(FloatArray(n) { i -> ((bytes[2 * (from + i) + 1].toInt() shl 8) or (bytes[2 * (from + i)].toInt() and 255)) / 32768f }, MIC)
    }
    class Case(val kind: String, val room: String, val who: String, val text: String, val raw: FloatArray)
    val cases = ArrayList<Case>()
    for (n in listOf(-40, -15, -8)) set.forEachIndexed { k, (kind, u) ->
        val body = FloatArray((Dsp.RATE * Tune.LEAD).toInt()) + level(u.third, MIC) + FloatArray(Dsp.RATE)
        val noise = road(body.size, MIC * db(n.toDouble()), k.toLong()); for (i in body.indices) body[i] += noise[i]
        cases += Case(kind, "$n", u.second, u.first, body)
    }
    live.forEachIndexed { k, x -> val noise = road(x.size, MIC * db(-12.0), 500L + k); cases += Case("живое", "-12", "$k", "", FloatArray(x.size) { x[it] + noise[it] }) }
    fun each(front: String, setting: String, f: (FloatArray) -> String) {
        val t = System.nanoTime()
        cases.map { c -> pool.submit(Callable { c to f(Tune.front(front, c.raw)) }) }.forEach { j ->
            val (c, s) = j.get(); table.println(listOf(c.kind, front, setting, c.room, c.who, c.text, s).joinToString("\t"))
        }
        table.flush(); println("$front $setting: ${(System.nanoTime() - t) / 1_000_000_000} с")
    }
    for (front in listOf("soft", "hold", "flat")) {
        // Точная модель на начале фразы: сколько звука ей нужно, чтобы узнать имя.
        for (len in listOf(0.7f, 1.0f, 1.5f)) each(front, "точная $len") { x ->
            val e = exacts.get()
            if (x.size < Dsp.RATE * 60) { val from = (Dsp.RATE * (Tune.LEAD - 0.25f)).toInt(); e.text(x.copyOfRange(from, minOf(x.size, from + (Dsp.RATE * (len + 0.25f)).toInt()))) }
            else if (len != 1.0f) "" else {
                // Живая речь: каждое начало после паузы.
                val out = ArrayList<String>(); var quiet = 0; var floor = 0.01f
                for (i in 0 until x.size / 480) {
                    val r = Dsp.rms(x.copyOfRange(i * 480, i * 480 + 480)); floor += (r - floor) * if (r < floor) 0.2f else 0.004f
                    if (r < floor * 2.2f) quiet++ else { if (quiet >= 13) { val from = maxOf(0, i * 480 - 4000); out += "%.1f=".format(i * 0.03f) + e.text(x.copyOfRange(from, minOf(x.size, from + 20000))) }; quiet = 0 }
                }
                out.joinToString(" ; ")
            }
        }
    }
    for ((front, penalty, beam) in listOf(Triple("soft", 0f, false), Triple("hold", 0f, false), Triple("flat", 0f, false), Triple("hold", 1.5f, false), Triple("hold", 3f, false), Triple("soft", 2f, false), Triple("hold", 1f, true))) {
        val own = ThreadLocal.withInitial { Tune.flow(d, penalty, beam) }
        each(front, "поток ${if (beam) "луч" else "жадный"} $penalty") { Tune.hear(own.get(), it) }
    }
    if (ways.isNotEmpty()) for ((front, score, threshold) in listOf(Triple("hold", 1.5f, 0.2f), Triple("hold", 3f, 0.1f), Triple("hold", 3f, 0.03f), Triple("soft", 3f, 0.1f))) {
        val f = File.createTempFile("kw", ".txt").apply { writeText(ways.joinToString("\n") { it.joinToString(" ") + " @той" } + "\n") }
        val own = ThreadLocal.withInitial { KeywordSpotter(null, KeywordSpotterConfig(FeatureConfig(Dsp.RATE, 80), Tune.model(d), 4, f.path, score, threshold, 1)) }
        each(front, "слово $score/$threshold") { Tune.spot(own.get(), it) }
    }
    table.close(); System.exit(0)
}
