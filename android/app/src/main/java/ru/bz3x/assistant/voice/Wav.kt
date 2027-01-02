package ru.bz3x.assistant.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** WAV 16 бит моно: запись фразы для облака и разбор речи, которую облако прислало. */
object Wav {
    class Sound(val pcm: ShortArray, val rate: Int)

    fun encode(x: FloatArray, rate: Int = Dsp.RATE) = encode(Dsp.toPcm16(x), rate)

    fun encode(pcm: ShortArray, rate: Int): ByteArray {
        val b = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size * 2)
        pcm.forEach { b.putShort(it) }
        return b.array()
    }

    private fun tag(b: ByteArray, at: Int, s: String) = b.size >= at + 4 && s.indices.all { b[at + it] == s[it].code.toByte() }

    fun isWav(b: ByteArray) = tag(b, 0, "RIFF") && tag(b, 8, "WAVE")

    /** null: это не WAV PCM 16 бит моно. Лишние блоки пропускаются, длина больше файла или 0xFFFFFFFF обрезается по файлу. */
    fun decode(b: ByteArray): Sound? {
        if (!isWav(b)) return null
        val d = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        var rate = 0
        while (at + 8 <= b.size) {
            val size = d.getInt(at + 4).toLong() and 0xFFFFFFFFL
            val body = at + 8
            if (tag(b, at, "fmt ")) {
                if (size < 16 || body + 16 > b.size) return null
                val ok = d.getShort(body).toInt() == 1 && d.getShort(body + 2).toInt() == 1 && d.getShort(body + 14).toInt() == 16
                rate = d.getInt(body + 4)
                if (!ok || rate !in 8_000..48_000) return null
            } else if (tag(b, at, "data")) {
                if (rate == 0) return null
                val n = (minOf(size, (b.size - body).toLong()) / 2).toInt()
                return if (n == 0) null else Sound(ShortArray(n) { d.getShort(body + it * 2) }, rate)
            }
            val next = body + size + (size and 1)
            if (next > b.size) return null
            at = next.toInt()
        }
        return null
    }

    /**
     * Ответ Google как есть, без разбора в воркере: у бесплатного воркера 10 мс процессора, а пачка фраз весит полтора
     * мегабайта. Звук лежит в самом длинном поле "data": готовый WAV или отсчёты 16 бит с частотой в типе.
     */
    fun fromGoogle(body: ByteArray): Sound? {
        val key = "\"data\"".toByteArray()
        var best = 0 to 0
        var i = 0
        while (i <= body.size - key.size) {
            if (body[i] != key[0] || !key.indices.all { body[i + it] == key[it] }) { i++; continue }
            var a = i + key.size
            while (a < body.size && body[a].toInt().toChar() in " :\r\n\t") a++
            i = a
            if (a >= body.size || body[a] != '"'.code.toByte()) continue
            var z = ++a
            while (z < body.size && body[z] != '"'.code.toByte()) z++
            if (z < body.size && z - a > best.second - best.first) best = a to z
            i = z
        }
        if (best.second - best.first < 600) return null
        val raw = try { java.util.Base64.getDecoder().decode(body.copyOfRange(best.first, best.second)) } catch (_: IllegalArgumentException) { return null }
        if (isWav(raw)) return decode(raw)
        val head = String(body, maxOf(0, best.first - 300), minOf(300, best.first)) + String(body, best.second, minOf(300, body.size - best.second))
        if (!Regex("audio/(?:l16|pcm|raw)", RegexOption.IGNORE_CASE).containsMatchIn(head)) return null
        val rate = Regex("rate=(\\d+)").find(head)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 8_000..48_000 } ?: 24_000
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        return Sound(ShortArray(raw.size / 2) { b.getShort(it * 2) }, rate)
    }
}
