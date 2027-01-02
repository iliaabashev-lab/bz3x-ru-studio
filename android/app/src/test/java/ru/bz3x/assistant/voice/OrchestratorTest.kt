package ru.bz3x.assistant.voice

import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.bz3x.assistant.VoiceService.State
import ru.bz3x.assistant.car.AppActions
import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.SafetyGate
import ru.bz3x.assistant.car.VehicleExecutor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.sin

/** Разговор целиком на заглушках. Главное правило: что бы ни случилось, водитель что-то слышит, и Той возвращается в покой. */
class OrchestratorTest {
    private class World(var heard: String = "", val wakeOn: Boolean = true, limits: VoiceOrchestrator.Limits = VoiceOrchestrator.Limits(listen = 60_000)) :
        FocusPort, MicPort, SttPort, ChimePort, MouthPort, CloudPort, CarPort, MemoryPort, VoiceOrchestrator.Ui {
        val log: MutableList<String> = CopyOnWriteArrayList()
        var call = false
        var held = false
        var silentMouth = false
        var chimeStuck = false
        var history: List<String> = emptyList()
        var lost: () -> Unit = {}
        var deaf = false
        var turn: (String) -> CloudClient.Turn = { CloudClient.Turn("", emptyList(), null, CloudClient.NET) }
        var result: (CarAction) -> VehicleExecutor.Result = { VehicleExecutor.Result("ok ${it.name}") }
        var speaking: CountDownLatch? = null      // пока закрыта, Той «говорит»
        @Volatile var broken = false            // озвучку оборвали
        @Volatile var shown = State.LOADING
        var decoded = 0

        override val ring = PcmRing(12f)
        override var wanted = false
        override val wakeReady = true
        override val wake get() = wakeOn
        val o = VoiceOrchestrator(this, this, this, this, this, this, this, limits).also { Diag.log = { _, _ -> }; it.attach(this, this) }

        override fun inCall() = call
        override fun onLoss(f: () -> Unit) { lost = f }
        override fun take(): Boolean { if (call) return false; held = true; return true }
        override fun drop() { held = false }
        override fun deafen() { deaf = true }
        override fun hearAfter(ms: Long) { deaf = false }
        override fun loadWake() {}
        override fun feed(voice: FloatArray, total: Long) {}
        override fun restart() {}
        override fun decode(pcm: FloatArray): Future<String> { decoded = pcm.size; return CompletableFuture.completedFuture(heard) }
        var second: Future<String>? = null      // что услышала точная модель на месте имени
        override fun confirm(pcm: FloatArray) = second
        override fun listen(after: () -> Unit) { log += "сигнал"; if (!chimeStuck) after() }
        override fun done() { log += "готово" }
        override fun error() { log += "ошибка" }
        override fun say(text: String, take: Take): Boolean {
            log += "сказал: $text" + (if (take.speech != null) " (запись)" else "") + (if (take.own) "" else " (разовое)") + if (take.tried) " (без сети)" else ""
            speaking?.await(5, TimeUnit.SECONDS)
            return !silentMouth
        }
        override fun stop() { broken = true; speaking?.countDown() }
        override fun warm() {}
        override fun turn(pcm: FloatArray, text: String, t: VehicleExecutor.Telemetry, history: List<DialogMemory.Line>): CloudClient.Turn {
            this.history = history.map { it.role + ": " + it.text }
            log += "облако: $text"
            return turn(text)
        }
        override fun abort() {}
        override fun refreshCity() {}
        override fun run(a: CarAction): VehicleExecutor.Result { log += "машина: $a"; return result(a) }
        override fun telemetry() = VehicleExecutor.Telemetry(0, 400, 70, 5f, 22f)
        override fun dial(c: AppActions.Contact): VehicleExecutor.Result { log += "звонок: ${c.name}"; return VehicleExecutor.Result("") }
        override fun dialog(on: Boolean) {}
        override fun keep(field: String, value: String) = "запомнил $field"
        override fun state(s: State) { shown = s }
        override fun line(who: String, text: String) {}
        override fun turnOff(why: String) { log += "выключен" }

        fun sound(sec: Double, amp: Double) {
            repeat((sec * 1000 / 30).toInt()) {
                if (deaf) return@repeat
                val x = FloatArray(480) { i -> (amp * sin(0.12 * i)).toFloat() }
                ring.add(x)
                o.frame(x, x)
            }
        }
        fun phrase(text: String) { heard = text; sound(0.3, 0.0003); sound(1.0, 0.1); sound(1.0, 0.0003) }
        fun rest(): World {
            val until = System.currentTimeMillis() + 4_000
            while (System.currentTimeMillis() < until) { if (shown == State.IDLE || shown == State.READY) break; Thread.sleep(5) }
            assertTrue("не вернулся в покой: $shown, $log", shown == State.IDLE || shown == State.READY)
            assertFalse("музыка осталась приглушённой: $log", held)
            return this
        }
        fun say(text: String): World { o.press(); phrase(text); return rest() }
        fun spoke() = log.any { it.startsWith("сказал") || it == "готово" || it == "ошибка" }
    }

