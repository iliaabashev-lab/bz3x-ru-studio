package ru.bz3x.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.VehicleExecutor
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Голос: что звучит и откуда, запас записей, норма облака, нарезка пачек, тексты и ударения. */
class VoiceTest {
    init { Diag.log = { _, _ -> } }

    private fun tone(sec: Double, amp: Double = 0.2, rate: Int = 24000) = ShortArray((sec * rate).toInt()) { (amp * 32767 * sin(2 * PI * 180 * it / rate)).toInt().toShort() }
    private fun quiet(sec: Double, rate: Int = 24000) = ShortArray((sec * rate).toInt())
    /** «Речь» нужной длины: 14 букв в секунду. */
    private fun voiced(text: String, amp: Double = 0.2) = tone(text.count { it.isLetter() } / 14.0 + 0.1, amp)
    private fun sound(vararg x: ShortArray) = Wav.Sound(x.fold(ShortArray(0)) { a, b -> a + b }, 24000)
    private fun temp() = Files.createTempDirectory("toy").toFile().also { it.deleteOnExit() }

    private inner class World(override val mode: String = "auto") : Speaker.Out {
        var clock = 1_000_000_000_000L
        val log = ArrayList<String>()
        val kept = ArrayList<String>()
        val wishes = ArrayList<String>()
        var delay = 0L
        var keep = true
        var answer: (String) -> CloudClient.Voice = { CloudClient.Voice(Speech(Wav.encode(voiced(it), 24000), TtsCache.VOICE, keep), 200) }
        val cache = TtsCache(File(temp(), "v")); val once = TtsCache(File(temp(), "o"), 40_000_000)
        val gate = VoiceGate(now = { clock })
        override var online = true
        override fun play(pcm: ShortArray, rate: Int, active: () -> Boolean): Boolean { synchronized(log) { log += "звук" }; return true }
        override fun local(text: String, active: () -> Boolean): Boolean { synchronized(log) { log += "офлайн: $text" }; return true }
        override fun fetch(text: String): CloudClient.Voice { synchronized(log) { log += "сеть: $text" }; Thread.sleep(delay); return answer(text) }
        override fun promote(text: String, s: Wav.Sound, voice: String) { kept += text; cache.put(text, s, voice) }
        override fun wish(text: String) { wishes += text }
        val speaker = Speaker(cache, once, gate, Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }, this)
        fun say(text: String, take: Take = Take(), active: () -> Boolean = { true }): List<String> { log.clear(); assertTrue(speaker.say(RuText.forSpeech(text), take, active)); return synchronized(log) { log.toList() } }
        fun record(text: String) = cache.put(text, Wav.Sound(voiced(text), 24000), TtsCache.VOICE)
    }

    // ---------- порядок голосов ----------

    @Test fun recordedPhraseNeedsNothing() {
        val w = World(); w.record("Конечно, включаю кондиционер."); w.online = false
        assertEquals(listOf("звук"), w.say("Конечно, включаю кондиционер"))
        assertEquals("cache", w.speaker.last)
    }

    @Test fun newPhraseComesOnceAndStaysForever() {
        val w = World()
        assertEquals(listOf("сеть: Хорошо, ставлю двадцать два градуса.", "звук"), w.say("Хорошо, ставлю 22 градуса"))
        assertEquals("cloud", w.speaker.last); assertEquals(1, w.kept.size)
        assertEquals("второй раз сеть не нужна", listOf("звук"), w.say("Хорошо, ставлю 22 градуса"))
        assertEquals("cache", w.speaker.last)
        // Голос прежних моделей живёт только на сменной полке, разовые ответы тоже.
        val old = World().apply { keep = false }; old.say("Хорошо, не звоню"); assertTrue(old.kept.isEmpty()); assertEquals(listOf("звук"), old.say("Хорошо, не звоню"))
        val name = World(); name.say("Сейчас 14:05", Take(own = false)); assertTrue(name.kept.isEmpty()); assertTrue(name.wishes.isEmpty())
    }

    @Test fun noNetworkMeansOfflineVoiceAtOnce() {
        val w = World(); w.online = false
        assertEquals(listOf("офлайн: Хорошо, не звоню"), w.say("Хорошо, не звоню"))
        assertEquals("local", w.speaker.last); assertEquals("эта фраза записывается первой", listOf("Хорошо, не звоню."), w.wishes)
    }

    @Test fun refusalIsRememberedUntilItsTime() {
        val w = World(); w.answer = { CloudClient.Voice(null, 429, 37) }
        assertEquals(listOf("сеть: Хорошо, не звоню.", "офлайн: Хорошо, не звоню"), w.say("Хорошо, не звоню"))
        assertEquals("до срока облако не спрашивается", listOf("офлайн: Хорошо, не звоню"), w.say("Хорошо, не звоню"))
        w.clock += 38_000; assertEquals(2, w.say("Хорошо, не звоню").size)
        // Срок пришёл вместе с ответом на вопрос, а речь нет: второго запроса тоже не будет.
        val t = World(); assertEquals(listOf("офлайн: Сейчас ясно"), t.say("Сейчас ясно", Take(tried = true, waitS = 600, own = false)))
        assertEquals(listOf("офлайн: Хорошо, не звоню"), t.say("Хорошо, не звоню"))
    }

    @Test fun lateVoiceIsNotLost() {
        val w = World(); w.delay = VoiceGate.PATIENCE_MS + 2_500
        val from = System.currentTimeMillis()
        assertEquals("офлайн: Хорошо, не звоню", w.say("Хорошо, не звоню").last())
        assertTrue("ждали ${System.currentTimeMillis() - from}", System.currentTimeMillis() - from < VoiceGate.PATIENCE_MS + 2_000)
        // Опоздавшая запись доходит сама: ждём её, а не время, сборочная машина бывает медленной.
        val until = System.currentTimeMillis() + 8_000
        while (w.cache.count() == 0 && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(listOf("звук"), w.say("Хорошо, не звоню"))
    }

    @Test fun onlyTheMissingSentenceIsAsked() {
        val w = World(); w.record("Хорошо, закрываю окна."); w.gate.ok()
        w.delay = 60
        val log = w.say("Хорошо, закрываю окна. И включаю подогрев руля.")
        assertEquals("начало звучит, пока едет остаток", listOf("звук", "звук"), log.filter { it == "звук" })
        assertEquals(listOf("сеть: И включаю подогрев руля."), log.filter { it.startsWith("сеть") })
        assertEquals("звук", log.last())
        assertEquals(listOf("звук", "звук"), w.say("Хорошо, закрываю окна. И включаю подогрев руля."))
        // Остаток не приехал: его договаривает офлайн-голос, начало не повторяется.
        val b = World(); b.record("Хорошо, закрываю окна."); b.gate.ok(); b.answer = { CloudClient.Voice(null, 503) }
        assertEquals(listOf("звук", "офлайн: И включаю подогрев руля."), b.say("Хорошо, закрываю окна. И включаю подогрев руля.").filterNot { it.startsWith("сеть") })
    }

    @Test fun strangeRecordingIsNeitherPlayedNorKept() {
        val w = World() // облако зачитало подачу вслух: запись втрое длиннее фразы
        w.answer = { CloudClient.Voice(Speech(Wav.encode(voiced(it.repeat(4)), 24000), TtsCache.VOICE, true), 200) }
        assertEquals("офлайн: Хорошо, не звоню", w.say("Хорошо, не звоню").last())
        assertEquals(0, w.cache.count() + w.once.count())
        val t = World(); assertEquals(listOf("офлайн: Сейчас ясно"), t.say("Сейчас ясно", Take(Speech(ByteArray(900)), tried = true, own = false)))
        assertEquals(listOf("звук"), t.say("Сейчас ясно", Take(Speech(Wav.encode(voiced("Сейчас ясно"), 24000)), tried = true, own = false)))
    }

    @Test fun offlineModeAndInterruption() {
        val w = World("local"); assertEquals(listOf("офлайн: Хорошо, не звоню"), w.say("Хорошо, не звоню")); assertTrue(w.wishes.isEmpty())
        val s = World(); s.delay = 3_000; val from = System.currentTimeMillis(); var on = true
        Thread { while (synchronized(s.log) { s.log.isEmpty() }) Thread.sleep(5); on = false }.start()
        s.say("Хорошо, не звоню") { on }
        assertTrue("перебили: ждать сеть незачем", System.currentTimeMillis() - from < 2_500); assertEquals(1, s.log.size)
    }

    @Test fun variantsAreRecordedAndRested() {
        val w = World(); val v = listOf("Конечно, включаю климат", "Хорошо, включаю климат", "Сделал, климат включён")
        assertEquals(v[0], w.speaker.choose(v))
        w.record(v[1] + "."); assertEquals("записанный лучше основного", v[1], w.speaker.choose(v))
        w.record(v[2] + "."); Thread.sleep(30); w.say(v[1]); assertEquals("давно не звучавший", v[2], w.speaker.choose(v))
    }

    // ---------- норма облака ----------

    @Test fun gateSurvivesRestartAndClockJumps() {
        var saved = ""; var t = 1_000_000_000_000L
        fun open() = VoiceGate({ saved }, { saved = it }, { t })
        val g = open(); assertTrue(g.open()); g.refused(600)
        assertFalse(open().open()); g.fresh(); assertFalse("новая сеть норму не возвращает", g.open())
        t += 601_000; assertTrue(open().open())
        g.silence(); assertTrue("первое молчание прощается", g.open()); g.silence(); assertFalse(g.open()); g.fresh(); assertTrue(g.open())
        t += 400 * 86_400_000L; g.refused(3600); t -= 399 * 86_400_000L
        assertTrue("часы ушли назад: ждём не больше суток", open().waitMs() <= 25 * 3600_000L)
        saved = "мусор"; assertTrue(open().open())
        val s = VoiceGate(now = { t }); repeat(2) { s.ok(6_000) }; assertTrue(s.sluggish()); s.ok(500); assertFalse(s.sluggish())
    }

    // ---------- запас записей ----------

    private fun warmer(catalog: List<String>, have: MutableSet<String>, now: () -> Long, gate: VoiceGate, busy: () -> Boolean = { false }, accept: (String) -> Boolean = { true }, fetch: (List<String>) -> Warmer.Batch) =
        Warmer({ catalog }, have::contains, fetch, { t, _, _ -> accept(t).also { if (it) have += t } }, gate, busy, now)

    private fun batch(texts: List<String>) = Warmer.Batch(Wav.Sound(texts.flatMapIndexed { i, t -> listOfNotNull(if (i > 0) quiet(1.0) else null, voiced(t)) }.fold(ShortArray(0)) { a, b -> a + b }, 24000), TtsCache.VOICE)

    /** Самая тесная норма, о которой пишут: десять запросов в сутки. Каталог записан за неделю, частое в первый же день. */
    @Test fun catalogIsRecordedWithinTheSmallestQuota() {
        var t = 1_000_000_000_000L; val have = LinkedHashSet<String>(); val gate = VoiceGate(now = { t }); var day = 0; var left = 10; var asked = 0; var first = 0; var last = 0L
        val w = warmer(Phrases.CATALOG, have, { t }, gate) { x ->
            assertTrue("не чаще трёх в минуту", t - last >= 20_000); last = t
            assertTrue(x.size in 1..16 && x.sumOf { it.length } <= 1000 && x.none { it in have })
            if (left == 0) Warmer.Batch(null, code = 429, retryS = ((day + 1) * 86_400L - (t - 1_000_000_000_000L) / 1000).toInt()) else { left--; asked++; Warmer.Batch(Wav.Sound(ShortArray(1), 24000)).let { batch(x) } }
        }
        while (true) {
            val next = w.step(); if (next == Warmer.DONE) break
            t += next
            val d = ((t - 1_000_000_000_000L) / 86_400_000L).toInt(); if (d > day) { if (day == 0) first = have.size; day = d; left = 10 }
            assertTrue("дней $day", day < 12)
        }
        assertEquals(Phrases.CATALOG.toSet(), have)
        assertTrue("в первый день $first", first >= 90); assertTrue("дней ${day + 1}, запросов $asked", day < 8)
        // Сколько вышло, видно в журнале сборки.
        println("запас: фраз ${have.size}, запросов $asked, дней ${day + 1}, в первый день $first")
    }

    @Test fun warmerStepsAsideAndForgivesNothingTwice() {
        var t = 1_000_000_000_000L; val have = HashSet<String>(); val gate = VoiceGate(now = { t }); var busy = true; val asked = ArrayList<List<String>>()
        val all = (1..20).map { "Фраза номер ${"а".repeat(it)} для записи." }; val bad = all[1]
        val w = warmer(all, have, { t }, gate, { busy }, { it != bad }) { asked += it; batch(it) }
        assertTrue(w.step() > 0); assertTrue("во время разговора запросов нет", asked.isEmpty()); busy = false
        w.wish("Прозвучало офлайн-голосом."); repeat(30) { if (w.step() >= 0) t += 22_000 }
        assertEquals("Прозвучало офлайн-голосом.", asked[0][0]); assertEquals("плохая фраза не тратит норму вечно", 2, asked.count { bad in it })
        assertEquals(all.size, have.size); assertEquals(Warmer.DONE, w.step())
        // Пачка не режется: следующая вдвое меньше. Сеть пропала: паузы растут.
        val sizes = ArrayList<Int>(); val h = HashSet<String>(); val g = VoiceGate(now = { t })
        val c = warmer(all, h, { t }, g) { sizes += it.size; if (it.size > 2) Warmer.Batch(Wav.Sound(tone(5.0), 24000)) else batch(it) }
        repeat(3) { c.step(); t += 22_000 }; assertEquals(listOf(6, 3, 1), sizes)
        val n = warmer(all, HashSet(), { t }, VoiceGate(now = { t })) { Warmer.Batch(null, code = 0) }
        val waits = (1..3).map { n.step().also { x -> t += x } }; assertTrue("$waits", waits[0] < waits[1] && waits[1] < waits[2])
    }

    // ---------- обработка звука ----------

    @Test fun batchIsCutAtLongPauses() {
        val texts = listOf("Хорошо, сейчас открою окно.", "Сделал, поставил двадцать два градуса.", "Да, можно.")
        val parts = Cut.split(sound(quiet(0.4), tone(0.5), quiet(0.25), voiced("сейчас открою окно"), quiet(1.1), voiced(texts[1]), quiet(0.9), voiced(texts[2]), quiet(0.5)), texts)!!
        assertEquals(3, parts.size)
        for (i in 0..2) assertTrue("$i: ${parts[i].pcm.size}", Cut.plausible(texts[i], parts[i]))
        assertTrue("пауза на запятой осталась внутри", parts[0].pcm.size > 24000 * 1.5)
        assertNull("пауз меньше, чем фраз", Cut.split(sound(voiced(texts[0]), quiet(1.0), voiced(texts[1])), texts))
        assertNull("граница неотличима от запятой", Cut.split(sound(tone(0.9), quiet(0.45), tone(0.9), quiet(0.5), voiced(texts[1]), quiet(0.48), voiced(texts[2])), texts))
        assertNull("фразы съехали: длина не сходится", Cut.split(sound(voiced(texts[2]), quiet(1.0), voiced(texts[0]), quiet(1.0), voiced(texts[1])), texts))
        assertNull(Cut.split(sound(quiet(3.0)), texts))
    }

    @Test fun bothVoicesAreEquallyLoud() {
        fun loud(x: ShortArray) = Math.sqrt(x.sumOf { (it / 32768.0) * (it / 32768.0) } / x.size)
        val a = loud(Cut.level(tone(1.0, 0.06), 24000)); val b = loud(Cut.level(tone(1.0, 0.7, 22050), 22050))
        assertEquals(a, b, 0.02); assertTrue(Cut.level(tone(1.0, 0.99), 24000).all { abs(it.toInt()) <= 32767 })
        val s = Cut.clean(sound(quiet(1.0), tone(1.0), quiet(1.0)))!!; assertTrue("тишина обрезана", s.pcm.size in 24000..28000)
        assertNull(Cut.clean(sound(quiet(1.0))))
        assertEquals(24000 / 20 + 24000 + 2400, Cut.padded(sound(tone(1.0)), 100).size)
    }

    @Test fun toyListensToItself() {
        assertTrue(Cut.alike("Сделал, поставил двадцать два градуса.", "сделал поставил 22 градуса"))
        assertTrue(Cut.alike("Конечно, включаю блютуз.", "конечно включаю блутуз"))
        assertFalse(Cut.alike("Хорошо, не звоню.", "тёплый дружелюбный спокойный голос хорошо не звоню"))
        assertFalse(Cut.alike("Хорошо, сейчас открою окно.", "хорошо")); assertFalse(Cut.alike("Хорошо, не звоню.", ""))
    }

    @Test fun googleAnswerIsReadWithoutTheWorker() {
        val pcm = tone(0.5); val b64 = Base64.getEncoder().encodeToString(Wav.encode(pcm, 24000))
        val a = Wav.fromGoogle("""{"id":"x","steps":[{"type":"thought","data":"AAAA"},{"type":"model_output","content":[{"type":"audio","mime_type":"audio/wav","data": "$b64"}]}]}""".toByteArray())!!
        assertEquals(24000, a.rate); assertTrue(pcm.contentEquals(a.pcm))
        val raw = Base64.getEncoder().encodeToString(ByteArray(pcm.size * 2) { (pcm[it / 2].toInt() shr (8 * (it % 2))).toByte() })
        val g = Wav.fromGoogle("""{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=22050","data":"$raw"}}]}}]}""".toByteArray())!!
        assertEquals(22050, g.rate); assertTrue(pcm.contentEquals(g.pcm))
        for (bad in listOf("", "{}", """{"data":"${"A".repeat(4000)}"}""", """{"data":"${"?".repeat(4000)}"}""", "\"data\":\"$b64")) assertNull(bad.take(30), Wav.fromGoogle(bad.toByteArray()))
    }

    // ---------- полки ----------

    @Test fun eternalShelfNeverForgets() {
        val s = Wav.Sound(tone(1.0), 24000) // 48 044 байта
        val cache = TtsCache(File(temp(), "a")); val once = TtsCache(File(temp(), "b"), 150_000)
        for (i in 1..9) { assertTrue(cache.put("фраза $i", s, TtsCache.VOICE)); once.put("фраза $i", s, TtsCache.VOICE); Thread.sleep(12) }
        assertEquals(9, cache.count()); assertEquals(3, once.count()); assertTrue(once.has("фраза 9")); assertFalse(once.has("фраза 1"))
        val dir = File(temp(), "c"); val c = TtsCache(dir); c.put("Хорошо.", s, TtsCache.VOICE)
        assertNotNull("регистр и точка не важны", TtsCache(dir).get("хорошо")); assertNull("все и всё: разные записи", TtsCache(dir).also { it.put("все", s, "") }.get("всё"))
        dir.listFiles()!!.filter { it.name.endsWith(".snd") }.forEach { it.writeBytes(ByteArray(5000)) }
        assertNull(c.get("Хорошо.")); assertFalse("испорченная запись убрана", c.has("Хорошо."))
        c.put("Хорошо.", s, TtsCache.VOICE); c.put("Конечно.", s, "gemini/Kore"); assertFalse("другой голос: другая запись", c.has("Хорошо.")); assertTrue(TtsCache(dir).has("Конечно."))
    }

    // ---------- слова ----------

    private val stress by lazy { File("../tools/stress.txt").readLines().filterNot { it.startsWith("#") }.flatMap { it.split(' ') }.filter { it.isNotEmpty() } }

    @Test fun everyWordToySaysHasKnownStress() {
        val known = stress.map { it.replace("\u0301", "") }.toSet()
        assertTrue(stress.all { it.count { c -> c == '\u0301' } == 1 && it[it.indexOf('\u0301') - 1] in "аеиоуыэюя" })
        assertEquals("слово вписано дважды", known.size, stress.size)
        val built = setOf("могу", "буду", "или") // есть в словаре голоса со своей записью
        // Фразы с именами и числами в каталог не входят, как и погода с курсом из облака, но слова в них известны заранее.
        val free = with(Lines) { listOf(speed(87), odometer(12_345), outside(-7), range(215), tires(listOf("спереди слева" to 2.3, "спереди справа" to 2.4, "сзади слева" to 2.5, "сзади справа" to 2.1)), playing("Кино"), navigate("дом"), open("Кино"), noApp("Кино"), calling("Маша"), noContact("Маша")) }.map { it.say } +
            (1..12).map { RuText.forSpeech("Сегодня воскресенье понедельник вторник среда четверг пятница суббота, ${it + 19}.${"%02d".format(it)}.2027, сейчас ${it + 8}:${it * 4 + 10}") } +
            File("../../worker/index.js").readText().let { js -> Regex("const SKY=.*").find(js)!!.value.let { Regex("'([а-я ё]+)'").findAll(it).map { m -> m.groupValues[1] }.toList() } } +
            "В городе сейчас минус 5 градусов, ветер 3 метра в секунду. За день от минус 9 до 2 градусов, вероятность осадков 70 процентов. Завтра, послезавтра. Зонт лучше взять. Зонт вряд ли понадобится" +
            "Курс Центробанка на 21 января: доллар 92 рубля 51 копейка, евро 101 рубль 12 копеек, юань 12 рублей 2 копейки"
        val words = (Phrases.CATALOG + free.map(RuText::forSpeech)).flatMap { Regex("[а-яё]+").findAll(PiperText.of(it).lowercase()).map { m -> m.value } }.toSet()
        val lost = words.filter { w -> w.count { it in "аеёиоуыэюя" } > 1 && 'ё' !in w && w !in known && w !in built }
        assertTrue("нет в android/tools/stress.txt: $lost", lost.isEmpty())
        for (x in listOf("уже\u0301", "зеркала\u0301", "заря\u0301д", "пробе\u0301г", "автоудержа\u0301ние", "вести\u0301", "ходу\u0301", "четве\u0301рг", "сорока\u0301")) assertTrue(x, x in stress)
    }

    @Test fun catalogIsReadyForBothVoices() {
        val c = Phrases.CATALOG
        assertTrue("${c.size}", c.size > 600); assertEquals(c.size, c.toSet().size)
        for (x in c) {
            assertEquals("нормализатор ничего не меняет", x, RuText.closed(RuText.forSpeech(x)))
            assertEquals("одно предложение", 1, RuText.sentences(x).size)
            assertFalse(x, x.any { it.isDigit() || it in 'A'..'z' }); assertTrue(x, x.length <= 160 && x.last() in ".?" && x[0].isUpperCase())
            assertFalse("сухо: $x", Regex("^(Готово|Выполнено|Ошибка|Включено|Открываю окно|Закрываю)\\.?$").matches(x))
            assertFalse("«е» вместо «ё»: $x", Regex("(?i)(?<![а-яё])(еще|ее|мое|твое|расчет|счет|трех|четырех|включен|нашел|зеленой|желтой|теплый)(?![а-яё])").containsMatchIn(x))
        }
        // Первыми идут ответы на самые частые команды.
        for (x in listOf("Хорошо, сейчас открою окно.", "Конечно, включаю подогрев руля.", "Сделал, поставил двадцать два градуса.")) assertTrue(x, c.indexOf(x) in 0..40)
    }

    /** Любая связка команд складывается из готовых записей: новых запросов к облаку она не требует. */
    @Test fun anyPairOfCommandsIsMadeOfRecordings() {
        val say = with(Lines) { listOf(power(true, "кондиционер"), power(false, "подогрев руля"), window("all", 0), window("rear_left", 100), shade(100), temp(22.0, false), seat("подогрев", "driver", 2), volumeStep(true), media("next"), doors(true), trunk("open"), driveMode("eco"), headlights("low"), cameras(true), recirc(true)) }
        val a = CarAction("window", 0.0)
        for (x in say) for (y in say) if (x !== y) for (v in Replies.join(listOf(a to VehicleExecutor.Result(x), a to VehicleExecutor.Result(y))))
            for (s in RuText.sentences(RuText.forSpeech(v))) assertTrue("нет записи: $s", RuText.closed(s) in Phrases.CATALOG)
        val no = Replies.join(listOf(a to VehicleExecutor.Result(say[0]), CarAction("trunk", text = "open") to VehicleExecutor.Result(Lines.PARK, false)))
        for (s in RuText.sentences(no[0])) assertTrue(s, s in Phrases.CATALOG)
        for (r in say) for (v in r.alone) for (x in RuText.sentences(RuText.forSpeech(v))) assertTrue(x, RuText.closed(x) in Phrases.CATALOG)
    }

    @Test fun offlineVoiceGetsWordsAsTheySound() {
        fun p(x: String) = PiperText.of(RuText.forSpeech(x))
        assertEquals("Конешно, включаю сэрвис.", p("Конечно, включаю сервис"))
        assertEquals("Севодня в отэле пожалуста щёт три два.", p("Сегодня в отеле пожалуйста счёт 3:2"))
        assertEquals("Сейчас играет: Имагин Драгонс.", p("Сейчас играет: Imagine Dragons"))
        assertEquals("расщёт верен, несчётно.", p("расщёт верен, несчётно"))
        for (x in Phrases.CATALOG) assertFalse(x, PiperText.of(x).any { it in 'A'..'z' })
    }
}
