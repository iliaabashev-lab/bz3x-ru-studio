package ru.bz3x.assistant.voice

import java.io.File
import java.io.IOException

/** Речь из облака. [voice]: чей это голос; [keep]: это основной голос, запись можно оставить на будущее. */
class Speech(val bytes: ByteArray, val voice: String = "", val keep: Boolean = false)

/**
 * Записи облачного голоса на диске. Самые давние стираются, когда папка больше [limit] байт.
 * Голос назначает облако: после его смены старые записи не звучат, чтобы Той не говорил двумя голосами.
 */
class TtsCache(private val dir: File, private val limit: Long = 50L * 1024 * 1024) {
    private val mark = File(dir, "voice")

    @Volatile var voice: String = try { mark.readText().trim() } catch (_: IOException) { "" }
        private set

    private fun file(text: String) = File(dir, RuText.cacheKey(voice, text) + EXT)

    @Synchronized
    fun get(text: String): File? = file(text).takeIf { it.length() > MIN }?.also { it.setLastModified(System.currentTimeMillis()) }

    fun has(text: String) = file(text).length() > MIN

    /** null: запись не для хранения, это не звук или диск не принял файл. */
    @Synchronized
    fun put(text: String, s: Speech): File? {
        if (!s.keep || !isSound(s.bytes)) return null
        return try {
            dir.mkdirs()
            if (s.voice != voice) {
                mark.writeText(s.voice)
                voice = s.voice
            }
            val to = file(text)
            val tmp = File(dir, to.name + ".tmp")
            tmp.writeBytes(s.bytes)
            if (!tmp.renameTo(to)) { to.delete(); if (!tmp.renameTo(to)) { tmp.delete(); return null } }
            trim(to)
            to
        } catch (_: IOException) {
            null
        }
    }

    private fun trim(keep: File) {
        val all = (dir.listFiles { f -> f != mark } ?: return).sortedBy { it.lastModified() }
        var size = all.sumOf { it.length() }
        for (f in all) {
            if (size <= limit) return
            if (f == keep) continue
            size -= f.length()
            f.delete()
        }
    }

    fun count() = dir.listFiles { f -> f.name.endsWith(EXT) }?.size ?: 0

    companion object {
        private const val EXT = ".snd"
        private const val MIN = 400L

        /** MP3 (голос Azure) или WAV (голос Gemini). */
        fun isSound(b: ByteArray): Boolean {
            if (b.size <= MIN) return false
            if (Wav.isWav(b)) return Wav.decode(b) != null
            return (b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) ||
                (b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0)
        }
    }
}