    @Test fun localCommandNeedsNoNetwork() {
        val w = World().say("включи кондиционер")
        assertEquals(listOf("сигнал", "машина: climate_ac on", "сказал: ok climate_ac"), w.log)
    }

    @Test fun questionGoesToCloudAndPlaysItsVoice() {
        val w = World()
        w.turn = { CloudClient.Turn("Завтра минус пять", emptyList(), Speech(ByteArray(5))) }
        w.say("какая завтра погода")
        assertEquals(listOf("сигнал", "облако: какая завтра погода", "сказал: Завтра минус пять (запись) (разовое) (без сети)"), w.log)
    }

    @Test fun noNetworkIsSaidAloud() {
        assertEquals("сказал: ${Phrases.NO_NET}", World().say("кто такой Гагарин").log.last())
        // Ничего не разобрано и облака нет: просьба повторить.
        assertEquals("сказал: ${Phrases.REPEAT}", World().say("").log.last())
        assertEquals("сказал: ${Phrases.REPEAT}", World().say("эм ну").log.last())
    }

    @Test fun clearCommandSurvivesDeadCloud() {
        val w = World().say("слыш включи кондиционер братан родной")
        assertTrue("${w.log}", w.log.contains("машина: climate_ac on") && w.log.last() == "сказал: ok climate_ac")
    }

    @Test fun silenceEndsWithChime() {
        val w = World()
        w.o.press(); w.sound(4.0, 0.0003); w.rest()
        assertEquals(listOf("сигнал", "готово"), w.log)
    }

    @Test fun refusalOfTheCarReplacesCloudReply() {
        val w = World()
        w.turn = { CloudClient.Turn("Открываю багажник", listOf(CarAction("trunk", text = "open")), Speech(ByteArray(5))) }
        w.result = { VehicleExecutor.Result(Lines.PARK.say, false) }
        w.say("слушай а давай-ка багажничек там приоткрой немного будь другом")
        assertEquals("сказал: ${Lines.PARK.say}", w.log.last())
        assertFalse(w.log.any { it.contains("Открываю") })
    }

    /** О командах говорит машина, а ответ облака на вопрос звучит следом. */
    @Test fun commandAndQuestionTogether() {
        val w = World()
        w.turn = { CloudClient.Turn("Столица Франции Париж", listOf(CarAction("trunk", text = "open")), Speech(ByteArray(5)), extra = true) }
        w.say("слушай а давай-ка багажничек там приоткрой и скажи столицу франции")
        assertEquals(listOf("сказал: ok trunk", "сказал: Столица Франции Париж (запись) (разовое) (без сети)"), w.log.takeLast(2))
        w.turn = { CloudClient.Turn("Открываю багажник", listOf(CarAction("trunk", text = "open")), null) }
        w.say("слушай а давай-ка багажничек там приоткрой немного будь другом")
        assertEquals("сказал: ok trunk", w.log.last())
        w.turn = { CloudClient.Turn(Phrases.NO_DATA, emptyList(), null, fixed = true) }
        w.say("кто выиграл матч"); assertEquals("постоянная фраза: запись в машине, сеть разрешена", "сказал: ${Phrases.NO_DATA}", w.log.last())
    }

    @Test fun brokenVoiceStillGivesSignal() {
        val w = World(); w.silentMouth = true
        w.say("включи кондиционер")
        assertEquals("ошибка", w.log.last())
    }

