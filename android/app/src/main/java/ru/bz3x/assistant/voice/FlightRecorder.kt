package ru.bz3x.assistant.voice

import java.util.Locale

/**
 * Чёрный ящик: последние [SIZE] обращений по этапам, только в памяти. На выезде читается командой
 * `deploy_toy.py --history`, через StatusReceiver с правом DUMP. Ключей и координат здесь нет.
 */
class FlightRecorder(private val clock: () -> Long = System::currentTimeMillis, private val tick: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** Одно обращение. Поля заполняют разные потоки, каждый свои. */
    inner class Flight(val trigger: String) {
        val at = clock()
        private val start = tick()
        @Volatile var rms = 0f
        @Volatile var recMs = 0
        @Volatile var sttMs = 0
        @Volatile var local = ""
        @Volatile var route = ""
        @Volatile var cloud = ""
        @Volatile var cloudMs = 0
        @Volatile var path = ""
        @Volatile var carMs = 0
        @Volatile var said = ""
        @Volatile var voice = ""
        /** От конца фразы до начала ответа. */
        @Volatile var waitMs = 0
        @Volatile var error = ""
        @Volatile var end = ""
        @Volatile var totalMs = 0
        private val done = ArrayList<String>()
        private var heardAt = 0L

        fun heard() { heardAt = tick() }
        fun answering() { if (waitMs == 0 && heardAt > 0) waitMs = (tick() - heardAt).toInt() }
        fun action(a: String, ok: Boolean, say: String) = synchronized(done) { done += "$a=" + if (ok) "ok" else "отказ ($say)" }

        /** Закрывается один раз: первая причина верная. */
        fun close(why: String) {
            if (end.isNotEmpty()) return
            end = why
            totalMs = (tick() - start).toInt()
        }

        fun row(): Map<String, String> = linkedMapOf(
            "at" to at.toString(), "by" to trigger, "rms" to String.format(Locale.US, "%.4f", rms), "rec" to recMs.toString(), "stt" to sttMs.toString(),
            "local" to local, "route" to route, "path" to path, "cloud" to cloud, "cloud_ms" to cloudMs.toString(),
            "acts" to synchronized(done) { done.joinToString(", ") }, "car_ms" to carMs.toString(), "wait_ms" to waitMs.toString(),
            "said" to said, "voice" to voice, "err" to error, "end" to end.ifEmpty { "идёт" }, "total_ms" to totalMs.toString(),
        )
    }

    private val rows = ArrayDeque<Flight>()

    @Synchronized
    fun open(trigger: String): Flight = Flight(trigger).also {
        rows.addLast(it)
        while (rows.size > SIZE) rows.removeFirst()
    }

    @Synchronized
    fun count() = rows.size

    /** JSON в одну строку, свежие в конце. Кавычек и обратных черт внутри значений нет: строка проходит через `am broadcast`. */
    fun dump(): String {
        val copy = synchronized(this) { rows.toList() }
        return copy.joinToString(",", "[", "]") { f -> f.row().entries.joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"${clean(v)}\"" } }
    }

    private fun clean(s: String) = s.take(MAX_TEXT).map { if (it == '"') '\'' else if (it == '\\' || it < ' ') ' ' else it }.joinToString("")

    companion object {
        const val SIZE = 20
        private const val MAX_TEXT = 240
    }
}
