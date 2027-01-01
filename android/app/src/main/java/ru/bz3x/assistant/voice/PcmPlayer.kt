package ru.bz3x.assistant.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * Вывод PCM 16 бит моно. Буфер всегда кратен кадру: невыровненный и float-буфер на этой магнитоле роняли
 * AudioTrack. Ошибка звука наружу не выходит: возвращается false.
 */
object PcmPlayer {
    private const val FRAME = 2

    /** Блокирует до конца звука. [active] проверяется каждые 20–80 мс: по нему звук обрывается. */
    fun play(pcm: ShortArray, rate: Int, active: () -> Boolean): Boolean {
        if (pcm.isEmpty()) return false
        for (a in listOf(AudioFocusController.SPEECH, AudioFocusController.MEDIA)) {
            if (!active()) return true
            if (once(pcm, rate, a, active)) return true
        }
        return false
    }

    private fun once(pcm: ShortArray, rate: Int, attrs: AudioAttributes, active: () -> Boolean): Boolean {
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
            track.play()
            val step = rate / 25
            var off = 0
            while (off < pcm.size && active()) {
                val n = track.write(pcm, off, minOf(step, pcm.size - off), AudioTrack.WRITE_BLOCKING)
                if (n <= 0) {
                    Diag.err("звук", "AudioTrack write $n")
                    return false
                }
                off += n
            }
            if (active()) {
                track.stop() // доигрывает записанное
                val until = System.nanoTime() + (bytes / FRAME * 1000L / rate + 400) * 1_000_000
                while (active() && track.playbackHeadPosition < off && System.nanoTime() < until) Thread.sleep(20)
            } else {
                track.pause()
                track.flush()
            }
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