    @Test fun crashInsideTurnIsNotSilent() {
        val w = World(); w.result = { error("служба упала") }
        w.say("включи кондиционер")
        assertEquals("ошибка", w.log.last())
    }

    @Test fun secondPressCancelsListening() {
        val w = World()
        w.o.press(); w.sound(0.3, 0.1); w.o.press(); w.rest()
        assertEquals(listOf("сигнал", "готово"), w.log)
        w.sound(2.0, 0.0003)
        assertEquals(2, w.log.size)
    }

    @Test fun pressCancelsSlowCloud() {
        val w = World(); val gate = CountDownLatch(1)
        w.turn = { gate.await(3, TimeUnit.SECONDS); CloudClient.Turn("поздний ответ", emptyList(), null) }
        w.o.press(); w.phrase("расскажи новости")
        while (w.log.none { it.startsWith("облако") }) Thread.sleep(5)
        w.o.press(); gate.countDown(); w.rest(); Thread.sleep(60)
        assertEquals("готово", w.log.last())
        assertFalse(w.log.any { it.contains("поздний") })
    }

    @Test fun pressDuringAnswerStartsNewPhrase() {
        val w = World(); w.speaking = CountDownLatch(1)
        w.o.press(); w.phrase("спасибо")
        while (w.log.none { it.startsWith("сказал") }) Thread.sleep(5)
        w.o.press()
        assertTrue("речь оборвана", w.broken)
        Thread.sleep(30); w.speaking = null; w.phrase("громче"); w.rest()
        assertEquals("сказал: ok volume_step", w.log.last())
    }

    @Test fun wakeWithMergedCommandHasNoChimeAndKeepsPreRoll() {
        val w = World()
        w.sound(2.0, 0.0003); w.heard = "той включи кондиционер"
        val at = w.ring.total
        w.sound(0.8, 0.1); w.o.woke(Found(at, "включи")); w.sound(0.6, 0.1); w.sound(1.0, 0.0003); w.rest()
        assertEquals(listOf("машина: climate_ac on", "сказал: ok climate_ac"), w.log)
        assertTrue("в разбор попало имя: ${w.decoded}", w.decoded >= 1.4 * 16000)
    }

    /** Радио сказало «тайга», маленькая модель услышала «той»: ни сигнала, ни приглушённой музыки. */
    @Test fun falseNameIsSilent() {
        val w = World()
        w.second = CompletableFuture.completedFuture("Тайга горит третью неделю.")
        w.sound(1.0, 0.1); w.o.woke(Found(w.ring.total - 16000, "горит")); w.sound(1.0, 0.1)
        assertEquals(emptyList<String>(), w.log); assertFalse(w.held); assertFalse(w.o.active)
        w.second = CompletableFuture.completedFuture("Той, включи климат.")
        w.o.woke(Found(w.ring.total - 16000, "")); w.phrase("пауза"); w.rest()
        assertEquals(listOf("машина: media pause", "сказал: ok media"), w.log.filter { it != "сигнал" })
    }

    /** «Ой, включи климат»: одного слова мало, фраза дослушана до конца и выполняется сразу, без сигнала. */
    @Test fun doubtfulNameWaitsForTheCommand() {
        val w = World()
        w.second = CompletableFuture.completedFuture("Ой, включи кондиционер.")
        w.sound(2.0, 0.0003); w.heard = "ой включи кондиционер"
        val at = w.ring.total
        w.sound(1.0, 0.1)
        assertEquals(WakeWord.Verdict.LATER, w.o.woke(Found(at, "включи"))); assertFalse(w.o.active)
        w.sound(0.6, 0.1); w.sound(0.6, 0.0003)
        assertEquals(WakeWord.Verdict.YES, w.o.woke(Found(at, "включи", whole = true)))
        w.sound(1.0, 0.0003); w.rest()
        assertEquals(listOf("машина: climate_ac on", "сказал: ok climate_ac"), w.log)
    }

    /** Точная модель занята: обращение не теряется. */
    @Test fun busyExactModelDoesNotEatTheName() {
        val w = World()
        w.second = CompletableFuture()
        w.sound(1.0, 0.1); w.sound(0.6, 0.0003); w.o.woke(Found(w.ring.total - 16000, "")); w.phrase("пауза"); w.rest()
        assertEquals(listOf("сигнал", "машина: media pause", "сказал: ok media"), w.log)
    }

