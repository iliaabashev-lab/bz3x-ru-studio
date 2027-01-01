package ru.bz3x.assistant.car

/**
 * Одно нажатие кнопки голоса = один отклик. Событие приходит до четырёх раз: вниз и вверх, коротким и длинным
 * каналом, плюс через службу спецвозможностей. Повторы отсекаются по времени нажатия и паузой [DEBOUNCE_MS].
 */
class KeyFilter {
    private var lastDown = Long.MIN_VALUE
    private var lastAt = Long.MIN_VALUE / 2
    private var lastUp = Long.MIN_VALUE / 2
    private var held = false

    /** [action]: KeyEvent.ACTION_DOWN = 0, ACTION_UP = 1. [now]: монотонные часы, мс. */
    @Synchronized
    fun accept(action: Int, downTime: Long, repeatCount: Int, now: Long): Boolean {
        if (action != 0 && action != 1) return false
        if (repeatCount > 0) return false
        // Отпускание или дубль того же нажатия из другого канала. downTime = 0 служба не заполнила.
        if (downTime > 0 && downTime == lastDown) return false
        if (action == 1) {
            // Без времени нажатия отпускание узнаётся по порядку: оно закрывает предыдущее нажатие, сколько бы его ни держали.
            val release = held && downTime <= 0 || now - lastUp < DEBOUNCE_MS
            held = false
            lastUp = now
            if (release) return false
        }
        if (now - lastAt < DEBOUNCE_MS) return false
        held = action == 0
        lastDown = downTime
        lastAt = now
        return true
    }

    companion object {
        const val DEBOUNCE_MS = 350L
    }
}
