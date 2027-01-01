package ru.bz3x.assistant.voice

import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Сигналы «слушаю», «готово», «ошибка». Звук лежит в памяти, поток не ждёт окончания. */
class VoiceChimes : ChimePort {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "toy-chime").apply { priority = Thread.MAX_PRIORITY } }
    private val listen = ChimeWave.samples(ChimeWave.LISTEN)
    private val done = ChimeWave.samples(ChimeWave.DONE)
    private val error = ChimeWave.samples(ChimeWave.ERROR, 110)

    override fun listen(after: () -> Unit) = play(listen, after)
    override fun done() = play(done) {}
    override fun error() = play(error) {}

    private fun play(pcm: ShortArray, after: () -> Unit) {
        try {
            worker.execute {
                try { PcmPlayer.play(pcm, ChimeWave.RATE) { true } } finally { after() }
            }
        } catch (_: RejectedExecutionException) {
            after()
        }
    }

    fun close() { worker.shutdownNow() }
}
