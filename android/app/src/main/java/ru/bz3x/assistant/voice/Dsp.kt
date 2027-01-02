package ru.bz3x.assistant.voice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Обработка звука микрофона. Без Android: проверяется обычными тестами. */
object Dsp {
    const val RATE = 16000

    fun rms(x: FloatArray, n: Int = x.size): Float {
        if (n <= 0) return 0f
        var s = 0.0
        for (i in 0 until n) s += x[i].toDouble() * x[i]
        return sqrt(s / n).toFloat()
    }

    fun peak(x: FloatArray, n: Int = x.size): Float {
        var p = 0f
        for (i in 0 until n) p = maxOf(p, abs(x[i]))
        return p
    }

    /** Отрезок с речью на одной громкости от начала до конца: усиление постоянное, пики не режутся. */
    fun even(x: FloatArray, target: Float = 0.12f): FloatArray {
        val step = RATE / 50
        if (x.size < step) return x
        val loud = FloatArray(x.size / step) { k -> var s = 0.0; for (i in k * step until (k + 1) * step) s += x[i] * x[i]; Math.sqrt(s / step).toFloat() }
        loud.sortDescending()
        val top = loud.take(maxOf(1, loud.size / 5)).average().toFloat()
        val k = minOf((target / maxOf(top, 1e-5f)).coerceIn(0.5f, 30f), 0.95f / maxOf(peak(x), 1e-5f))
        return FloatArray(x.size) { x[it] * k }
    }

    fun toPcm16(x: FloatArray, n: Int = x.size) = ShortArray(n) { (x[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
}

/**
 * Передискретизация в 16 кГц фильтром sinc с окном Блэкмана. Срез ниже половины меньшей частоты, поэтому верх
 * спектра 44,1 и 48 кГц не сворачивается в речь. Состояние хранится между порциями: швов нет.
 */
class Resampler(private val from: Int, private val to: Int = Dsp.RATE) {
    private val step = from.toDouble() / to
    private val cut = 0.92 * min(1.0, to.toDouble() / from)
    private val half = Math.ceil(ZEROS / cut).toInt()
    private val table = FloatArray((2 * half + 1) * PHASES + 1).also { t ->
        for (i in t.indices) {
            val x = i.toDouble() / PHASES - half
            val w = 0.42 + 0.5 * cos(PI * x / (half + 1)) + 0.08 * cos(2 * PI * x / (half + 1))
            val s = if (abs(x) < 1e-9) cut else sin(PI * cut * x) / (PI * x)
            t[i] = (s * w).toFloat()
        }
    }
    private var tail = FloatArray(2 * half) // прошлые отсчёты
    private var pos = half.toDouble()       // место следующего выхода в буфере tail + вход

    fun process(x: FloatArray, n: Int = x.size): FloatArray {
        if (from == to) return x.copyOf(n)
        val buf = FloatArray(tail.size + n)
        tail.copyInto(buf)
        x.copyInto(buf, tail.size, 0, n)
        val last = buf.size - half - 1
        val out = FloatArray(maxOf(0, ((last - pos) / step).toInt() + 1))
        var k = 0
        while (pos <= last && k < out.size) {
            val c = pos.toInt()
            val frac = pos - c
            var s = 0f
            for (j in -half..half) {
                val p = (j - frac + half) * PHASES
                val a = p.toInt()
                if (a < 0 || a + 1 >= table.size) continue
                val f = (p - a).toFloat()
                s += buf[c + j] * (table[a] + (table[a + 1] - table[a]) * f)
            }
            out[k++] = s
            pos += step
        }
        val keep = 2 * half
        tail = buf.copyOfRange(buf.size - keep, buf.size)
        pos -= (buf.size - keep)
        return if (k == out.size) out else out.copyOf(k)
    }

    private companion object {
        const val ZEROS = 12.0
        const val PHASES = 64
    }
}

/** Фильтр верхних частот Баттерворта 2-го порядка: гул дороги и климата ниже 120 Гц речи не несёт. */
class HighPass(cutHz: Double = 120.0, rate: Int = Dsp.RATE) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    init {
        val w = 2 * PI * cutHz / rate
        val alpha = sin(w) / sqrt(2.0)
        val a0 = 1 + alpha
        b0 = (1 + cos(w)) / 2 / a0
        b1 = -(1 + cos(w)) / a0
        b2 = b0
        a1 = -2 * cos(w) / a0
        a2 = (1 - alpha) / a0
    }

    fun process(x: FloatArray, n: Int = x.size) {
        for (i in 0 until n) {
            val v = x[i].toDouble()
            val y = b0 * v + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = v; y2 = y1; y1 = y
            x[i] = y.toFloat()
        }
    }
}

/**
 * Громкость для слуха на имя. Меняется медленно и только на речи, в паузах держится: иначе после тишины первый слог попадает
 * под сброс усиления, и «Той» слышится как «ой».
 */
class SteadyAgc(private val target: Float = 0.12f, private val maxGain: Float = 20f) {
    private var gain = 4f
    private var floor = 0.001f
    private var level = 0f

    fun process(x: FloatArray, n: Int = x.size) {
        if (n <= 0) return
        val r = Dsp.rms(x, n)
        floor += (r - floor) * if (r < floor) 0.2f else 0.004f
        val from = gain
        if (r > floor * 2.2f && r > 0.001f) {
            level = if (level == 0f) r else level + (r - level) * 0.08f
            gain += ((target / level).coerceIn(1f, maxGain) - gain) * 0.1f
        }
        val peak = Dsp.peak(x, n)
        if (peak * gain > LIMIT) gain = LIMIT / peak
        for (i in 0 until n) x[i] = (x[i] * (from + (gain - from) * i / n)).coerceIn(-1f, 1f)
    }

    private companion object {
        const val LIMIT = 0.9f
    }
}

/** Кольцо последних секунд звука: из него берётся начало фразы, сказанное до срабатывания. */
class PcmRing(seconds: Float, rate: Int = Dsp.RATE) {
    private val buf = FloatArray((seconds * rate).toInt())
    @Volatile var total = 0L
        private set

    @Synchronized
    fun add(x: FloatArray, n: Int = x.size) {
        for (i in 0 until n) buf[((total + i) % buf.size).toInt()] = x[i]
        total += n
    }

    /** Звук с отметки [from] до конца; более старое уже затёрто и отбрасывается. */
    @Synchronized
    fun since(from: Long): FloatArray {
        val start = from.coerceIn(maxOf(0L, total - buf.size), total)
        return FloatArray((total - start).toInt()) { buf[((start + it) % buf.size).toInt()] }
    }
}

/** Короткие сигналы. Фронт и спад плавные, без щелчков. */
object ChimeWave {
    const val RATE = 48000
    val LISTEN = doubleArrayOf(659.3, 987.8)
    val DONE = doubleArrayOf(783.9)
    val ERROR = doubleArrayOf(392.0, 293.7)

    fun samples(notes: DoubleArray, noteMs: Int = 75, volume: Double = 0.22): ShortArray {
        val one = RATE * noteMs / 1000
        val fade = RATE * 12 / 1000
        return ShortArray(one * notes.size) { i ->
            val k = i % one
            val env = min(1.0, min(k, one - 1 - k).toDouble() / fade)
            val t = k.toDouble() / RATE
            val v = sin(2 * PI * notes[i / one] * t) + 0.25 * sin(4 * PI * notes[i / one] * t)
            (v * volume * (0.5 - 0.5 * cos(PI * env)) * 32767 / 1.25).toInt().toShort()
        }
    }
}
