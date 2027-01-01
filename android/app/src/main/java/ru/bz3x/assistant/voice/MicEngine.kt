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
 * если за 400 мс в нём есть сигнал.
 */
class MicEngine(private val sink: Sink, private val blocked: () -> Boolean) : MicPort {
    interface Sink {
        /** [level]: звук до выравнивания громкости, по нему ищется речь. [voice]: звук для распознавания. */
        fun frame(level: FloatArray, voice: FloatArray)
        fun micLost(lost: Boolean)
    }

    override val ring = PcmRing(RING_S)
    @Volatile var rate = 0
        private set
    @Volatile var source = 0
        private set
    @Volatile var rms = 0f
        private set
    /** Микрофон нужен сейчас. Без слова «Той» он открывается только на время разговора. */
    @Volatile override var wanted = false
    @Volatile private var running = true
    @Volatile private var stale = false
    @Volatile private var deafUntil = 0L

    private var rec: AudioRecord? = null
    private val effects = ArrayList<AudioEffect>()
    private var first = 0        // с какой частоты начинать перебор
    @Volatile private var sevenDead = false
    private var failures = 0

    private val thread = Thread(::loop, "toy-mic").apply { priority = Thread.MAX_PRIORITY }

    fun start() = thread.start()

    /** Настройка источника изменилась: открыть микрофон заново. */
    fun reopen() {
        sevenDead = false
        stale = true
    }

    fun close() {
        running = false
        thread.interrupt()
    }

    /** Той говорит: звук микрофона выбрасывается, иначе он услышит сам себя. */
    override fun deafen() { deafUntil = Long.MAX_VALUE }
    override fun hearAfter(ms: Long) { deafUntil = SystemClock.elapsedRealtime() + ms }

    private fun loop() {
        while (running) {
            try {
                if (!wanted || blocked()) {
                    release()
                    Thread.sleep(40)
                    continue
                }
                if (!open()) {
                    sink.micLost(true)
                    Diag.err("микрофон", "не открылся ни на одной частоте")
                    Thread.sleep(pause())
                    continue
                }
                read()
            } catch (_: InterruptedException) {
                // close(): условие цикла проверит running
            } catch (t: Throwable) {
                Diag.err("микрофон", "${t.javaClass.simpleName} ${t.message}")
                release()
                try { Thread.sleep(pause()) } catch (_: InterruptedException) {}
            }
        }
        release()
    }

    private fun pause() = minOf(500L shl minOf(failures++, 4), 5_000L)

    /** Читает, пока микрофон нужен. Выходит при ошибке, сплошных нулях или закрытии. */
    private fun read() {
        val r = rec ?: return
        val buf = ShortArray(rate * FRAME_MS / 1000)
        val x = FloatArray(buf.size)
        val down = Resampler(rate)
        val hpf = HighPass()
        val agc = SoftAgc()
        var zeros = 0
        var probed = 0
        var probePeak = 0f
        while (running && wanted && !blocked()) {
            if (stale) { release(); return }
            val n = r.read(buf, 0, buf.size)
            if (n <= 0) {
                Diag.err("микрофон", "чтение $n, источник $source")
                release()
                Thread.sleep(200)
                return
            }
            var peak = 0
            for (i in 0 until n) {
                x[i] = buf[i] / 32768f
                peak = maxOf(peak, Math.abs(buf[i].toInt()))
            }
            zeros = if (peak <= 1) zeros + n else 0
            if (peak > 1) {
                failures = 0
                sink.micLost(false)
            }
            if (source == SRC_CALL && probed < rate * PROBE_MS / 1000) {
                probed += n
                probePeak = maxOf(probePeak, Dsp.rms(x, n))
                if (probed >= rate * PROBE_MS / 1000 && probePeak < DEAD_RMS) {
                    Diag.err("микрофон", "источник 7 молчит, перешёл на источник 1")
                    sevenDead = true
                    release()
                    return
                }
            }
            if (zeros > rate * ZERO_MS / 1000) {
                Diag.err("микрофон", "источник $source, $rate Гц: одни нули, открываю заново")
                first++ // следующая частота
                sink.micLost(true)
                release()
                Thread.sleep(pause())
                return
            }
            val level = down.process(x, n)
            if (level.isEmpty()) continue
            hpf.process(level)
            rms = rms * 0.9f + Dsp.rms(level) * 0.1f
            if (SystemClock.elapsedRealtime() < deafUntil) continue
            val voice = level.copyOf()
            agc.process(voice)
            ring.add(voice)
            sink.frame(level, voice)
        }
    }

    @SuppressLint("MissingPermission")
    private fun open(): Boolean {
        if (rec != null) return true
        val sources = if (Prefs.mic == SRC_CALL && !sevenDead) intArrayOf(SRC_CALL, SRC_MIC) else intArrayOf(SRC_MIC)
        for (s in sources) for (k in RATES.indices) {
            val hz = RATES[(first + k) % RATES.size]
            val min = AudioRecord.getMinBufferSize(hz, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            var r: AudioRecord? = null
            try {
                r = AudioRecord(s, hz, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, hz) * 2)
                if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); continue }
                effects(r.audioSessionId)
                r.startRecording()
                if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) { dropEffects(); r.release(); continue }
            } catch (e: RuntimeException) {
                Journal.w("mic", "источник $s, $hz Гц: ${e.javaClass.simpleName} ${e.message}")
                dropEffects()
                r?.release()
                continue
            }
            rec = r
            stale = false
            rate = hz
            source = s
            first = (first + k) % RATES.size
            Journal.w("mic", "открыт: источник $s, $hz Гц")
            return true
        }
        return false
    }

    private fun effects(session: Int) {
        fun add(name: String, make: () -> AudioEffect?) = try {
            make()?.let { it.enabled = true; effects += it }
        } catch (e: RuntimeException) {
            Journal.w("mic", "$name не включился: ${e.javaClass.simpleName}")
        }
        add("эхоподавление") { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session) else null }
        add("шумоподавление") { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session) else null }
        add("автогромкость") { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session) else null }
    }

    private fun dropEffects() {
        effects.forEach { try { it.release() } catch (_: RuntimeException) {} }
        effects.clear()
    }

    private fun release() {
        dropEffects()
        rec?.let { r ->
            try { r.stop() } catch (_: IllegalStateException) {}
            r.release()
        }
        rec = null
    }

    companion object {
        const val SRC_MIC = 1
        const val SRC_CALL = 7
        val RATES = intArrayOf(16000, 48000, 44100, 32000, 22050, 11025, 8000)
        private const val RING_S = 12f
        private const val FRAME_MS = 30
        private const val ZERO_MS = 1_500
        private const val PROBE_MS = 400
        private const val DEAD_RMS = 0.00005f
    }
}