    @Test fun nameAloneGivesChime() {
        val w = World()
        w.sound(1.0, 0.1); w.sound(0.6, 0.0003); w.o.woke(Found(w.ring.total - 16000, "")); w.phrase("пауза"); w.rest()
        assertEquals(listOf("сигнал", "машина: media pause", "сказал: ok media"), w.log)
    }

    @Test fun phoneCallIsNotInterrupted() {
        val w = World(); w.call = true
        w.o.press(); w.o.woke(Found(0, "включи")); Thread.sleep(30)
        assertTrue("${w.log}", w.log.isEmpty())
    }

    @Test fun callIsConfirmedBySilenceAndStoppedByWord() {
        fun world() = World().also { w -> w.result = { VehicleExecutor.Result("Звоню Маше", true, AppActions.Contact("Маша", "1")) } }
        val yes = world(); yes.o.press(); yes.phrase("позвони Маше")
        while (yes.shown != State.CONFIRM) Thread.sleep(5)
        yes.sound(3.0, 0.0003); yes.rest()
        assertEquals("звонок: Маша", yes.log.last())
        val no = world(); no.o.press(); no.phrase("позвони Маше")
        while (no.shown != State.CONFIRM) Thread.sleep(5)
        no.phrase("отмена"); no.rest()
        assertEquals("сказал: ${Phrases.NO_CALL}", no.log.last())
        assertFalse(no.log.any { it.startsWith("звонок") })
    }

    @Test fun questionToDriverWaitsForAnswer() {
        val w = World()
        w.o.press(); w.phrase("память сиденья")
        while (w.log.count { it == "сигнал" } < 2) Thread.sleep(5)
        w.phrase("два"); w.rest()
        assertTrue("${w.log}", w.log.contains("машина: seat_memory 2"))
    }

    @Test fun deadMicrophoneEndsListening() {
        val a = World(); a.o.press(); a.o.micLost(true)
        val until = System.currentTimeMillis() + 3000
        while (a.log.none { it == "ошибка" } && System.currentTimeMillis() < until) Thread.sleep(5)
        assertEquals("ошибка", a.log.last())
        // Микрофон не дал ни кадра и ничего не сообщил: срабатывает сторож.
        val b = World(limits = VoiceOrchestrator.Limits(listen = -3_300)); b.o.press()
        while (b.log.none { it == "ошибка" } && System.currentTimeMillis() < until + 3000) Thread.sleep(5)
        assertEquals("ошибка", b.log.last())
    }

    @Test fun withoutWakeWordMicrophoneSleepsAtRest() {
        val w = World(wakeOn = false)
        assertFalse(w.wanted)
        w.o.press(); assertTrue(w.wanted)
        w.phrase("громче"); w.rest()
        assertFalse("микрофон закрыт после ответа", w.wanted)
    }

    @Test fun everyPhraseGetsAnAnswer() {
        for (p in listOf("отмена", "спасибо", "который час", "повтори", "мой дом Кирова 5", "выключись", "веди через 2гис", "сделай 40 градусов", "ъ", "включи подогрев сиденья на 9", "не надо"))
            assertTrue(p, World().say(p).spoke())
    }

    // ---------- зависания и гонки ----------

    private fun waitFor(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 4_000
        while (!ok()) { assertTrue("не дождался: $what", System.currentTimeMillis() < until); Thread.sleep(5) }
    }

    @Test fun hungCloudIsCutAndNextPhraseWorks() {
        val w = World(limits = VoiceOrchestrator.Limits(listen = 60_000, think = 250))
        w.turn = { CountDownLatch(1).await(); CloudClient.Turn("", emptyList(), null) }
        w.say("расскажи новости")
        assertEquals("ошибка", w.log.last())
        w.say("громче")
        assertEquals("сказал: ok volume_step", w.log.last())
        assertEquals(listOf("завис", "готово"), w.o.recorder.dump().let { Regex("\"end\":\"([^\"]*)\"").findAll(it).map { m -> m.groupValues[1] }.toList() })
    }

