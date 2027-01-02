package ru.bz3x.assistant.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import ru.bz3x.assistant.Journal
import ru.bz3x.assistant.Prefs

/**
 * Микрофон. Живой звук на машине даёт источник 1 (MIC), частота подбирается перебором, дальше всё приводится
 * к 16 кГц, чистится от гула и выравнивается по громкости. Источник 7 берётся только по настройке и только
 * если за 400 мс в нём есть сигнал. Встроенная обработка, которая гасит вход до нулей, снимается навсегда
 * (MicGuard, настройка hw_fx).
 */
class MicEngine(private val sink: Sink, private val blocked: () -> Boolean) : MicPort {
    interface Sink {
        /** [level]: звук до выравнивания громкости, по нему ищется речь. [voice]: звук для распознавания. */
        fun frame(level: FloatArray, voice: FloatArray)
        fun micLost(lost: Boolean)
    }

    /** Один открытый вход. Поток записи закрывает только свой: после перезапуска старый поток новому не мешает. */
    private class Input(val rec: AudioRecord, val rate: Int, val source: Int, val effects: List<AudioEffect>) {
        private var closed = false

        @Synchronized
        fun close() {
            if (closed) return
            closed = true
            effects.forEach { try { it.release() } catch (_: RuntimeException) {} }
            try { rec.stop() } catch (_: IllegalStateException) {}
            rec.release()
        }
    }

    override val ring = PcmRing(RING_S)
    @Volatile var rate = 0
        private set
    @Volatile var source = 0
        private set
    /** Работает ли сейчас встроенная обработка (эхо, шум, громкость). */
    @Volatile var effectsOn = false
        private set
    @Volatile override var rms = 0f
        private set
    /** Микрофон нужен сейчас. Без слова «Той» он открывается только на время разговора. */
    @Volatile override var wanted = false
    @Volatile private var running = true
    @Volatile private var life = 0
    @Volatile private var stale = false
    @Volatile private var deafUntil = 0L
    @Volatile private var beat = 0L       // когда поток записи последний раз подал признак жизни
    @Volatile private var input: Input? = null
    @Volatile private var sevenDead = false
    /** Сколько раз подряд вход открывался и молчал нулями: признак, что система не отдаёт микрофон. */
    @Volatile var deadOpens = 0
        private set
    private var first = 0        // с какой частоты начинать перебор
    private var failures = 0

    fun start() = spawn()

    @Synchronized
    private fun spawn() {
        val my = ++life
        beat = SystemClock.uptimeMillis()
        Thread({ loop(my) }, "toy-mic").apply { priority = Thread.MAX_PRIORITY }.start()
    }

    private fun alive(my: Int) = running && life == my

    /** Настройка источника изменилась или машина проснулась: открыть микрофон заново. */
    fun reopen() {
        sevenDead = false
        stale = true
    }

    /** Поток записи застрял в драйвере (так бывает после сна магнитолы): бросить его и начать новый. true: был жив. */
    fun check(): Boolean {
        if (!running || SystemClock.uptimeMillis() - beat < STALL_MS) return true
        Diag.err("микрофон", "запись стоит, перезапускаю")
        val stuck = input
        input = null
        spawn()
        // Закрытие мёртвого входа тоже может застрять: в отдельном потоке.
        if (stuck != null) Thread({ stuck.close() }, "toy-mic-close").apply { isDaemon = true }.start()
        return false
    }

    fun close() {
        running = false
        input?.let { i -> Thread({ i.close() }, "toy-mic-close").apply { isDaemon = true }.start() }
    }

    /** Той говорит: звук микрофона выбрасывается, иначе он услышит сам себя. */
    override fun deafen() { deafUntil = Long.MAX_VALUE }
    override fun hearAfter(ms: Long) { deafUntil = SystemClock.elapsedRealtime() + ms }

    private fun loop(my: Int) {
        var i: Input? = null
        while (alive(my)) {
            beat = SystemClock.uptimeMillis()
            val rest: Long = try {
                if (!wanted || blocked()) {
                    IDLE_MS
                } else {
                    i = open()
                    if (i == null) {
                        sink.micLost(true)
                        Diag.err("микрофон", "не открылся ни на одной частоте")
                        pause()
                    } else {
                        input = i
                        read(i, my)
                    }
                }
            } catch (t: Throwable) {
                Diag.err("микрофон", "${t.javaClass.simpleName} ${t.message}")
                pause()
            }
            if (i != null) {
                i.close()
                if (input === i) input = null
                i = null
            }
            if (rest > 0) try { Thread.sleep(rest) } catch (_: InterruptedException) {}
        }
    }

    private fun pause() = minOf(500L shl minOf(failures++, 3), PAUSE_MAX_MS)

