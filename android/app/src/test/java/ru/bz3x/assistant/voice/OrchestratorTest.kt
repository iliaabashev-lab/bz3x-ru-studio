package ru.bz3x.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.bz3x.assistant.VoiceService.State
import ru.bz3x.assistant.car.AppActions
import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.SafetyGate
import ru.bz3x.assistant.car.VehicleExecutor
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.sin

/** Разговор целиком на заглушках. Главное правило: что бы ни случилось, водитель что-то слышит, и Той возвращается в покой. */
class OrchestratorTest {
    private class World(var heard: String = "", val wakeOn: Boolean = true, guardMs: Long = 60_000) :
        FocusPort, MicPort, SttPort, ChimePort, MouthPort, CloudPort, CarPort, MemoryPort, VoiceOrchestrator.Ui {
        val log: MutableList<String> = Collections.synchronizedList(ArrayList())
        var call = false
        var held = false
        var silentMouth = false
        var deaf = false
        var turn: (String) -> CloudClient.Turn = { CloudClient.Turn("", emptyList(), null, CloudClient.NET) }
        var result: (CarAction) -> VehicleExecutor.Result = { VehicleExecutor.Result("ok ${it.name}") }
        var speaking: CountDownLatch? = null      // пока закрыта, Той «говорит»
        @Volatile var broken = false            // озвучку оборвали
        @Volatile var last = State.LOADING
        var decoded = 0

        override val ring = PcmRing(12f)
        override var wanted = false
        override val wakeReady = true
        override val wake get() = wakeOn
        val o = VoiceOrchestrator(this, this, this, this, this, this, this, guardMs).also { Diag.log = { _, _ -> }; it.attach(this, this) }

        override fun inCall() = call
        override fun take(): Boolean { if (call) return false; held = true; return true }
        override fun drop() { held = false }
        override fun deafen() { deaf = true }
        override fun hearAfter(ms: Long) { deaf = false }
        override fun loadWake() {}
        override fun feed(voice: FloatArray, total: Long) {}
        override fun restart() {}
        override fun decode(pcm: FloatArray): Future<String> { decoded = pcm.size; return CompletableFuture.completedFuture(heard) }
        override fun listen(after: () -> Unit) { log += "сигнал"; after() }
        override fun done() { log += "готово" }
        override fun error() { log += "ошибка" }
        override fun say(text: String, speech: Speech?): Boolean {
            log += "сказал: $text" + if (speech != null) " (запись)" else ""
            speaking?.await(5, TimeUnit.SECONDS)
            return !silentMouth
        }
        override fun stop() { broken = true; speaking?.countDown() }
        override fun warm() {}
        override fun turn(pcm: FloatArray, text: String, t: VehicleExecutor.Telemetry): CloudClient.Turn { log += "облако: $text"; return turn(text) }
        override fun abort() {}
        override fun refreshCity() {}
        override fun run(a: CarAction): VehicleExecutor.Result { log += "машина: $a"; return result(a) }
        override fun telemetry() = VehicleExecutor.Telemetry(0, 400, 70, 5f, 22f)
        override fun dial(c: AppActions.Contact): VehicleExecutor.Result { log += "звонок: ${c.name}"; return VehicleExecutor.Result("") }
        override fun dialog(on: Boolean) {}
        override fun keep(field: String, value: String) = "запомнил $field"
        override fun state(s: State) { last = s }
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
            while (System.currentTimeMillis() < until) { if (last == State.IDLE || last == State.READY) break; Thread.sleep(5) }
            assertTrue("не вернулся в покой: $last, $log", last == State.IDLE || last == State.READY)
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
        assertEquals(listOf("сигнал", "облако: какая завтра погода", "сказал: Завтра минус пять (запись)"), w.log)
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
        w.result = { VehicleExecutor.Result(SafetyGate.REFUSAL, false) }
        w.say("слушай а давай-ка багажничек там приоткрой немного будь другом")
        assertEquals("сказал: ${SafetyGate.REFUSAL}", w.log.last())
        assertFalse(w.log.any { it.contains("Открываю") })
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
        w.sound(0.8, 0.1); w.o.woke(at, "включи"); w.sound(0.6, 0.1); w.sound(1.0, 0.0003); w.rest()
        assertEquals(listOf("машина: climate_ac on", "сказал: ok climate_ac"), w.log)
        assertTrue("в разбор попало имя: ${w.decoded}", w.decoded >= 1.4 * 16000)
    }

    @Test fun nameAloneGivesChime() {
        val w = World()
        w.sound(1.0, 0.1); w.sound(0.6, 0.0003); w.o.woke(w.ring.total - 16000, ""); w.phrase("пауза"); w.rest()
        assertEquals(listOf("сигнал", "машина: media pause", "сказал: ok media"), w.log)
    }

    @Test fun phoneCallIsNotInterrupted() {
        val w = World(); w.call = true
        w.o.press(); w.o.woke(0, "включи"); Thread.sleep(30)
        assertTrue("${w.log}", w.log.isEmpty())
    }

    @Test fun callIsConfirmedBySilenceAndStoppedByWord() {
        fun world() = World().also { w -> w.result = { VehicleExecutor.Result("Звоню Маше", true, AppActions.Contact("Маша", "1")) } }
        val yes = world(); yes.o.press(); yes.phrase("позвони Маше")
        while (yes.last != State.CONFIRM) Thread.sleep(5)
        yes.sound(3.0, 0.0003); yes.rest()
        assertEquals("звонок: Маша", yes.log.last())
        val no = world(); no.o.press(); no.phrase("позвони Маше")
        while (no.last != State.CONFIRM) Thread.sleep(5)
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
        val b = World(guardMs = -3_300); b.o.press()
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
}
