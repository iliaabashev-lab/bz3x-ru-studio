package ru.bz3x.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SpeechTest {
    private fun w(vararg x: Any): List<WakeWord.Word> = x.toList().chunked(3).map { WakeWord.Word(it[0] as String, (it[1] as Number).toFloat(), (it[2] as Number).toFloat()) }

    @Test fun wakesOnlyOnTheName() {
        for (t in listOf("той", "Той, включи климат", "эй той", "привет той открой окно", "слушай той")) assertNotNull(t, WakeWord.after(t))
        for (t in listOf("постой", "пустой багажник", "крутой поворот", "простой вопрос", "золотой", "тойота", "той же дорогой", "той стороной", "по той дороге", "я той", "стой"))
            assertNull(t, WakeWord.after(t))
        assertEquals("включи климат", WakeWord.after("Той, включи климат"))
        assertEquals("", WakeWord.after("Той."))
    }

    @Test fun wakeNeedsPauseInsideSpeech() {
        assertNull(WakeWord.find(w("по", 0.1, 0.3, "той", 0.35, 0.6, "дороге", 0.65, 1.0), 2f))
        assertNull(WakeWord.find(w("мы", 0.1, 0.3, "той", 0.35, 0.6, "включи", 0.65, 1.0), 2f))
        val hit = WakeWord.find(w("ладно", 0.1, 0.5, "той", 1.2, 1.4, "включи", 1.5, 1.9), 2.5f)
        assertEquals(1.2f, hit!!.start, 0.001f)
        assertEquals("включи", hit.rest)
    }

    @Test fun wakeWaitsForTheNextWord() {
        assertNull(WakeWord.find(w("той", 0.5, 0.7), 0.9f))
        assertNotNull(WakeWord.find(w("той", 0.5, 0.7), 1.3f))
        assertEquals(0.1f, WakeWord.find(w("эй", 0.1, 0.3, "той", 0.35, 0.6), 1.5f)!!.start, 0.001f)
    }

    @Test fun tokensBecomeWords() {
        val x = WakeWord.words(arrayOf("▁то", "й", "▁вклю", "чи"), floatArrayOf(0.5f, 0.6f, 0.9f, 1.0f))
        assertEquals(listOf("той", "включи"), x.map { it.text })
        assertEquals(0.9f, x[1].start, 0.001f)
    }

    @Test fun numbers() {
        assertEquals("сделай 22 градуса", RuText.norm("Сделай двадцать два градуса!"))
        assertEquals("23.5", RuText.norm("двадцать три с половиной"))
        assertEquals("поставь 21.5", RuText.norm("поставь 21,5"))
        assertEquals("яркость 70 процентов", RuText.norm("яркость 70%"))
        assertEquals("громкость 100", RuText.norm("громкость сто"))
        assertEquals("1 градус 3 градуса 15 градусов", listOf(1, 3, 15).joinToString(" ") { RuText.deg(it) })
        assertEquals("2,4", RuText.tenth(2.4))
        assertEquals("22", RuText.tenth(22.0))
    }

    @Test fun textForVoice() {
        assertEquals("Завтра минус пять градусов, ветер три метра в секунду", RuText.forSpeech("Завтра -5°C, ветер 3 м/с"))
        assertEquals("Заряд пятьдесят один процент", RuText.forSpeech("**Заряд** 51%"))
        assertEquals("Курс девяносто два с половиной рубля", RuText.forSpeech("Курс 92,5 ₽ https://cbr.ru"))
        assertEquals(listOf("Курс 92.5 рубля.", "Вчера был 91."), RuText.sentences("Курс 92.5 рубля. Вчера был 91."))
    }

    @Test fun cacheKeyIgnoresCaseAndDot() {
        assertEquals(RuText.cacheKey("v", "Готово"), RuText.cacheKey("v", "готово."))
        assertFalse(RuText.cacheKey("v", "Готово") == RuText.cacheKey("v2", "Готово"))
        assertEquals(64, RuText.cacheKey("v", "Готово").length)
    }

    private fun tone(hz: Double, rate: Int, sec: Double, amp: Double = 0.3) = FloatArray((rate * sec).toInt()) { (amp * sin(2 * PI * hz * it / rate)).toFloat() }

    @Test fun resamplerKeepsSpeechAndRemovesAlias() {
        for (rate in listOf(48000, 44100, 32000, 22050, 11025, 8000)) {
            val r = Resampler(rate)
            val x = tone(1000.0, rate, 1.0)
            val out = ArrayList<Float>()
            var i = 0
            while (i < x.size) { val n = minOf(rate / 10, x.size - i); out += r.process(x.copyOfRange(i, i + n)).toList(); i += n }
            assertTrue("$rate: ${out.size}", abs(out.size - 16000) < 120)
            val mid = out.subList(4000, 12000).toFloatArray()
            assertEquals("$rate: уровень", 0.212f, Dsp.rms(mid), 0.01f)
            val jump = (1 until mid.size).maxOf { abs(mid[it] - mid[it - 1]) }
            assertTrue("$rate: шов $jump", jump < 0.13f)
        }
        val alias = Resampler(48000).process(tone(11000.0, 48000, 1.0))
        assertTrue("11 кГц: ${Dsp.rms(alias)}", Dsp.rms(alias.copyOfRange(2000, 14000)) < 0.004f)
    }

    @Test fun highPassCutsRumble() {
        val low = tone(50.0, 16000, 1.0); HighPass().process(low)
        val mid = tone(500.0, 16000, 1.0); HighPass().process(mid)
        assertTrue(Dsp.rms(low.copyOfRange(4000, 16000)) < 0.045f)
        assertEquals(0.212f, Dsp.rms(mid.copyOfRange(4000, 16000)), 0.01f)
    }

    @Test fun agcLiftsQuietAndNeverClips() {
        val agc = SoftAgc()
        var last = FloatArray(0)
        repeat(60) { last = tone(300.0, 16000, 0.05, 0.01).also { x -> agc.process(x) } }
        assertTrue("${Dsp.rms(last)}", Dsp.rms(last) > 0.05f)
        val loud = tone(300.0, 16000, 0.05, 0.99); agc.process(loud)
        assertTrue(Dsp.peak(loud) <= 1f)
    }

    private fun run(v: Vad, x: FloatArray): List<Pair<Int, Vad.Event>> {
        val out = ArrayList<Pair<Int, Vad.Event>>()
        for (i in 0 until x.size / 480) v.frame(x.copyOfRange(i * 480, (i + 1) * 480)).let { if (it != Vad.Event.NONE) out += i * 30 to it }
        return out
    }

    private fun noise(sec: Double, amp: Double): FloatArray { val r = java.util.Random(7); return FloatArray((16000 * sec).toInt()) { (r.nextGaussian() * amp).toFloat() } }

    @Test fun vadClosesAfterTail() {
        val v = Vad(); val bg = noise(2.0, 0.002); v.idle(bg)
        val e = run(v, noise(0.5, 0.002) + tone(300.0, 16000, 1.0, 0.1) + noise(1.5, 0.002))
        assertEquals(Vad.Event.SPEECH, e[0].second)
        val end = e.first { it.second == Vad.Event.END }.first
        assertTrue("конец $end", end in 2150..2400)
        assertTrue(e.any { it.second == Vad.Event.PAUSE })
    }

    @Test fun vadSilenceAndMaximum() {
        val a = run(Vad(), noise(4.0, 0.001)).first()
        assertEquals(Vad.Event.SILENCE, a.second)
        assertTrue("${a.first}", a.first in 3400..3600)
        val b = run(Vad(), tone(300.0, 16000, 10.0, 0.1)).first { it.second == Vad.Event.END }
        assertTrue("${b.first}", b.first in 7900..8300)
    }

    @Test fun vadLearnsRoadNoise() {
        val v = Vad()
        repeat(200) { v.idle(noise(0.03, 0.02)) }
        assertFalse("шум дороги не речь", v.isLoud(0.02f))
        assertTrue(v.isLoud(0.09f))
    }

    @Test fun ringGivesPreRoll() {
        val r = PcmRing(1f)
        repeat(25) { k -> r.add(FloatArray(1600) { k.toFloat() }) }
        assertEquals(40000L, r.total)
        assertEquals(24f, r.since(r.total - 1600)[0], 0f)
        assertEquals(16000, r.since(0).size)
    }

    @Test fun wavHeader() {
        val b = Wav.encode(FloatArray(100) { 0.5f })
        assertEquals(244, b.size)
        assertEquals("RIFF", String(b, 0, 4))
        assertEquals(16000, java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(24))
    }

    @Test fun heardNameIsRemoved() {
        assertEquals("включи климат", WakeWord.stripHeard("то включи климат"))
        assertEquals("закрой окно", WakeWord.stripHeard("эй, твой закрой окно"))
        assertEquals("включи климат", WakeWord.stripHeard("включи климат"))
    }

    @Test fun chimeIsSmoothAndQuiet() {
        val x = ChimeWave.samples(ChimeWave.LISTEN)
        assertEquals(ChimeWave.RATE * 150 / 1000, x.size)
        assertTrue(x.maxOf { abs(it.toInt()) } in 3000..9000)
        assertTrue("щелчок", (1 until x.size).maxOf { abs(x[it] - x[it - 1]) } < 1500)
        assertTrue(abs(x.first().toInt()) < 50 && abs(x.last().toInt()) < 50)
    }

    @Test fun voiceCacheKeepsFreshRecords() {
        val dir = java.nio.file.Files.createTempDirectory("tts").toFile()
        try {
            fun mp3(n: Int, voice: String = "a", keep: Boolean = true) = Speech(ByteArray(n).also { it[0] = 0xFF.toByte(); it[1] = 0xF3.toByte() }, voice, keep)
            val c = TtsCache(dir, 5_000)
            assertNull(c.get("Готово"))
            assertNull("не звук", c.put("Готово", Speech(ByteArray(2_000), "a", true)))
            assertNull("запасной голос", c.put("Готово", mp3(2_000, "b", keep = false)))
            assertNotNull(c.put("Готово", mp3(2_000)))
            assertNotNull("та же фраза с точкой", c.get("готово."))
            dir.listFiles()!!.single { it.name.endsWith(".snd") }.setLastModified(1_000)
            c.put("Включил", mp3(2_000)); c.put("Выключил", mp3(2_000))
            assertEquals(2, c.count())
            assertFalse("старая запись стёрта", c.has("Готово"))
            assertTrue(c.has("Выключил"))
            assertTrue("голос помнится после перезапуска", TtsCache(dir, 5_000).has("Выключил"))
            val wav = Wav.encode(FloatArray(800))
            assertTrue(TtsCache.isSound(wav))
            assertNotNull(c.put("Включил", Speech(wav, "b", true)))
            assertFalse("голос сменился, старые записи не звучат", c.has("Выключил"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
