package ru.bz3x.assistant.voice

/**
 * Сторож нулей. На этой магнитоле встроенные эхо- и шумоподавление поверх источника 1 иногда гасят вход до
 * сплошных нулей. Полсекунды нулей при включённой обработке: обработку снять. Полторы секунды без неё: виноват
 * сам вход, открыть его на другой частоте.
 */
class MicGuard(private val rate: Int, private val effects: Boolean) {
    enum class Verdict { OK, DROP_EFFECTS, REOPEN }

    private var zeros = 0

    /** [n] отсчётов с наибольшим значением [peak] (0..32768). */
    fun feed(n: Int, peak: Int): Verdict {
        if (peak > SILENT_PEAK) {
            zeros = 0
            return Verdict.OK
        }
        zeros += n
        val ms = zeros * 1000L / rate
        return when {
            effects && ms >= EFFECTS_MS -> Verdict.DROP_EFFECTS
            !effects && ms >= INPUT_MS -> Verdict.REOPEN
            else -> Verdict.OK
        }
    }

    companion object {
        /** Живой вход всегда дрожит хотя бы на пару единиц; ±1 даёт и мёртвый. */
        const val SILENT_PEAK = 1
        const val EFFECTS_MS = 500
        const val INPUT_MS = 1_500
    }
}
