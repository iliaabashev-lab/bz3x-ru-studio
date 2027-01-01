package ru.bz3x.assistant.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** WAV 16 бит моно: запись фразы для облака и разбор речи, которую облако прислало. */
object Wav {
    class Sound(val pcm: ShortArray, val rate: Int)

    fun encode(x: FloatArray, rate: Int = Dsp.RATE): ByteArray {
        val pcm = Dsp.toPcm16(x)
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
}
