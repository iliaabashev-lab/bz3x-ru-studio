package ru.bz3x.assistant.voice

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * Слух на имя «Той»: маленькая потоковая модель, звук подаётся порциями из одного потока. Без служб Android: в облаке
 * этот же код проходит часы речи с шумом дороги (tools/wake_bench), там считаются пропуски и ложные срабатывания.
 * Модели лежат в [dir]: в приложении это папка assets, в облаке обычная.
 */
class WakeEar(assets: AssetManager?, dir: String = "models") {
    private val flow = OnlineRecognizer(
        assets,
        OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = Dsp.RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$dir/kws/encoder.int8.onnx",
                    decoder = "$dir/kws/decoder.onnx",
                    joiner = "$dir/kws/joiner.int8.onnx",
                ),
                tokens = "$dir/kws/tokens.txt",
                numThreads = 2,
                modelType = "zipformer2",
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 3.0f, 0.0f),
                rule2 = EndpointRule(true, 1.2f, 0.0f),
                rule3 = EndpointRule(false, 0.0f, 20.0f),
            ),
            enableEndpoint = true,
            // В шуме модель чаще молчит, чем ошибается. Молчание стоит дороже, лишнее отсеет точная модель.
            blankPenalty = 3f,
        ),
    )
    private var stream: OnlineStream? = null
    private var base = 0L // место начала потока в записи, отсчёты
    private val hum = HighPass(250.0)
    private var last: WakeWord.Hit? = null // всё до этого места уже проверено
    private var held: WakeWord.Hit? = null // похоже на имя, фраза дослушивается до конца
    private var heldWords = 0 // столько слов фразы уже проверено

    /**
     * Порция звука в покое. [total]: место её конца в записи. Не null: место, похожее на имя; решение точной модели о нём
     * возвращается в [answer].
     */
    fun hear(voice: FloatArray, total: Long): Found? {
        // Новый поток на каждый отрезок: отметки времени точно считаются от base.
        val s = stream ?: flow.createStream().also { stream = it; base = total - voice.size }
        s.acceptWaveform(voice.copyOf().also { hum.process(it) }, Dsp.RATE)
        while (flow.isReady(s)) flow.decode(s)
        val res = flow.getResult(s)
        if (res.tokens.isNotEmpty()) {
            val words = WakeWord.words(res.tokens, res.timestamps)
            val now = (total - base).toFloat() / Dsp.RATE
            val wait = held
            if (wait != null) {
                // Слова приходят с опозданием, и пауза бывает ложной. Фраза выросла: проверяется ещё раз.
                val long = now - wait.start >= LONG
                if (long || now - words.last().end >= PAUSE && words.size > heldWords) {
                    heldWords = words.size
                    if (long) held = null
                    return found(wait, true)
                }
                if (now - words.last().end < OVER) return null
                held = null
            }
            WakeWord.find(words, now, last)?.let { return found(it, false) }
        }
        if (flow.isEndpoint(s)) drop()
        return null
    }

    private fun found(h: WakeWord.Hit, whole: Boolean): Found {
        last = h
        return Found(base + (h.start * Dsp.RATE).toLong(), h.rest, h.sure, h.call, whole)
    }

    /** Решение о последнем найденном месте. Отказ поток не обрывает: иначе середина чужой фразы станет её началом. */
    fun answer(v: WakeWord.Verdict) {
        when (v) {
            WakeWord.Verdict.YES -> drop()
            WakeWord.Verdict.LATER -> { held = last; heldWords = 0 }
            WakeWord.Verdict.NO -> {}
        }
    }

    fun drop() {
        stream?.release()
        stream = null
        last = null
        held = null
    }

    /** Фраза целиком: запасной путь, когда точной модели нет. */
    fun text(pcm: FloatArray): String {
        val s = flow.createStream()
        return try {
            s.acceptWaveform(pcm, Dsp.RATE)
            s.acceptWaveform(FloatArray(Dsp.RATE / 2), Dsp.RATE)
            s.inputFinished()
            while (flow.isReady(s)) flow.decode(s)
            flow.getResult(s).text.trim()
        } finally {
            s.release()
        }
    }

    fun close() {
        drop()
        flow.release()
    }

    private companion object {
        const val PAUSE = 0.6f // столько тишины после слова: фраза кончилась
        const val OVER = 1.1f // а после такой тишины продолжения уже не будет
        const val LONG = 5f
    }
}

/** Точный слух: GigaAM v3, фраза целиком. */
class ExactEar(assets: AssetManager?, dir: String = "models") {
    private val model = OfflineRecognizer(
        assets,
        OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(model = "$dir/asr/model.int8.onnx"),
                tokens = "$dir/asr/tokens.txt",
                numThreads = 3,
            ),
        ),
    )

    fun text(pcm: FloatArray): String {
        val s = model.createStream()
        return try {
            s.acceptWaveform(pcm, Dsp.RATE)
            model.decode(s)
            model.getResult(s).text.trim()
        } finally {
            s.release()
        }
    }

    fun close() = model.release()
}
