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
}

interface ChimePort {
    fun listen(after: () -> Unit)
    fun done()
    fun error()
}

interface MouthPort {
    fun say(text: String, speech: Speech?): Boolean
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
