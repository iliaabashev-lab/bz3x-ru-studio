package ru.bz3x.assistant.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.VehicleExecutor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Мелкие части голоса: сторож микрофона, норма озвучки, память разговора, звук WAV, общий ответ. */
class PartsTest {
    @Test fun zerosWithEffectsDropThemInHalfASecond() {
        val g = MicGuard(48000, true)
        repeat(16) { assertEquals(MicGuard.Verdict.OK, g.feed(1440, 0)) } // 480 мс
        assertEquals(MicGuard.Verdict.DROP_EFFECTS, g.feed(1440, 1))
        val live = MicGuard(48000, true)
        repeat(200) { assertEquals(MicGuard.Verdict.OK, live.feed(1440, if (it % 16 == 15) 2 else 0)) }
    }

    @Test fun zerosWithoutEffectsReopenTheInput() {
        for (rate in listOf(16000, 44100, 8000)) {
            val g = MicGuard(rate, false)
            var ms = 0
            while (g.feed(rate * 30 / 1000, 0) == MicGuard.Verdict.OK) ms += 30
            assertTrue("$rate: $ms", ms in 1400..1530)
        }
    }

    @Test fun memoryLivesFortyFiveSeconds() {
        var t = 0L
        val m = DialogMemory { if (t < 0) 10 else t + 1_000_000 }
        fun texts() = m.recent().map { it.role[0] + ":" + it.text }
        m.keep("погода", "ясно", true); t = 20_000
        m.keep("матч", "Зенит", true); t = 30_000
        m.keep("счёт", "2:1", true)
        assertEquals(listOf("u:матч", "m:Зенит", "u:счёт", "m:2:1"), texts())
        m.keep("громче", "Громче", false)
        assertEquals("u:громче", texts()[4])
        t = 64_999; assertEquals(6, m.recent().size)
        t = 65_001; assertEquals(4, m.recent().size)
        t = 75_001; assertTrue(m.recent().isEmpty())
        t = -1; assertTrue("часы ушли назад", m.recent().isEmpty())
        m.keep("", "x", true); m.keep("x", " ", true); assertTrue(m.recent().isEmpty())
    }

    /** Заголовок ровно такой, какой пишет worker/index.js для Gemini TTS. */
    private fun wav(pcm: ShortArray, rate: Int = 24000, size: Int = pcm.size * 2, extra: ByteArray = ByteArray(0)): ByteArray {
        val b = ByteBuffer.allocate(44 + extra.size + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put(extra).put("data".toByteArray()).putInt(size)
        pcm.forEach { b.putShort(it) }
        return b.array()
    }

    @Test fun cloudWavIsReadExactly() {
        val pcm = shortArrayOf(0, 1, -1, 32767, -32768, 1234)
        val s = Wav.decode(wav(pcm))!!
        assertEquals(24000, s.rate); assertArrayEquals(pcm, s.pcm)
        val list = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).put("LIST".toByteArray()).putInt(4).putInt(7).array()
        assertArrayEquals("лишний блок пропускается", pcm, Wav.decode(wav(pcm, extra = list))!!.pcm)
        assertArrayEquals("длина в заголовке больше файла", pcm, Wav.decode(wav(pcm, size = 1_000_000))!!.pcm)
        for (bad in listOf(ByteArray(0), ByteArray(44), "RIFF".toByteArray(), wav(pcm).copyOf(30), wav(pcm, rate = 0))) assertNull(Wav.decode(bad))
    }

    private fun r(say: Reply, ok: Boolean = true) = VehicleExecutor.Result(say, ok)

    @Test fun oneAnswerForSeveralCommands() {
        fun join(vararg x: Pair<CarAction, VehicleExecutor.Result>) = Replies.join(x.toList())[0]
        val heat = CarAction("wheel_heat", on = true) to r(Lines.power(true, "подогрев руля")); val temp = CarAction("climate_temp", 22.0) to r(Lines.temp(22.0, false))
        val win = CarAction("window", 0.0, zone = "all") to r(Lines.window("all", 0)); val trunk = CarAction("trunk", text = "open") to r(Lines.PARK, false)
        assertEquals("Хорошо, сейчас закрою окна", join(win))
        assertEquals("Конечно, включаю подогрев руля", join(heat))
        assertEquals("Сделал, поставил 22 градуса", join(temp))
        assertEquals("Хорошо, закрываю окна. И включаю подогрев руля.", join(win, heat))
        assertEquals("Хорошо, закрываю окна. Включаю подогрев руля. И ставлю 22 градуса.", join(win, heat, temp))
        assertEquals("Сделал, поставил 22 градуса. А с багажником не получилось. На ходу нельзя, сначала остановитесь.", join(temp, trunk))
        val lost = r(Lines.NO_LINK, false)
        assertEquals("одна причина говорится один раз", Lines.NO_LINK.say, join(heat.first to lost, temp.first to lost))
        assertEquals("Хорошо, сделал", Replies.join(emptyList())[0])
        // Показания всегда последними: «Хорошо, закрываю окна. Батарея заряжена на 51 процент.»
        assertTrue(join(CarAction("car_status", text = "battery") to r(Lines.battery(51)), win).endsWith("51 процент."))
    }

    @Test fun resamplerHasNoSeams() {
        for (rate in listOf(48000, 44100, 32000)) {
            val x = FloatArray(rate) { i -> (0.99 * Math.sin(2 * Math.PI * 300 * i / rate)).toFloat() }
            val whole = Resampler(rate).process(x.copyOf())
            val cut = Resampler(rate); val parts = ArrayList<Float>(); var i = 0; var n = 7
            while (i < x.size) { val k = minOf(n, x.size - i); parts += cut.process(x.copyOfRange(i, i + k)).toList(); i += k; n = n * 31 % 997 + 1 }
            assertTrue("$rate: ${whole.size} и ${parts.size}", Math.abs(whole.size - parts.size) <= 1)
            for (j in 0 until minOf(whole.size, parts.size)) assertEquals("$rate, отсчёт $j", whole[j], parts[j], 1e-5f)
            assertTrue("$rate: без перегрузки", whole.all { Math.abs(it) <= 1.02f })
        }
    }

    @Test fun hungConnectionIsOvertakenByTheNext() {
        val net = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        val hang = java.util.concurrent.CountDownLatch(1)
        val n = java.util.concurrent.atomic.AtomicInteger()
        val d = Dial(net, 60, 5) { if (n.incrementAndGet() <= 2) { hang.await(); throw java.io.IOException("поздно") } }
        val from = System.nanoTime()
        val first = d.start()
        assertTrue("идущий дозвон не повторяется", first === d.start())
        assertTrue(d.ready(3_000))
        assertTrue("два зависших не держат", (System.nanoTime() - from) / 1_000_000 < 2_500)
        // На загруженной машине следующий дозвон успевает начаться, пока третий ещё отвечает.
        assertTrue("попыток ${n.get()}", n.get() in 3..5)
        hang.countDown()
        val bad = java.util.concurrent.atomic.AtomicInteger()
        assertFalse(Dial(net, 5, 4) { bad.incrementAndGet(); throw java.io.IOException("нет сети") }.ready(3_000))
        assertEquals(4, bad.get())
        assertFalse("дольше срока не ждём", Dial(net, 30, 2) { Thread.sleep(2_000) }.ready(100))
        net.shutdownNow()
        assertFalse("служба закрыта", Dial(net) {}.ready(100))
    }
}
