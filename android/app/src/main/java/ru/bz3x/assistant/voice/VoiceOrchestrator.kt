package ru.bz3x.assistant.voice

import ru.bz3x.assistant.VoiceService.State
import ru.bz3x.assistant.car.AppActions
import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.VehicleExecutor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Разговор: покой → слушаю → думаю → говорю → покой. У каждого разговора свой номер: отмена кнопкой меняет
 * номер, и всё, что ещё выполняется по старому, результат выбрасывает. Ни одна ветка не кончается молчанием.
 * Каждый этап ограничен временем: зависший этап обрывает сторож, даёт сигнал и возвращает покой.
 */
class VoiceOrchestrator(
    private val focus: FocusPort,
    private val chimes: ChimePort,
    private val mouth: MouthPort,
    private val cloud: CloudPort,
    private val car: CarPort,
    private val memory: MemoryPort,
    private val ui: Ui,
    private val limits: Limits = Limits(),
    val recorder: FlightRecorder = FlightRecorder(),
    private val talk: DialogMemory = DialogMemory(),
) : MicEngine.Sink {
    interface Ui {
        fun state(s: State)
        fun line(who: String, text: String)
        fun turnOff(why: String)
    }

    /** Пределы этапов, мс. Думать: распознавание 8 с, облако 11,5 с, команды машине. Говорить: самый длинный ответ. */
    class Limits(val listen: Long = 10_000, val think: Long = 32_000, val speak: Long = 60_000, val chime: Long = 600)

    private enum class Phase { IDLE, LISTENING, PROCESSING, SPEAKING }

    /** Одно слушание. [from]: место начала фразы в записи. [prefix]: вопрос, на который ждём ответ. */
    private class Listen(
        val id: Int, @Volatile var from: Long, val woken: Boolean, val prefix: String, val call: AppActions.Contact?, val vad: Vad, val log: FlightRecorder.Flight,
    ) {
        val openedAt = System.nanoTime()
        @Volatile var early: Future<String>? = null
        var joined = false // кнопка нажата вслед за именем
    }

    private lateinit var mic: MicPort
    private lateinit var stt: SttPort
    @Volatile private var turns = worker()
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "toy-timer").apply { isDaemon = true } }

    private val lock = Any()
    @Volatile private var closed = false
    @Volatile private var phase = Phase.IDLE
    @Volatile private var gen = 0
    @Volatile private var stage = 0
    @Volatile private var listen: Listen? = null
    @Volatile private var flight: FlightRecorder.Flight? = null
    @Volatile private var vadHold = false
    @Volatile private var asleep = false
    @Volatile private var micDown = false
    private val room = Vad()                    // шум салона, копится всё время
    @Volatile private var loudAt = 0L           // место последнего громкого кадра
    @Volatile private var lastSaid = ""
    @Volatile private var lastTake = Take()

    private fun worker(): ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "toy-turn").apply { isDaemon = true } }

    /** Микрофон и распознавание сами зовут разговор, поэтому подключаются после него. */
    fun attach(mic: MicPort, stt: SttPort) {
        this.mic = mic
        this.stt = stt
        mic.wanted = memory.wake
        focus.onLoss(::soundTaken)
        cloud.refreshCity()
    }

    fun close() {
        synchronized(lock) { closed = true; gen++; listen = null; flight?.close("служба остановлена") }
        cloud.abort()
        mouth.stop()
        turns.shutdownNow()
        timer.shutdownNow()
        focus.drop()
    }

    private fun alive(id: Int) = gen == id

    /** Разговор идёт: проверки после сна его не трогают. */
    val active get() = phase != Phase.IDLE

    private fun restState() = when {
        asleep -> State.SLEEP
        micDown && mic.wanted -> State.NO_MIC
        memory.wake -> State.IDLE
        else -> State.READY
    }

    /** Экран погас: имя не слушаем. Кнопка на руле продолжает работать. */
    fun sleep(on: Boolean) {
        synchronized(lock) {
            if (asleep == on) return
            asleep = on
            if (phase == Phase.IDLE) {
                mic.wanted = memory.wake && !on
                stt.restart()
                ui.state(restState())
            }
        }
    }

    /** Настройки изменились: применить в покое сразу. */
    fun refresh() {
        if (memory.wake && !stt.wakeReady) stt.loadWake()
        synchronized(lock) {
            if (phase == Phase.IDLE) {
                mic.wanted = memory.wake && !asleep
                ui.state(restState())
            }
        }
        mouth.warm()
    }

    // ---------- начало и отмена ----------

    /** Кнопка: в покое слушать, во время ответа перебить и слушать, в остальное время отменить. [by]: какая кнопка. */
    fun press(by: String = "btn") {
        synchronized(lock) {
            if (closed) return
            if (focus.inCall()) {
                Diag.log("toy", "кнопка во время звонка: не мешаю")
                return
            }
            val l = listen
            when (phase) {
                Phase.IDLE -> open(by, speaking = mic.ring.total - loudAt < Dsp.RATE * 3 / 10 && loudAt > 0)
                Phase.SPEAKING -> { flight?.close("перебит кнопкой"); mouth.stop(); mic.hearAfter(HEAR_MS); open(by, speaking = false) }
                // Сказал «Той» и тут же нажал кнопку: это одна просьба, а не отмена.
                Phase.LISTENING -> if (l != null && l.woken && !l.joined && System.nanoTime() - l.openedAt < SAME_INTENT_MS * 1_000_000) {
                    l.joined = true
                    Diag.log("toy", "кнопка вслед за именем: слушаю дальше")
                } else cancel()
                Phase.PROCESSING -> cancel()
            }
        }
    }

    private fun cancel() {
        synchronized(lock) {
            val id = ++gen
            listen = null
            flight?.close("отменён кнопкой")
            cloud.abort()
            mouth.stop()
            Diag.log("toy", "отменено")
            chimes.done()
            rest(id)
        }
    }

    /** Звук забрал звонок: замолчать и отпустить микрофон. Навигатор или сообщение ответу не мешают. */
    private fun soundTaken() {
        if (phase == Phase.IDLE) return
        if (focus.inCall()) return interrupted()
        // Режим телефона меняется чуть позже, чем приходит отказ от звука.
        later(CALL_CHECK_MS) { if (phase != Phase.IDLE && focus.inCall()) interrupted() }
    }

    private fun interrupted() {
        synchronized(lock) {
            if (phase == Phase.IDLE) return
            val id = ++gen
            listen = null
            flight?.close("прерван звонком")
            cloud.abort()
            mouth.stop()
            Diag.log("toy", "звонок: разговор прерван")
            rest(id)
        }
    }

    private fun waits() = !closed && phase == Phase.IDLE && !asleep && memory.wake && !focus.inCall()

    /**
     * Место, похожее на имя (поток toy-wake). Его слушает точная модель: радио и разговор в салоне Тоя не будят. Не успела
     * за [WAKE_CHECK_MS]: верим первой, если она услышала само имя.
     */
    fun woke(f: Found): WakeWord.Verdict {
        if (!waits()) return WakeWord.Verdict.NO
        val until = System.nanoTime() + WAKE_CHECK_MS * 1_000_000
        var heard: String? = null
        val v = WakeWord.check(f) { lead -> again(f.at - (lead * Dsp.RATE).toLong(), until).also { if (it != null) heard = it } }
        if (v != WakeWord.Verdict.YES) {
            if (v == WakeWord.Verdict.NO && f.sure) Diag.log("toy", "это не имя: «$heard»")
            return v
        }
        synchronized(lock) {
            if (!waits()) return WakeWord.Verdict.NO
            Diag.log("toy", "имя услышано" + if (f.rest.isBlank()) "" else ", команда слитно")
            // Фраза продолжается: сигнал не даём и запись берём с самого имени.
            val merged = f.whole || f.rest.isNotBlank() || mic.ring.total - loudAt < Dsp.RATE / 5
            open("ww", speaking = merged, woken = true, from = if (merged) f.at - Dsp.RATE / 4 else null)
        }
        return v
    }

    /** Запись с отметки [from] ушами точной модели; null, если она занята или не готова. */
    private fun again(from: Long, until: Long): String? = try {
        stt.confirm(mic.ring.since(from))?.get(maxOf(1L, until - System.nanoTime()), TimeUnit.NANOSECONDS)
    } catch (_: TimeoutException) {
        null
    } catch (_: ExecutionException) {
        null
    }

    private fun open(
        by: String, speaking: Boolean, woken: Boolean = false, from: Long? = null, prefix: String = "", call: AppActions.Contact? = null, waitMs: Int = WAIT_MS,
    ) {
        synchronized(lock) {
            if (closed) return
            if (!focus.take()) { // начался звонок
                flight?.close("звонок")
                if (phase != Phase.IDLE) rest(gen)
                return
            }
            val id = ++gen
            val now = mic.ring.total
            // Запас до нажатия есть, только если микрофон работал в покое. Иначе раньше лежит прошлая фраза.
            val warm = phase == Phase.IDLE && memory.wake && !asleep
            val start = from ?: if (!warm) now else if (speaking) now - PRE_ROLL else now - Dsp.RATE / 5
            val vad = Vad(waitMs).also { it.adopt(room); it.reset(speaking) }
            flight?.close("продолжен")
            val log = recorder.open(by).also { it.rms = mic.rms }
            flight = log
            vadHold = !speaking
            mic.wanted = true
            phase = Phase.LISTENING
            listen = Listen(id, start, woken, prefix, call, vad, log)
            car.dialog(true)
            ui.state(if (call != null) State.CONFIRM else State.LISTENING)
            // Пока звучит сигнал, запись идёт, но речью он не считается. Чужой или зависший сигнал слушать не мешает.
            if (!speaking) {
                chimes.listen { if (alive(id)) vadHold = false }
                later(limits.chime) { if (alive(id)) vadHold = false }
            }
            // Микрофон может не дать ни одного кадра: слушание всё равно закончится.
            later(waitMs + limits.listen) {
                listen?.takeIf { it.id == id }?.let {
                    Diag.err("микрофон", "нет звука, слушание прервано")
                    micDown = true
                    finish(it, true)
                }
            }
        }
        if (call == null) cloud.prewarm()
        cloud.refreshCity()
    }

    private fun later(ms: Long, body: () -> Unit) {
        try {
            timer.schedule({ try { body() } catch (t: Throwable) { Diag.err("разговор", "сторож: ${t.javaClass.simpleName}") } }, ms, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    /** Новый этап разговора [id]: у него [ms] времени, потом сторож обрывает разговор. */
    private fun limit(id: Int, ms: Long, what: String) {
        val my = synchronized(lock) { ++stage }
        later(ms) { if (alive(id) && stage == my && listen == null) expired(id, what) }
    }

    private fun expired(id: Int, what: String) {
        synchronized(lock) {
            if (!alive(id) || phase == Phase.IDLE || closed) return
            Diag.err("разговор", "$what: этап завис, прерван")
            flight?.let { it.error = Diag.lastErr; it.close("завис") }
            val next = ++gen
            val stuck = turns
            turns = worker() // поток застрял: следующая фраза пойдёт по новому
            stuck.shutdownNow()
            cloud.abort()
            mouth.stop()
            chimes.error()
            rest(next)
        }
    }

    /** Вернуться в покой, если разговор [id] ещё текущий. */
    private fun rest(id: Int) {
        synchronized(lock) {
            if (!alive(id)) return
            listen = null
            phase = Phase.IDLE
            stage++
            vadHold = false
            flight?.let { if (it.error.isEmpty() && it.end.isEmpty() && it.said.isEmpty()) it.close("без ответа") else it.close("готово") }
            flight = null
            focus.drop()
            car.dialog(false)
            mic.hearAfter(HEAR_MS)
            mic.wanted = memory.wake && !asleep
            stt.restart()
            ui.state(restState())
        }
    }

    // ---------- звук с микрофона (поток toy-mic) ----------

    override fun frame(level: FloatArray, voice: FloatArray) {
        val loud = room.isLoud(Dsp.rms(level))
        if (loud) loudAt = mic.ring.total
        val l = listen
        if (l == null) {
            room.idle(level)
            if (phase == Phase.IDLE && memory.wake && !asleep) stt.feed(voice, mic.ring.total)
            return
        }
        if (vadHold) return
        if (loud(l, level)) { l.early?.cancel(false); l.early = null } // речь продолжилась: ранний разбор устарел
        when (l.vad.frame(level)) {
            Vad.Event.SPEECH -> l.from = maxOf(l.from, mic.ring.total - PRE_ROLL)
            Vad.Event.PAUSE -> { l.early?.cancel(false); l.early = stt.decode(mic.ring.since(l.from)) }
            Vad.Event.END -> finish(l, false)
            Vad.Event.SILENCE -> finish(l, true)
            Vad.Event.NONE -> {}
        }
    }

    private fun loud(l: Listen, level: FloatArray) = l.early != null && l.vad.isLoud(Dsp.rms(level))

    override fun micLost(lost: Boolean) {
        val l = listen
        if (micDown == lost && (!lost || l == null)) return
        micDown = lost
        // Во время слушания микрофон пропал: не ждать вечно, а сказать об этом сигналом.
        if (lost && l != null) finish(l, true)
        if (phase == Phase.IDLE) ui.state(restState())
    }

    private fun finish(l: Listen, silent: Boolean) {
        synchronized(lock) {
            if (listen !== l || !alive(l.id)) return
            listen = null
            phase = Phase.PROCESSING
        }
        l.log.heard()
        l.log.rms = maxOf(l.log.rms, mic.rms)
        val pcm = if (silent) FloatArray(0) else mic.ring.since(l.from).let { it.copyOf(maxOf(0, it.size - TAIL_CUT)) }
        l.log.recMs = (pcm.size * 1000L / Dsp.RATE).toInt()
        run(l.id) { process(l, pcm, silent) }
    }

    private fun run(id: Int, body: () -> Unit) {
        limit(id, limits.think, "ответ")
        try {
            turns.execute {
                try {
                    if (alive(id)) body()
                } catch (_: InterruptedException) {
                } catch (t: Throwable) {
                    Diag.err("разговор", "${t.javaClass.simpleName} ${t.message}")
                    if (alive(id)) { flight?.error = Diag.lastErr; chimes.error() }
                } finally {
                    if (alive(id) && listen == null) rest(id)
                }
            }
        } catch (_: RejectedExecutionException) {
            if (!closed) { chimes.error(); rest(id) }
        }
    }

    // ---------- разбор фразы (поток toy-turn) ----------

    private fun ms(from: Long) = ((System.nanoTime() - from) / 1_000_000).toInt()

    private fun process(l: Listen, pcm: FloatArray, silent: Boolean) {
        ui.state(State.THINKING)
        if (l.call != null) return confirm(l, pcm, silent)
        if (silent) {
            l.log.route = "тишина"
            if (micDown) { Diag.err("микрофон", "звука нет"); l.log.error = Diag.lastErr; chimes.error() } else chimes.done()
            l.log.close(if (micDown) "микрофон молчит" else "тишина")
            return
        }
        val text = heard(l, pcm)
        if (!alive(l.id)) return
        ui.line("Водитель", text.ifBlank { "(не разобрано)" })
        var route = OfflineCommandRouter.route(text)
        if (l.prefix.isNotEmpty() && route !is Route.Cancel) {
            val joined = OfflineCommandRouter.route(l.prefix + " " + text)
            if (joined is Route.Local) route = joined
        }
        l.log.route = route.javaClass.simpleName + ((route as? Route.Cloud)?.let { ": ${it.why}" } ?: "")
        l.log.path = if (route is Route.Cloud || route is Route.Junk) "cloud" else "local"
        Diag.log("route", l.log.route)
        when (route) {
            is Route.Cancel -> { l.log.close("отменён словом"); chimes.done() }
            is Route.TurnOff -> { say(l.id, Phrases.BYE); if (alive(l.id)) ui.turnOff("голосом") }
            is Route.Repeat -> say(l.id, lastSaid.ifBlank { Phrases.NOTHING }, lastTake)
            is Route.Say -> answer(l.id, text, mouth.choose(Phrases.options(route.text)), Take(own = route.text.none { it.isDigit() } || route.text == Phrases.DEGREES))
            is Route.Profile -> say(l.id, memory.keep(route.field, route.value))
            is Route.Local -> perform(l.id, text, route.actions, null)
            is Route.Junk -> ask(l, pcm, "", emptyList())
            is Route.Cloud -> ask(l, pcm, text, route.local)
        }
    }

    private fun heard(l: Listen, pcm: FloatArray): String {
        val from = System.nanoTime()
        val t = try {
            (l.early ?: stt.decode(pcm)).get(STT_S, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            Diag.err("распознавание", e.javaClass.simpleName)
            l.log.error = Diag.lastErr
            ""
        }
        l.log.sttMs = ms(from)
        l.log.local = t
        return if (l.woken) WakeWord.stripHeard(t) else WakeWord.strip(t)
    }

    private fun ask(l: Listen, pcm: FloatArray, text: String, local: List<CarAction>) {
        val t = car.telemetry()
        val from = System.nanoTime()
        val r = cloud.turn(pcm, text, t, talk.recent())
        l.log.cloudMs = ms(from)
        l.log.cloud = r.heard
        if (!alive(l.id)) return
        if (r.error.isNotEmpty()) {
            Diag.err("облако", r.error)
            l.log.error = Diag.lastErr
            when {
                // Команда внутри фразы понятна и без облака.
                local.isNotEmpty() -> perform(l.id, text, local, null)
                text.count { it.isLetter() } < 2 -> say(l.id, Phrases.REPEAT)
                r.error == "код 401" || r.error == "код 403" -> say(l.id, Phrases.BAD_KEY)
                r.error == "код 429" -> say(l.id, Phrases.WAIT)
                r.error == "нет ключа облака" -> say(l.id, Phrases.NO_TOKEN)
                else -> say(l.id, Phrases.NO_NET)
            }
            return
        }
        val asked = r.heard.ifBlank { text }
        if (r.actions.isEmpty()) {
            if (r.say.isBlank()) return say(l.id, Phrases.REPEAT)
            return reply(l.id, asked, r)
        }
        perform(l.id, asked, r.actions, r)
    }

    /** Ответ облака на вопрос. Его речь приехала вместе с ним, а постоянная фраза уже записана в машине. */
    private fun reply(id: Int, asked: String, r: CloudClient.Turn) {
        talk.keep(asked, r.say, cloud = true)
        answer(id, asked, r.say, Take(r.speech, tried = !r.fixed, waitS = r.voiceWait, own = r.fixed), kept = true)
    }

    /**
     * Выполнить и сказать правду. О командах говорит сама машина своими записанными фразами, даже если их понимало облако:
     * так ответ звучит сразу, одним голосом и не тратит норму. Был и вопрос: следом ответ облака.
     */
    private fun perform(id: Int, text: String, actions: List<CarAction>, r: CloudClient.Turn?) {
        val log = flight
        val from = System.nanoTime()
        val out = ArrayList<Pair<CarAction, VehicleExecutor.Result>>()
        for (a in actions) {
            if (!alive(id)) return
            val done = car.run(a)
            log?.action(a.toString(), done.ok, done.say)
            out += a to done
        }
        log?.carMs = ms(from)
        val call = out.firstNotNullOfOrNull { it.second.call }
        answer(id, text, mouth.choose(Replies.join(out)), Take(own = !Replies.once(out)))
        if (r != null && r.extra && r.say.isNotBlank() && call == null && alive(id)) reply(id, text, r)
        if (call != null && alive(id)) open("звонок", speaking = false, call = call, waitMs = CONFIRM_MS)
    }

    /** Ответ; если это вопрос водителю, сразу слушаем дальше. [kept]: обмен уже записан в память разговора. */
    private fun answer(id: Int, asked: String, text: String, take: Take = Take(), kept: Boolean = false) {
        if (!kept) talk.keep(asked, text, cloud = false)
        say(id, text, take)
        if (alive(id) && text.trimEnd().endsWith("?")) open("вопрос", speaking = false, prefix = asked)
    }

    /**
     * «Звоню Маше»: тишина значит «да», слово отказа отменяет. Микрофон молчит или сказано что-то другое: звонка
     * нет, ведь водитель мог просить отмену и не быть услышан.
     */
    private fun confirm(l: Listen, pcm: FloatArray, silent: Boolean) {
        val text = if (silent) "" else heard(l, pcm)
        if (!alive(l.id)) return
        val said = text.lowercase().filter { it.isLetter() || it == ' ' }.trim()
        val agreed = said.length < 2 || YES.containsMatchIn(said) && !NO.containsMatchIn(said)
        if (silent && micDown || !agreed) return say(l.id, mouth.choose(Phrases.options(Phrases.NO_CALL)))
        val r = car.dial(l.call!!)
        l.log.action("звонок", r.ok, r.say)
        if (!r.ok) say(l.id, r.say) else l.log.close("звоню")
    }

    private fun say(id: Int, text: String, take: Take = Take()) {
        synchronized(lock) {
            if (!alive(id)) return
            phase = Phase.SPEAKING
            mic.deafen()
        }
        val log = flight
        limit(id, limits.speak, "голос")
        ui.state(State.SPEAKING)
        ui.line("Той", text)
        lastSaid = text
        lastTake = Take(own = take.own)
        log?.said = text
        log?.answering()
        val ok = try { mouth.say(text, take) } finally { if (alive(id)) mic.hearAfter(HEAR_MS) }
        log?.voice = mouth.last
        if (!ok && alive(id)) { log?.error = "фраза не прозвучала"; chimes.error() }
    }

    /** Проверка голоса с экрана Той и фраза от студии. */
    fun announce(text: String) = outside("экран") { id, _ -> say(id, text) }

    /** Текст вместо голоса: для проверки без микрофона. */
    fun command(text: String) = outside("текст") { id, log ->
        val l = Listen(id, 0, false, "", null, room, log)
        l.early = CompletableFuture.completedFuture(text)
        process(l, FloatArray(0), false)
    }

    private fun outside(by: String, body: (Int, FlightRecorder.Flight) -> Unit) {
        val log: FlightRecorder.Flight
        val id = synchronized(lock) {
            if (closed || phase != Phase.IDLE || !focus.take()) {
                Diag.log("toy", "занят, «$by» пропущен")
                return
            }
            phase = Phase.PROCESSING
            log = recorder.open(by).also { it.heard() }
            flight = log
            ++gen
        }
        run(id) { body(id, log) }
    }

    companion object {
        private const val WAIT_MS = 3_500
        private const val CONFIRM_MS = 2_500
        private const val HEAR_MS = 250L
        private const val STT_S = 8L
        private const val WAKE_CHECK_MS = 1_200L
        private const val SAME_INTENT_MS = 700L
        private const val CALL_CHECK_MS = 400L
        private const val PRE_ROLL = Dsp.RATE * 3L / 2
        private const val TAIL_CUT = Dsp.RATE / 2 // из 750 мс тишины в конце остаётся четверть секунды
        private val NO = Regex("отмен|не надо|не звони|стоп|(^| )нет( |$)|не нужно|не туда|потом")
        private val YES = Regex("(^| )(да|ага|угу|давай|звони|конечно|верно|точно|хорошо|ладно|ок|окей)( |$)")
    }
}
