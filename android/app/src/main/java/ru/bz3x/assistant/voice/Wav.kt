package ru.bz3x.assistant.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** WAV 16 бит моно для облака. */
object Wav {
    fun encode(x: FloatArray, rate: Int = Dsp.RATE): ByteArray {
        val pcm = Dsp.toPcm16(x)
        val b = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size * 2)
        pcm.forEach { b.putShort(it) }
        return b.array()
    }
}
