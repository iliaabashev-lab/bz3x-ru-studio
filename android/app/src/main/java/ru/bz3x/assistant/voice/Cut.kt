package ru.bz3x.assistant.voice

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Обработка записей голоса: тишина по краям, одна громкость у обоих голосов, нарезка пачки фраз по паузам и проверка, что
 * сказано именно то, что просили. Вечная полка ошибок не прощает: кривая запись звучала бы годами.
 */
object Cut {
    private const val FRAME_MS = 10
    private const val LOUD = 0.11f         // средняя громкость речи после выравнивания
    private const val PEAK = 0.93f

    private fun frames(pcm: ShortArray, rate: Int): FloatArray {
        val n = rate * FRAME_MS / 1000
        return FloatArray(pcm.size / n) { i ->
            var s = 0.0
            for (k in i * n until (i + 1) * n) { val v = pcm[k] / 32768.0; s += v * v }
            sqrt(s / n).toFloat()
        }
    }

    /** Порог тишины: намного тише обычной громкости этой же записи. */
    private fun floor(f: FloatArray): Float {
        if (f.isEmpty()) return 1f
        val sorted = f.sortedArray()
        return maxOf(sorted[(sorted.size * 0.9).toInt().coerceAtMost(sorted.size - 1)] * 0.06f, 0.0015f)
    }

    private fun part(pcm: ShortArray, rate: Int, from: Int, to: Int): ShortArray {
        val n = rate * FRAME_MS / 1000
        // Начало оставляем с запасом 40 мс, конец 90 мс: глухие согласные тише порога.
        return pcm.copyOfRange(maxOf(0, from * n - rate / 25), minOf(pcm.size, to * n + rate * 9 / 100))
    }

    /** Без тишины по краям и с общей громкостью. Пусто: в записи нет речи. */
    fun clean(s: Wav.Sound): Wav.Sound? {
        val f = frames(s.pcm, s.rate)
        val quiet = floor(f)
        val a = f.indexOfFirst { it > quiet }
        if (a < 0 || f.maxOrNull()!! < 0.004f) return null
        return Wav.Sound(level(part(s.pcm, s.rate, a, f.indexOfLast { it > quiet } + 1), s.rate), s.rate)
    }

    fun level(pcm: ShortArray, rate: Int): ShortArray {
        val f = frames(pcm, rate)
        val quiet = floor(f)
        val voiced = f.filter { it > quiet }
        if (voiced.isEmpty()) return pcm
        val loud = sqrt(voiced.sumOf { (it * it).toDouble() } / voiced.size).toFloat()
        val peak = pcm.maxOf { abs(it.toInt()) } / 32768f
        val gain = (LOUD / loud).coerceIn(0.15f, 4f).coerceAtMost(PEAK / maxOf(peak, 0.001f))
        return if (gain in 0.95f..1.05f) pcm else ShortArray(pcm.size) { (pcm[it] * gain).toInt().coerceIn(-32768, 32767).toShort() }
    }

    /** Пачка фраз, разделённых длинными паузами, режется на отдельные записи. null: пауз не столько или длина не сходится. */
    fun split(s: Wav.Sound, texts: List<String>): List<Wav.Sound>? {
        val f = frames(s.pcm, s.rate)
        val quiet = floor(f)
        val a = f.indexOfFirst { it > quiet }
        val z = f.indexOfLast { it > quiet } + 1
        if (a < 0) return null
        val gaps = ArrayList<IntArray>()
        var from = -1
        for (i in a until z) {
            if (f[i] <= quiet) { if (from < 0) from = i } else if (from >= 0) { if (i - from >= 12) gaps += intArrayOf(from, i); from = -1 }
        }
        val need = texts.size - 1
        if (gaps.size < need) return null
        val byLength = gaps.sortedByDescending { it[1] - it[0] }
        val cuts = byLength.take(need).sortedBy { it[0] }
        if (need > 0) {
            val shortest = cuts.minOf { it[1] - it[0] }
            val inner = byLength.drop(need).firstOrNull()?.let { it[1] - it[0] } ?: 0
            // Пауза между фразами обязана быть заметно длиннее пауз на запятых, иначе граница угадана.
            if (shortest < 35 || shortest < inner * 1.3) return null
        }
        val edges = listOf(a) + cuts.flatMap { listOf(it[0], it[1]) } + z
        val out = texts.indices.map { Wav.Sound(part(s.pcm, s.rate, edges[2 * it], edges[2 * it + 1]), s.rate) }
        if (out.indices.any { !plausible(texts[it], out[it]) }) return null
        return out.map { Wav.Sound(level(it.pcm, it.rate), it.rate) }
    }

    /** Длина записи похожа на длину фразы: лишние слова, обрыв и бормотание выдаёт скорость речи. */
    fun plausible(text: String, s: Wav.Sound): Boolean {
        val letters = text.count { it.isLetter() }
        val sec = s.pcm.size.toDouble() / s.rate
        return letters > 0 && sec > 0.25 && letters / (sec - 0.1) in 5.0..27.0
    }

    /** Той слушает сам себя: [heard] это распознанная запись. Числа сравниваются числами, мелкие ошибки слуха прощаются. */
    fun alike(text: String, heard: String): Boolean {
        val a = RuText.norm(text).replace(" ", "")
        val b = RuText.norm(heard).replace(" ", "")
        if (a.isEmpty() || b.isEmpty()) return false
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val row = IntArray(b.length + 1)
            row[0] = i
            for (j in 1..b.length) row[j] = minOf(prev[j] + 1, row[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = row
        }
        return prev[b.length] <= maxOf(a.length, b.length) * 0.34
    }

    /** Звук к проигрыванию: тишина в начале, чтобы магнитола не съела первый звук, и [tailMs] в конце. */
    fun padded(s: Wav.Sound, tailMs: Int): ShortArray {
        val head = s.rate / 20
        return ShortArray(head + s.pcm.size + s.rate * tailMs / 1000).also { s.pcm.copyInto(it, head) }
    }
}