    /** Читает, пока микрофон нужен. Возвращает, сколько подождать до следующего открытия, мс. */
    private fun read(input: Input, my: Int): Long {
        val rate = input.rate
        val buf = ShortArray(rate * FRAME_MS / 1000)
        val x = FloatArray(buf.size)
        val down = Resampler(rate)
        val hpf = HighPass()
        val agc = SteadyAgc()
        val guard = MicGuard(rate, input.effects.isNotEmpty())
        var probed = 0
        var probePeak = 0f
        while (alive(my) && wanted && !blocked()) {
            if (stale) return 0
            val n = input.rec.read(buf, 0, buf.size)
            if (!alive(my)) return 0
            beat = SystemClock.uptimeMillis()
            if (n <= 0) {
                Diag.err("микрофон", "чтение $n, источник ${input.source}")
                return READ_ERROR_MS
            }
            var peak = 0
            for (i in 0 until n) {
                x[i] = buf[i] / 32768f
                peak = maxOf(peak, Math.abs(buf[i].toInt()))
            }
            if (peak > MicGuard.SILENT_PEAK) {
                failures = 0
                deadOpens = 0
                sink.micLost(false)
            }
            if (input.source == SRC_CALL && probed < rate * PROBE_MS / 1000) {
                probed += n
                probePeak = maxOf(probePeak, Dsp.rms(x, n))
                if (probed >= rate * PROBE_MS / 1000 && probePeak < DEAD_RMS) {
                    Diag.err("микрофон", "источник 7 молчит, перешёл на источник 1")
                    sevenDead = true
                    return 0
                }
            }
            when (guard.feed(n, peak)) {
                MicGuard.Verdict.OK -> {}
                MicGuard.Verdict.DROP_EFFECTS -> {
                    Prefs.hwFx = false
                    Diag.err("микрофон", "встроенная обработка гасит вход, снял её")
                    return 0
                }
                MicGuard.Verdict.REOPEN -> {
                    Diag.err("микрофон", "источник ${input.source}, $rate Гц: одни нули, открываю заново")
                    first++ // следующая частота
                    deadOpens++
                    sink.micLost(true)
                    return pause()
                }
            }
            val level = down.process(x, n)
            if (level.isEmpty()) continue
            hpf.process(level)
            rms = rms * 0.9f + Dsp.rms(level) * 0.1f
            if (SystemClock.elapsedRealtime() < deafUntil) continue
            // В записи звук как есть: распознавание ставит громкость сразу на весь отрезок. Слуху на имя она нужна на ходу.
            ring.add(level)
            val voice = level.copyOf()
            agc.process(voice)
            sink.frame(level, voice)
        }
        return 0
    }

    @SuppressLint("MissingPermission")
    private fun open(): Input? {
        val sources = if (Prefs.mic == SRC_CALL && !sevenDead) intArrayOf(SRC_CALL, SRC_MIC) else intArrayOf(SRC_MIC)
        for (s in sources) for (k in RATES.indices) {
            val hz = RATES[(first + k) % RATES.size]
            val min = AudioRecord.getMinBufferSize(hz, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            var r: AudioRecord? = null
            var fx = emptyList<AudioEffect>()
            try {
                r = AudioRecord(s, hz, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, hz) * 2)
                if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); continue }
                if (Prefs.hwFx) fx = effects(r.audioSessionId)
                r.startRecording()
                if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) { Input(r, hz, s, fx).close(); continue }
            } catch (e: RuntimeException) {
                Journal.w("mic", "источник $s, $hz Гц: ${e.javaClass.simpleName} ${e.message}")
                r?.let { Input(it, hz, s, fx).close() }
                continue
            }
            stale = false
            rate = hz
            source = s
            effectsOn = fx.isNotEmpty()
            first = (first + k) % RATES.size
            Journal.w("mic", "открыт: источник $s, $hz Гц, обработка ${if (fx.isEmpty()) "снята" else "включена"}")
            return Input(r, hz, s, fx)
        }
        return null
    }

    private fun effects(session: Int): List<AudioEffect> {
        val out = ArrayList<AudioEffect>()
        fun add(name: String, make: () -> AudioEffect?) {
            try {
                val e = make() ?: return
                out += e
                e.enabled = true
            } catch (e: RuntimeException) {
                Journal.w("mic", "$name не включился: ${e.javaClass.simpleName}")
            }
        }
        add("эхоподавление") { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session) else null }
        add("шумоподавление") { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session) else null }
        add("автогромкость") { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session) else null }
        return out
    }

    companion object {
        const val SRC_MIC = 1
        const val SRC_CALL = 7
        val RATES = intArrayOf(16000, 48000, 44100, 32000, 22050, 11025, 8000)
        private const val RING_S = 12f
        private const val FRAME_MS = 30
        private const val IDLE_MS = 40L
        private const val READ_ERROR_MS = 200L
        private const val PAUSE_MAX_MS = 2_000L
        /** Дольше самой длинной паузы перед повтором, иначе ожидание примут за зависание. */
        private const val STALL_MS = 4_000L
        private const val PROBE_MS = 400
        private const val DEAD_RMS = 0.00005f
    }
}
