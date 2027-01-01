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

    @Test fun budgetStopsAtTheLimitAndAfterRefusal() {
        var saved = ""; var t = 1_000_000_000_000L
        fun open() = TtsBudget(3, { saved }, { saved = it }, { t })
        val b = open()
        repeat(3) { assertTrue(b.left() > 0); b.spend() }
        assertEquals(0, b.left())
        assertEquals("перезапуск службы счёт не обнуляет", 0, open().left())
        t += 86_400_000L
        assertEquals(3, open().left())
        val c = open(); c.rest()
        assertEquals(0, open().left())
        t += TtsBudget.REST_MS + 1
        assertEquals(3, open().left())
        t += 10 * 86_400_000L; open().rest(); t -= 9 * 86_400_000L
        assertEquals(0, open().left())
        saved = "мусор|x"; assertEquals(3, open().left())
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

    @Test fun onlyRealSoundGoesToCache() {
        assertTrue(TtsCache.isSound(wav(ShortArray(12000) { (it % 100).toShort() })))
        assertFalse("сырой PCM без заголовка", TtsCache.isSound(ByteArray(24000) { 7 }))
        assertFalse(TtsCache.isSound("{\"error\":\"tts\"}".toByteArray()))
    }

    private fun r(say: String, ok: Boolean = true) = VehicleExecutor.Result(say, ok)

    @Test fun oneAnswerForSeveralCommands() {
        fun join(vararg x: Pair<CarAction, VehicleExecutor.Result>) = Replies.join(x.toList())
        val heat = CarAction("wheel_heat", on = true); val temp = CarAction("climate_temp", 22.0); val win = CarAction("window", 0.0, zone = "all"); val sun = CarAction("sunshade", 100.0)
        assertEquals("Руль грею и ставлю 22", join(heat to r("Руль грею"), temp to r("Ставлю 22")))
        assertEquals("Закрываю окна и открываю шторку", join(win to r("Закрываю"), sun to r("Открываю шторку")))
        assertEquals("Климат включил, ставлю 22 и громче", join(CarAction("climate_power", on = true) to r("Климат включил"), temp to r("Ставлю 22"), CarAction("volume_step", 10.0) to r("Громче")))
        assertEquals("Ставлю 22. Багажник: на ходу не буду, сначала остановитесь.", join(temp to r("Ставлю 22"), CarAction("trunk", text = "open") to r("На ходу не буду, сначала остановитесь", false)))
        assertEquals("Нет связи с машиной", join(heat to r("Нет связи с машиной", false), temp to r("Нет связи с машиной", false)))
        assertEquals("Закрываю", join(win to r("Закрываю")))
    }

    @Test fun warmListIsShort() {
        assertTrue(Phrases.WARM.size in 10..12)
        for (x in Phrases.WARM) { assertTrue(x, x.length <= 40 || x == Phrases.NO_NET || x == Phrases.REPEAT); assertFalse(x, x.any { it.isDigit() }) }
        assertEquals(Phrases.WARM.size, Phrases.WARM.toSet().size)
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
}
