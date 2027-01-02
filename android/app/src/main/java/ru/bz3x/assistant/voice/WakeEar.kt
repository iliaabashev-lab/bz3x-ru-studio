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
    class Found(val at: Long, val rest: String)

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
        ),
    )
    private var stream: OnlineStream? = null
    private var base = 0L // место начала потока в записи, отсчёты

    /** Порция звука в покое. [total]: место её конца в записи. Имя услышано: где оно началось и что сказано после него. */
    fun hear(voice: FloatArray, total: Long): Found? {
        // Новый поток на каждый отрезок: отметки времени точно считаются от base.
        val s = stream ?: flow.createStream().also { stream = it; base = total - voice.size }
        s.acceptWaveform(voice, Dsp.RATE)
        while (flow.isReady(s)) flow.decode(s)
        val res = flow.getResult(s)
        if (res.tokens.isNotEmpty()) {
            val hit = WakeWord.find(WakeWord.words(res.tokens, res.timestamps), (total - base).toFloat() / Dsp.RATE)
            if (hit != null) {
                val at = base + (hit.start * Dsp.RATE).toLong()
                drop()
                return Found(at, hit.rest)
            }
        }
        if (flow.isEndpoint(s)) drop()
        return null
    }

    fun drop() {
        stream?.release()
        stream = null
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
