package ru.bz3x.assistant.voice

/**
 * Где началась и закончилась фраза. Порог плавает вместе с шумом салона (скользящее среднее по тихим кадрам).
 * Ждёт речь до [waitMs], закрывает фразу через [tailMs] тишины, режет на [maxMs].
 */
class Vad(
    private val waitMs: Int = 3_500,
    private val tailMs: Int = 750,
    private val maxMs: Int = 8_000,
) {
    enum class Event { NONE, SPEECH, PAUSE, END, SILENCE }

    var noise = START_NOISE
        private set
    var speech = false
        private set
    private var clock = 0
    private var loud = 0
    private var quiet = 0
    private var spokenAt = 0
    private var paused = false

    /** Новая фраза. Оценка шума сохраняется: она относится к салону, а не к фразе. */
    fun reset(alreadySpeaking: Boolean = false) {
        speech = alreadySpeaking
        clock = 0
        loud = 0
        quiet = 0
        spokenAt = 0
        paused = false
    }

    /** Взять оценку шума, накопленную между фразами. */
    fun adopt(other: Vad) { noise = other.noise }

    /** Фон между фразами: учит шум салона, событий не даёт. */
    fun idle(x: FloatArray, n: Int = x.size) = learn(Dsp.rms(x, n))

    fun isLoud(rms: Float) = rms > threshold()
    private fun threshold() = maxOf(noise * RATIO, MIN_LEVEL)

    private fun learn(rms: Float) {
        // Вниз быстро, вверх медленно: речь не принимается за новый шум.
        noise += (rms - noise) * if (rms < noise) 0.2f else if (isLoud(rms)) 0.002f else 0.05f
        noise = noise.coerceIn(0.0002f, 0.08f)
    }

    /** Кадр 10–100 мс. PAUSE приходит один раз на паузу: пора заранее начать распознавание. */
    fun frame(x: FloatArray, n: Int = x.size): Event {
        val ms = n * 1000 / Dsp.RATE
        val rms = Dsp.rms(x, n)
        clock += ms
        if (isLoud(rms)) {
            loud += ms
            quiet = 0
            paused = false
            if (!speech && loud >= START_MS) {
                speech = true
                spokenAt = clock
                return Event.SPEECH
            }
        } else {
            learn(rms)
            quiet += ms
            if (quiet >= 200) loud = 0
        }
        if (!speech) return if (clock >= waitMs) Event.SILENCE else Event.NONE
        if (quiet >= tailMs || clock - spokenAt >= maxMs) return Event.END
        if (quiet >= PAUSE_MS && !paused) {
            paused = true
            return Event.PAUSE
        }
        return Event.NONE
    }

    companion object {
        const val PAUSE_MS = 300
        private const val START_MS = 90
        private const val RATIO = 2.8f
        private const val MIN_LEVEL = 0.0012f
        private const val START_NOISE = 0.002f
    }
}
