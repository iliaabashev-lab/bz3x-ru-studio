package ru.bz3x.assistant.voice

import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.VehicleExecutor

/**
 * Один ответ на несколько команд: «Хорошо, закрываю окна. И включаю подогрев руля.» Части остаются отдельными
 * предложениями: каждое записано своим куском, поэтому любая связка команд звучит сразу и без нового запроса к облаку.
 */
object Replies {
    private val WITH = mapOf(
        "trunk" to "с багажником", "mirrors_fold" to "с зеркалами", "doors_lock" to "с дверями", "seat_memory" to "с сиденьем", "charge_port_open" to "с лючком", "headlights" to "с фарами",
        "window" to "с окнами", "sunshade" to "со шторкой", "wheel_heat" to "с подогревом руля", "seat_heat" to "с подогревом сиденья", "seat_vent" to "с вентиляцией сиденья",
        "climate_temp" to "с температурой", "climate_ac" to "с кондиционером", "climate_power" to "с климатом", "volume" to "с громкостью", "media" to "с музыкой", "drive_mode" to "с режимом",
        "auto_hold" to "с автоудержанием", "bluetooth" to "с Bluetooth", "open_app" to "с приложением", "navigate" to "с навигатором",
    )
    private const val DONE = "Хорошо, сделал"

    fun failed(name: String) = WITH[name]?.let { "$it не получилось" } ?: "одно не получилось"

    /** Варианты ответа, первый основной. Предложения внутри разделены точкой. */
    fun join(done: List<Pair<CarAction, VehicleExecutor.Result>>): List<String> {
        val all = done.filter { it.second.say.isNotBlank() }
        if (all.isEmpty()) return listOf(DONE)
        if (all.size == 1) return all[0].second.reply.alone
        val good = all.filter { it.second.ok }.map { it.second.reply }.distinctBy { it.next }
        val (facts, acts) = good.partition { it.fact }
        val bad = all.filter { !it.second.ok }.groupBy { it.second.reply.next }
        if (good.isEmpty() && bad.size == 1) return all[0].second.reply.alone
        val first = when {
            acts.isEmpty() -> emptyList()
            acts.size == 1 -> acts[0].alone
            else -> listOf("Хорошо, " + acts[0].next)
        }
        val rest = acts.drop(1).mapIndexed { i, r -> if (i == acts.size - 2) "И ${r.next}" else RuText.upper(r.next) } + facts.map { it.say } +
            bad.values.flatMap { same -> same.map { (if (good.isEmpty()) "" else "а ") + failed(it.first.name) }.distinct().map(RuText::upper) + RuText.upper(same[0].second.reply.next) }
        fun text(parts: List<String>) = parts.joinToString(" ") { it.trim().trimEnd('.') + "." }
        return if (first.isEmpty()) listOf(text(rest)) else first.map { text(listOf(it) + rest) }
    }

    /** Есть ли внутри имя, адрес или другое неповторимое: такую речь незачем хранить вечно. */
    fun once(done: List<Pair<CarAction, VehicleExecutor.Result>>) = done.any { it.second.reply.once }
}
