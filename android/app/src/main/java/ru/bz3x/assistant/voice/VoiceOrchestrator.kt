package ru.bz3x.assistant.voice

import ru.bz3x.assistant.VoiceService.State
import ru.bz3x.assistant.car.AppActions
import ru.bz3x.assistant.car.CarAction
import ru.bz3x.assistant.car.VehicleExecutor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Разговор: покой → слушаю → думаю → говорю → покой. У каждого разговора свой номер: отмена кнопкой меняет
 * номер, и всё, что ещё выполняется по старому, результат выбрасывает. Ни одна ветка не кончается молчанием.
 */
class VoiceOrchestrator(
    private val focus: FocusPort,
    private val chimes: ChimePort,
    private val mouth: MouthPort,
    private val cloud: CloudPort,
    private val car: CarPort,
    private val memory: MemoryPort,
    private val ui: Ui,
    private val guardMs: Long = LISTEN_MAX_MS,
) : MicEngine.Sink {
    interface Ui {
        fun state(s: State)
        fun line(who: String, text: String)
        fun turnOff(why: String)
    }

    private enum class Phase { IDLE, LISTENING, PROCESSING, SPEAKING }

    /** Одно слушание. [from]: место начала фразы в записи. [prefix]: вопрос, на который ждём ответ. */
    private class Listen(val id: Int, @Volatile var from: Long, val woken: Boolean, val prefix: String, val call: AppActions.Contact?, val vad: Vad) {
        @Volatile var early: Future<String>? = null
    }

    private lateinit var mic: MicPort
    private lateinit var stt: SttPort
    private val turns = Executors.newSingleThreadExecutor { Thread(it, "toy-turn").apply { isDaemon = true } }

    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "toy-timer").apply { isDaemon = true } }

    private val lock = Any()
    @Volatile private var phase = Phase.IDLE
    @Volatile private var gen = 0
    @Volatile private var listen: Listen? = null
    @Volatile private var vadHold = false
    @Volatile private var asleep = false
    @Volatile private var micDown = false
    private val room = Vad()          // шум салона, копится всё время
    private var loudAt = 0L           // место последнего громкого кадра
    private var lastSaid = ""

    /** Микрофон и распознавание сами зовут разговор, поэтому подключаются после него. */
    fun attach(mic: MicPort, stt: SttPort) {
        this.mic = mic
        this.stt = stt
        mic.wanted = memory.wake
        cloud.refreshCity()
    }

    fun close() {
        synchronized(lock) { gen++; listen = null }
        cloud.abort()
        mouth.stop()
        turns.shutdownNow()
        timer.shutdownNow()
        focus.drop()
    }

    private fun alive(id: Int) = gen == id

    private fun restState() = when {
        asleep -> State.SLEEP
        micDown && mic.wanted -> State.NO_MIC
        memory.wake -> State.IDLE
        else -> State.READY
    }

    /** Экран погас: имя не слушаем. Кнопка на руле продолжает работать. */
    fun sleep(on: Boolean) {
        synchronized(lock) {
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

    /** Кнопка: в покое слушать, во время ответа перебить и слушать, в остальное время отменить. */
    fun press() {
        synchronized(lock) {
            if (focus.inCall()) {
                Diag.log("toy", "кнопка во время звонка: не мешаю")
                return
            }
            when (phase) {
                Phase.IDLE -> open(speaking = mic.ring.total - loudAt < Dsp.RATE * 3 / 10 && loudAt > 0)
                Phase.SPEAKING -> { mouth.stop(); mic.hearAfter(HEAR_MS); open(speaking = false) }
                else -> cancel()
            }
        }
    }

    private fun cancel() {
        synchronized(lock) {
            val id = ++gen
            listen = null
            cloud.abort()
            mouth.stop()
            Diag.log("toy", "отменено")
            chimes.done()
            rest(id)
        }
    }

    /** Имя услышано. [at]: его место в записи, [rest]: что уже сказано после него. */
    fun woke(at: Long, rest: String) {
        synchronized(lock) {
            if (phase != Phase.IDLE || asleep || !memory.wake || focus.inCall()) return
            Diag.log("toy", "имя услышано" + if (rest.isBlank()) "" else ", команда слитно")
            // Фраза продолжается: сигнал не даём и запись берём с самого имени.
            val merged = rest.isNotBlank() || mic.ring.total - loudAt < Dsp.RATE / 5
            open(speaking = merged, woken = true, from = if (merged) at - Dsp.RATE / 4 else null)
        }
    }

    private fun open(
        speaking: Boolean, woken: Boolean = false, from: Long? = null, prefix: String = "", call: AppActions.Contact? = null, waitMs: Int = WAIT_MS,
    ) {
        synchronized(lock) {
            if (!focus.take()) return
            val id = ++gen
            val now = mic.ring.total
            // Запас до нажатия есть, только если микрофон работал в покое. Иначе раньше лежит прошлая фраза.
            val warm = phase == Phase.IDLE && memory.wake && !asleep
            val start = from ?: if (!warm) now else if (speaking) now - PRE_ROLL else now - Dsp.RATE / 5
            val vad = Vad(waitMs).also { it.adopt(room); it.reset(speaking) }
            vadHold = !speaking
            mic.wanted = true
            phase = Phase.LISTENING
            listen = Listen(id, start, woken, prefix, call, vad)
            car.dialog(true)
            ui.state(if (call != null) State.CONFIRM else State.LISTENING)
            // Пока звучит сигнал, запись идёт, но речью он не считается.
            if (!speaking) chimes.listen { vadHold = false }
            // Микрофон может не дать ни одного кадра: слушание всё равно закончится.
            guard(id, waitMs + guardMs)
        }
        cloud.refreshCity()
    }

    private fun guard(id: Int, ms: Long) {
        try {
            timer.schedule({
                listen?.takeIf { it.id == id }?.let {
                    Diag.err("микрофон", "нет звука, слушание прервано")
                    micDown = true
                    finish(it, true)
                }
            }, ms, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    /** Вернуться в покой, если разговор [id] ещё текущий. */
    private fun rest(id: Int) {
        synchronized(lock) {
            if (!alive(id)) return
            listen = null
            phase = Phase.IDLE
            vadHold = false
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
        val pcm = if (silent) FloatArray(0) else mic.ring.since(l.from).let { it.copyOf(maxOf(0, it.size - TAIL_CUT)) }
        run(l.id) { process(l, pcm, silent) }
    }

    private fun run(id: Int, body: () -> Unit) {
        try {
            turns.execute {
                try {
                    if (alive(id)) body()
                } catch (_: InterruptedException) {
                } catch (t: Throwable) {
                    Diag.err("разговор", "${t.javaClass.simpleName} ${t.message}")
                    if (alive(id)) chimes.error()
                } finally {
                    if (alive(id) && listen == null) rest(id)
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    // ---------- разбор фразы (поток toy-turn) ----------

    private fun process(l: Listen, pcm: FloatArray, silent: Boolean) {
        ui.state(State.THINKING)
        if (l.call != null) return confirm(l, pcm, silent)
        if (silent) {
            if (micDown) { Diag.err("микрофон", "звука нет"); chimes.error() } else chimes.done()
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
        Diag.log("route", route.javaClass.simpleName + ((route as? Route.Cloud)?.let { ": ${it.why}" } ?: ""))
        when (route) {
            is Route.Cancel -> chimes.done()
            is Route.TurnOff -> { say(l.id, Phrases.BYE); if (alive(l.id)) ui.turnOff("голосом") }
            is Route.Repeat -> say(l.id, lastSaid.ifBlank { Phrases.NOTHING })
            is Route.Say -> answer(l.id, text, route.text)
            is Route.Profile -> say(l.id, memory.keep(route.field, route.value))
            is Route.Local -> perform(l.id, text, route.actions, "", null)
            is Route.Junk -> ask(l, pcm, "", emptyList())
            is Route.Cloud -> ask(l, pcm, text, route.local)
        }
    }

    private fun heard(l: Listen, pcm: FloatArray): String {
        val t = try {
            (l.early ?: stt.decode(pcm)).get(STT_S, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            Diag.err("распознавание", e.javaClass.simpleName)
            ""
        }
        return if (l.woken) WakeWord.stripHeard(t) else WakeWord.strip(t)
    }

    private fun ask(l: Listen, pcm: FloatArray, text: String, local: List<CarAction>) {
        val r = cloud.turn(pcm, text, car.telemetry())
        if (!alive(l.id)) return
        if (r.error.isNotEmpty()) {
            Diag.err("облако", r.error)
            when {
                // Команда внутри фразы понятна и без облака.
                local.isNotEmpty() -> perform(l.id, text, local, "", null)
                text.count { it.isLetter() } < 2 -> say(l.id, Phrases.REPEAT)
                r.error == "код 401" || r.error == "код 403" -> say(l.id, Phrases.BAD_KEY)
                r.error == "код 429" -> say(l.id, Phrases.WAIT)
                r.error == "нет ключа облака" -> say(l.id, Phrases.NO_TOKEN)
                else -> say(l.id, Phrases.NO_NET)
            }
            return
        }
        if (r.actions.isEmpty()) return answer(l.id, text, r.say.ifBlank { Phrases.REPEAT }, r.speech)
        perform(l.id, text, r.actions, r.say, r.speech)
    }

    /** Выполнить и сказать правду: отказ машины звучит вместо ответа облака. */
    private fun perform(id: Int, text: String, actions: List<CarAction>, say: String, speech: Speech?) {
        val out = ArrayList<Pair<CarAction, VehicleExecutor.Result>>()
        for (a in actions) {
            if (!alive(id)) return
            out += a to car.run(a)
        }
        val failed = out.filter { !it.second.ok }
        val call = out.firstNotNullOfOrNull { it.second.call }
        // Показания машины облако не знает точнее самой машины: они звучат всегда.
        val facts = out.filter { it.first.name in FACTS }.map { it.second.say }
        when {
            failed.isNotEmpty() -> say(id, join(out.map { it.second.say }))
            say.isBlank() || call != null -> answer(id, text, join(out.map { it.second.say }))
            facts.isNotEmpty() -> say(id, join(facts))
            else -> answer(id, text, say, speech)
        }
        if (call != null && alive(id)) open(speaking = false, call = call, waitMs = CONFIRM_MS)
    }

    private fun join(parts: List<String>): String {
        val p = parts.filter { it.isNotBlank() }.distinct()
        return if (p.size < 2) p.firstOrNull() ?: "Готово" else p.joinToString(" ") { it.trimEnd('.') + "." }
    }

    /** Ответ; если это вопрос водителю, сразу слушаем дальше. */
    private fun answer(id: Int, asked: String, text: String, speech: Speech? = null) {
        say(id, text, speech)
        if (alive(id) && text.trimEnd().endsWith("?")) open(speaking = false, prefix = asked)
    }

    private fun confirm(l: Listen, pcm: FloatArray, silent: Boolean) {
        val text = if (silent) "" else heard(l, pcm)
        if (!alive(l.id)) return
        if (NO.containsMatchIn(text.lowercase())) return say(l.id, Phrases.NO_CALL)
        val r = car.dial(l.call!!)
        if (!r.ok) say(l.id, r.say)
    }

    private fun say(id: Int, text: String, speech: Speech? = null) {
        synchronized(lock) {
            if (!alive(id)) return
            phase = Phase.SPEAKING
            mic.deafen()
        }
        ui.state(State.SPEAKING)
        ui.line("Той", text)
        if (text != lastSaid) lastSaid = text
        val ok = try { mouth.say(text, speech) } finally { if (alive(id)) mic.hearAfter(HEAR_MS) }
        if (!ok && alive(id)) chimes.error()
    }

    /** Проверка голоса с экрана Той и фраза от студии. */
    fun announce(text: String) {
        val id = synchronized(lock) {
            if (phase != Phase.IDLE || !focus.take()) return
            phase = Phase.PROCESSING
            ++gen
        }
        run(id) { say(id, text) }
    }

    /** Текст вместо голоса: для проверки без микрофона. */
    fun command(text: String) {
        val id = synchronized(lock) {
            if (phase != Phase.IDLE || !focus.take()) return
            phase = Phase.PROCESSING
            ++gen
        }
        run(id) {
            val l = Listen(id, 0, false, "", null, room)
            l.early = CompletableFuture.completedFuture(text)
            process(l, FloatArray(0), false)
        }
    }

    companion object {
        private const val WAIT_MS = 3_500
        private const val CONFIRM_MS = 2_500
        private const val HEAR_MS = 250L
        private const val STT_S = 8L
        private const val LISTEN_MAX_MS = 10_000L
        private const val PRE_ROLL = Dsp.RATE * 3L / 2
        private const val TAIL_CUT = Dsp.RATE / 2 // из 750 мс тишины в конце остаётся четверть секунды
        private val FACTS = setOf("car_status", "now_playing")
        private val NO = Regex("отмен|не надо|не звони|стоп|^нет|не нужно")
    }
}
