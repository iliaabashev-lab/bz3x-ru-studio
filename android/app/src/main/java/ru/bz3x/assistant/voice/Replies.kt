package ru.bz3x.assistant.voice

import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.VehicleExecutor

/** Один короткий ответ на несколько команд: «Руль грею и ставлю 22». */
object Replies {
    // В одиночку «Закрываю» понятно, рядом с другой командой нужно назвать, что именно.
    private fun named(a: CarAction, say: String): String {
        if (a.name != "window") return say
        val what = if (a.zone in setOf("all", "front", "rear")) "окна" else "окно"
        return if (say == "Закрываю" || say == "Открываю") "$say $what" else say
    }

    private val SUBJECT = mapOf(
        "trunk" to "Багажник", "mirrors_fold" to "Зеркала", "doors_lock" to "Двери", "seat_memory" to "Сиденье", "charge_port_open" to "Лючок", "headlights" to "Фары",
        "window" to "Окна", "sunshade" to "Шторка", "wheel_heat" to "Руль", "seat_heat" to "Подогрев", "seat_vent" to "Вентиляция", "climate_temp" to "Температура",
        "climate_ac" to "Кондиционер", "climate_power" to "Климат", "volume" to "Громкость", "media" to "Музыка", "drive_mode" to "Режим", "auto_hold" to "Автоудержание",
    )

    private fun lower(s: String) = if (s.length > 1 && s[0] in 'А'..'Я' && s[1] in 'а'..'я') s[0].lowercase() + s.substring(1) else s

    fun join(done: List<Pair<CarAction, VehicleExecutor.Result>>): String {
        if (done.size < 2) return done.firstOrNull()?.second?.say?.ifBlank { null } ?: "Готово"
        val good = done.filter { it.second.ok }.map { (a, r) -> named(a, r.say).trim().trimEnd('.') }.filter { it.isNotEmpty() }.distinct()
        val bad = done.filter { !it.second.ok }.groupBy({ it.second.say.trim().trimEnd('.') }, { SUBJECT[it.first.name] })
            .map { (why, who) -> who.filterNotNull().distinct().let { if (it.isEmpty() || good.isEmpty() && done.all { d -> d.second.say == done[0].second.say }) why else it.joinToString(" и ") { s -> if (s == it[0]) s else lower(s) } + ": " + lower(why) } }
        // Части со своими запятыми и длинные читаются отдельными предложениями.
        val simple = good.size < 2 || good.all { it.length <= 40 && it.none { c -> c in ",.!?:" } }
        val yes = when {
            good.isEmpty() -> emptyList()
            simple -> listOf((listOf(good[0]) + good.drop(1).map(::lower)).let { if (it.size < 2) it[0] else it.dropLast(1).joinToString(", ") + " и " + it.last() })
            else -> good
        }
        val parts = yes + bad
        return if (parts.size < 2) parts.firstOrNull() ?: "Готово" else parts.joinToString(" ") { "$it." }
    }
}
