package ru.bz3x.assistant.voice

import ru.bz3x.assistant.car.AppActions
import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.VehicleExecutor
import java.util.concurrent.Future

/** Что нужно разговору от системы. В машине за этим стоят Android и службы, в тестах заглушки. */
interface FocusPort {
    fun inCall(): Boolean
    fun take(): Boolean
    fun drop()
    /** Звук отобрал звонок или другая программа. */
    fun onLoss(f: () -> Unit) {}
}

interface MicPort {
    val ring: PcmRing
    var wanted: Boolean
    /** Средняя громкость входа, для чёрного ящика. */
    val rms: Float get() = 0f
    fun deafen()
    fun hearAfter(ms: Long)
}

interface SttPort {
    val wakeReady: Boolean
    fun loadWake()
    fun feed(voice: FloatArray, total: Long)
    fun restart()
    fun decode(pcm: FloatArray): Future<String>
    /** Услышать место с именем ещё раз точной моделью. null: она не готова или магнитола перегрета. */
    fun confirm(pcm: FloatArray): Future<String>? = null
}

interface ChimePort {
    fun listen(after: () -> Unit)
    fun done()
    fun error()
}

/**
 * Что известно о фразе. [speech]: речь уже приехала с ответом. [tried]: облако её не озвучило, переспрашивать незачем;
 * [waitS]: его норма кончилась на столько секунд. [own]: постоянная фраза Тоя, запись хранится вечно.
 */
class Take(val speech: Speech? = null, val tried: Boolean = false, val waitS: Int = 0, val own: Boolean = true)

interface MouthPort {
    fun say(text: String, take: Take = Take()): Boolean
    /** Какой из равных вариантов сказать: тот, что уже записан и давно не звучал. */
    fun choose(options: List<String>): String = options[0]
    fun stop()
    fun warm()
    /** Чем прозвучала последняя фраза: cache, cloud, local, none. */
    val last: String get() = ""
}

interface CloudPort {
    /** [history]: о чём говорили только что, по порядку. */
    fun turn(pcm: FloatArray, text: String, t: VehicleExecutor.Telemetry, history: List<DialogMemory.Line>): CloudClient.Turn
    fun abort()
    fun refreshCity()
    /** Поднять соединение заранее, пока водитель говорит. */
    fun prewarm() {}
}

interface CarPort {
    fun run(a: CarAction): VehicleExecutor.Result
    fun telemetry(): VehicleExecutor.Telemetry
    fun dial(c: AppActions.Contact): VehicleExecutor.Result
    /** Диалог открыт: кнопка на руле слушается и на сцене диалога. */
    fun dialog(on: Boolean)
}

interface MemoryPort {
    val wake: Boolean
    /** Запомнить адрес или навигатор; возвращает, что сказать. */
    fun keep(field: String, value: String): String
}