    @Test fun hungServiceThatIgnoresInterruptsIsCutToo() {
        val w = World(limits = VoiceOrchestrator.Limits(listen = 60_000, think = 250)); val free = CountDownLatch(1)
        w.result = { while (free.count > 0) try { free.await() } catch (_: InterruptedException) {}; VehicleExecutor.Result("поздно") }
        w.say("включи кондиционер")
        assertEquals("ошибка", w.log.last())
        w.result = { VehicleExecutor.Result("ok") }
        w.say("громче"); free.countDown(); Thread.sleep(60)
        assertEquals("сказал: ok", w.log.last())
        assertFalse("${w.log}", w.log.any { it.contains("поздно") })
    }

    @Test fun hungVoiceIsCut() {
        val w = World(limits = VoiceOrchestrator.Limits(listen = 60_000, speak = 250)); w.speaking = CountDownLatch(1)
        // Проигрыватель не слушается остановки: сторож всё равно возвращает покой.
        val w2 = w.also { it.o.press(); it.phrase("спасибо") }
        w2.rest()
        assertEquals("ошибка", w.log.last()); assertTrue(w.broken)
        w.speaking = null; w.say("громче")
        assertEquals("сказал: ok volume_step", w.log.last())
    }

    @Test fun hungChimeDoesNotBlockListening() {
        val w = World(limits = VoiceOrchestrator.Limits(listen = 60_000, chime = 40)); w.chimeStuck = true
        w.o.press()
        // Сколько сторож идёт до срабатывания, зависит от загрузки машины: ждём его самого, а не время.
        val hold = VoiceOrchestrator::class.java.getDeclaredField("vadHold").apply { isAccessible = true }
        waitFor("сторож сигнала") { !hold.getBoolean(w.o) }
        w.phrase("громче"); w.rest()
        assertEquals("сказал: ok volume_step", w.log.last())
    }

    @Test fun fastPressesAlwaysEndAtRest() {
        for (n in 1..7) {
            val w = World()
            repeat(n) { w.o.press("508") }
            if (n % 2 == 1) { w.phrase("громче"); w.rest(); assertEquals("$n", "сказал: ok volume_step", w.log.last()) } else w.rest()
            assertTrue("$n: ${w.log}", w.spoke())
            assertFalse(w.o.active)
        }
    }

    @Test fun pressesFromManyThreadsNeverHang() {
        val w = World(); w.turn = { CloudClient.Turn("ответ", emptyList(), null) }
        val all = (1..4).map { k -> Thread { repeat(40) { i -> when ((i + k) % 4) { 0 -> w.o.press("508"); 1 -> w.o.woke(Found(w.ring.total, "")); 2 -> w.o.press("btn"); else -> w.o.command("громче") }; if (i % 9 == 0) Thread.sleep(1) } } }
        all.forEach { it.start() }; all.forEach { it.join() }
        Thread.sleep(50)
        repeat(3) { if (w.shown == State.LISTENING) w.o.press() }
        w.rest()
        w.say("тише"); assertEquals("сказал: ok volume_step", w.log.last())
    }

    @Test fun buttonRightAfterNameIsTheSameRequest() {
        val w = World()
        w.sound(1.0, 0.1); w.sound(0.6, 0.0003); w.o.woke(Found(w.ring.total - 16000, "")); w.o.press("508"); w.phrase("пауза"); w.rest()
        assertEquals(listOf("сигнал", "машина: media pause", "сказал: ok media"), w.log)
        // Второе нажатие подряд уже отмена.
        val c = World(); c.sound(0.6, 0.0003); c.o.woke(Found(c.ring.total, "")); c.o.press(); assertTrue(c.o.active); c.o.press(); c.rest()
        // И наоборот: имя во время слушания по кнопке ничего не меняет.
        val b = World(); b.o.press("508"); b.o.woke(Found(b.ring.total, "пауза")); b.phrase("пауза"); b.rest()
        assertEquals(listOf("сигнал", "машина: media pause", "сказал: ok media"), b.log)
    }

    @Test fun incomingCallStopsTheAnswer() {
        val w = World(); w.speaking = CountDownLatch(1)
        w.o.press(); w.phrase("спасибо")
        waitFor("речь") { w.log.any { it.startsWith("сказал") } }
        w.call = true; w.lost(); w.rest()
        assertTrue(w.broken)
        // Звук забрал навигатор, звонка нет: Той договаривает.
        val n = World(); n.speaking = CountDownLatch(1)
        n.o.press(); n.phrase("спасибо")
        waitFor("речь") { n.log.any { it.startsWith("сказал") } }
        n.lost(); Thread.sleep(30)
        assertFalse(n.broken); n.speaking!!.countDown(); n.rest()
    }

