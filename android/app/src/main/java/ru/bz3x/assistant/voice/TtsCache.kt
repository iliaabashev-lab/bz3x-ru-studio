package ru.bz3x.assistant.voice

import java.io.File
import java.io.IOException

/** Речь из облака. [voice]: чей это голос; [keep]: записано основной моделью, можно хранить вечно. */
class Speech(val bytes: ByteArray, val voice: String = "", val keep: Boolean = false)

/**
 * Полка с записями голоса на диске, WAV. Полок две: вечная для собственных фраз Тоя ([limit] нет, ничего не стирается) и
 * сменная для погоды, времени и ответов на вопросы, где самые давние уступают место новым. Имя голоса входит в ключ:
 * сменили голос в облаке, и старые записи молчат, но не пропадают.
 */
class TtsCache(private val dir: File, private val limit: Long = Long.MAX_VALUE) {
    private val mark = File(dir, "voice")

    @Volatile var voice: String = try { mark.readText().trim() } catch (_: IOException) { "" }.ifEmpty { VOICE }
        private set

    private fun file(text: String) = File(dir, RuText.cacheKey(voice, text) + EXT)

    /** Звук готов к проигрыванию; испорченный файл убирается и скачается заново. */
    @Synchronized
    fun get(text: String): Wav.Sound? {
        val f = file(text)
        if (f.length() < MIN) return null
        val s = try { Wav.decode(f.readBytes()) } catch (_: IOException) { null }
        if (s == null) f.delete() else f.setLastModified(System.currentTimeMillis())
        return s
    }

    fun has(text: String) = file(text).length() > MIN

    /** Когда запись звучала последний раз; 0: её нет. */
    fun usedAt(text: String) = file(text).lastModified()

    /** false: диск не принял файл. */
    @Synchronized
    fun put(text: String, s: Wav.Sound, by: String): Boolean {
        return try {
            dir.mkdirs()
            if (dir.usableSpace < SPARE) return false // магнитоле место нужнее
            if (by.isNotEmpty() && by != voice) {
                mark.writeText(by)
                voice = by
            }
            val to = file(text)
            val tmp = File(dir, to.name + ".tmp")
            tmp.writeBytes(Wav.encode(s.pcm, s.rate))
            if (!tmp.renameTo(to)) { to.delete(); if (!tmp.renameTo(to)) { tmp.delete(); return false } }
            trim(to)
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun trim(keep: File) {
        if (limit == Long.MAX_VALUE) return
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
        /** Голос Тоя. Тот же назначает worker/index.js, совпадение сверяет android/tools/validate.py. */
        const val VOICE = "gemini/Algenib"
        private const val EXT = ".snd"
        private const val MIN = 400L
        private const val SPARE = 200L * 1024 * 1024
    }
}
