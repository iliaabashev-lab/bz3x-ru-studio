package ru.bz3x.assistant.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams

/**
 * Вывод PCM 16 бит моно. Буфер всегда кратен кадру: невыровненный и float-буфер на этой магнитоле роняли
 * AudioTrack. Ошибка звука наружу не выходит: возвращается false.
 */
object PcmPlayer {
    private const val FRAME = 2

    private const val STALL_MS = 2_000L
    const val HUSH_MS = 20L

    /** Блокирует до конца звука. [active] проверяется каждые 10–40 мс: по нему звук обрывается. false: ничего не прозвучало. */
    fun play(pcm: ShortArray, rate: Int, speed: Float = 1f, active: () -> Boolean): Boolean {
        if (pcm.isEmpty()) return false
        for (a in listOf(AudioFocusController.SPEECH, AudioFocusController.MEDIA)) {
            if (!active()) return true
            if (once(pcm, rate, speed, a, active)) return true
        }
        return false
    }

    private fun once(pcm: ShortArray, rate: Int, speed: Float, attrs: AudioAttributes, active: () -> Boolean): Boolean {
        var track: AudioTrack? = null
        try {
            val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bytes = maxOf(min, rate * FRAME / 4).let { (it + FRAME - 1) / FRAME * FRAME }
            track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bytes)
                .build()
            if (speed != 1f) try { track.playbackParams = PlaybackParams().setSpeed(speed) } catch (_: RuntimeException) {}
            track.play()
            val step = rate / 25
            val silence = ShortArray(step)
            var off = 0
            var head = 0
            var moved = System.nanoTime()
            // Запись без ожидания: зависший вывод магнитолы не держит голос. Конец слышен по счётчику сыгранных
            // кадров; тишина следом проталкивает хвост короче буфера.
            while (active()) {
                val n = if (off < pcm.size) track.write(pcm, off, minOf(step, pcm.size - off), AudioTrack.WRITE_NON_BLOCKING)
                else track.write(silence, 0, step, AudioTrack.WRITE_NON_BLOCKING)
                if (n < 0) {
                    Diag.err("звук", "AudioTrack write $n")
                    return head > rate / 3
                }
                if (off < pcm.size) off += n
                val now = track.playbackHeadPosition
                if (now != head) { head = now; moved = System.nanoTime() }
                if (off >= pcm.size && head >= off) break
                if (System.nanoTime() - moved > STALL_MS * 1_000_000) {
                    Diag.err("звук", "вывод $rate Гц стоит, остановлен сторожем")
                    return head > rate / 3
                }
                if (n == 0 || off >= pcm.size) Thread.sleep(10)
            }
            if (!active()) { // оборвали на полуслове: громкость уводится в ноль, иначе в динамиках щелчок
                track.setVolume(0f)
                Thread.sleep(HUSH_MS)
            }
            track.pause()
            track.flush()
            return true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return true
        } catch (e: RuntimeException) {
            Diag.err("звук", "AudioTrack $rate Гц: ${e.javaClass.simpleName} ${e.message}")
            return false
        } finally {
            try { track?.release() } catch (_: RuntimeException) {}
        }
    }
}