    @Test fun closedServiceStaysClosed() {
        val w = World(); w.o.press(); w.o.close()
        assertFalse(w.held)
        w.o.press(); w.o.woke(Found(0, "")); w.o.command("громче"); Thread.sleep(30)
        assertEquals(listOf("сигнал"), w.log)
    }

    @Test fun callNeedsSilenceOrYes() {
        fun ask(answer: String, lostMic: Boolean = false): World {
            val w = World(); w.result = { VehicleExecutor.Result("Звоню Маше", true, AppActions.Contact("Маша", "1")) }
            w.o.press(); w.phrase("позвони Маше")
            waitFor("вопрос") { w.shown == State.CONFIRM }
            if (lostMic) w.o.micLost(true) else w.phrase(answer)
            waitFor("конец") { w.shown == State.IDLE || w.shown == State.NO_MIC }
            return w
        }
        assertTrue(ask("да").log.contains("звонок: Маша"))
        assertTrue(ask("давай звони").log.contains("звонок: Маша"))
        for (x in listOf("нет не ей", "ой подожди", "стоп", "да нет отмени")) assertFalse(x, ask(x).log.any { it.startsWith("звонок") })
        val dead = ask("", lostMic = true)
        assertFalse("микрофон молчит: водитель мог просить отмену", dead.log.any { it.startsWith("звонок") })
    }

    // ---------- память разговора, связки команд, чёрный ящик ----------

    @Test fun followUpCarriesTheTalk() {
        val w = World(); w.turn = { CloudClient.Turn(if (it.contains("завтра")) "Завтра снег" else "Сейчас ясно", emptyList(), null) }
        w.say("какая сегодня погода"); assertEquals(emptyList<String>(), w.history)
        w.say("громче")
        w.say("а завтра")
        assertEquals("облако: а завтра", w.log.last { it.startsWith("облако") })
        assertEquals(listOf("user: какая сегодня погода", "model: Сейчас ясно", "user: громче", "model: ok volume_step"), w.history)
        assertEquals("сказал: Завтра снег (разовое) (без сети)", w.log.last())
    }

    @Test fun cloudHearsBetterThanPhone() {
        val w = World(); w.turn = { CloudClient.Turn("Выиграл Зенит", emptyList(), null, heard = "кто выиграл матч") }
        w.say("хто выграл мач"); w.say("а с каким счётом")
        assertEquals(listOf("user: кто выиграл матч", "model: Выиграл Зенит"), w.history)
    }

    @Test fun twoCommandsOneAnswer() {
        val w = World(); w.result = { VehicleExecutor.Result(if (it.name == "wheel_heat") Lines.power(true, "подогрев руля") else Lines.temp(22.0, false)) }
        w.say("включи подогрев руля и поставь 22 градуса")
        assertEquals(listOf("сигнал", "машина: wheel_heat on", "машина: climate_temp 22", "сказал: Хорошо, включаю подогрев руля. И ставлю 22 градуса."), w.log)
    }

    @Test fun streetWeatherNeverTouchesClimate() {
        val w = World(); w.say("какая температура на улице")
        // Связи нет: отвечает датчик за бортом, климат не тронут.
        assertEquals(listOf("сигнал", "облако: какая температура на улице", "машина: car_status outside", "сказал: ok car_status"), w.log)
    }

    @Test fun recorderKeepsEveryStage() {
        val w = World(); w.turn = { CloudClient.Turn("Ответ \"в кавычках\"", emptyList(), null, heard = "кто такой Гагарин") }
        w.o.press("508"); w.phrase("кто такой Гагарин"); w.rest(); w.say("включи кондиционер")
        val d = w.o.recorder.dump()
        for (x in listOf("\"by\":\"508\"", "\"by\":\"btn\"", "\"path\":\"cloud\"", "\"path\":\"local\"", "climate_ac on=ok", "\"cloud\":\"кто такой Гагарин\"", "Ответ 'в кавычках'")) assertTrue("$x в $d", d.contains(x))
        repeat(30) { w.o.recorder.open("x") }
        assertEquals(20, w.o.recorder.count())
    }
}
