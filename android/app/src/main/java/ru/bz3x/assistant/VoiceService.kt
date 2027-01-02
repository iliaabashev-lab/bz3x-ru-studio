package ru.bz3x.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import ru.bz3x.assistant.car.HardKeyClient
import ru.bz3x.assistant.car.KeyFilter
import ru.bz3x.assistant.car.VehicleExecutor
import ru.bz3x.assistant.voice.AudioFocusController
import ru.bz3x.assistant.voice.CloudClient
import ru.bz3x.assistant.voice.Diag
import ru.bz3x.assistant.voice.MemoryPort
import ru.bz3x.assistant.voice.MicEngine
import ru.bz3x.assistant.voice.MouthV2
import ru.bz3x.assistant.voice.Phrases
import ru.bz3x.assistant.voice.Stt
import ru.bz3x.assistant.voice.VoiceChimes
import ru.bz3x.assistant.voice.VoiceOrchestrator
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Служба Тоя на переднем плане: держит микрофон, связь с машиной и кнопку на руле. Сам разговор ведёт
 * VoiceOrchestrator. Кнопка поверх экрана рисуется, только если её включили в настройках.
 *
 * Магнитола не перезагружается, а засыпает вместе с машиной. После сна, включения экрана и возвращения сети
 * служба проверяет связи с машиной, подписку на кнопку, микрофон и облако, не дожидаясь первой неудачной фразы.
 */
class VoiceService : Service(), VoiceOrchestrator.Ui {
    enum class State(val title: String, val color: Int) {
        LOADING("Загрузка", 0xFF5C6B73.toInt()),
        IDLE("Жду «Той» или кнопку на руле", 0xFF2E3B42.toInt()),
        READY("Жду кнопку", 0xFF2E3B42.toInt()),
        LISTENING("Слушаю", 0xFF4CC3C9.toInt()),
        THINKING("Думаю", 0xFFE0B45C.toInt()),
        SPEAKING("Говорю", 0xFF7BC96F.toInt()),
        CONFIRM("Звонить?", 0xFFE0745C.toInt()),
        SLEEP("Сон", 0xFF1A2226.toInt()),
        NO_MIC("Нет микрофона", 0xFFE0745C.toInt()),
    }

    private lateinit var keys: HardKeyClient
    private lateinit var car: VehicleExecutor
    private lateinit var focus: AudioFocusController
    private lateinit var cloud: CloudClient
    private lateinit var mouth: MouthV2
    private lateinit var chimes: VoiceChimes
    private lateinit var mic: MicEngine
    private lateinit var stt: Stt
    private lateinit var talker: VoiceOrchestrator
    private val filter = KeyFilter()
    private val main = Handler(Looper.getMainLooper())
    private var orb: View? = null
    private var keysOn = false
    private val watchThread = HandlerThread("toy-watch")
    private lateinit var watch: Handler
    private var ticks = 0L          // ход часов вместе со сном и без него: разница и есть сон
    private var wokeAt = 0L
    private var onlineAt = 0L
    private var net: ConnectivityManager.NetworkCallback? = null

    private val memory = object : MemoryPort {
        override val wake get() = Prefs.wake

        override fun keep(field: String, value: String): String = when (field) {
            "home" -> { Prefs.home = value; Phrases.HOME_KEPT }
            "work" -> { Prefs.work = value; Phrases.WORK_KEPT }
            else -> { Prefs.navigator = value; if (value == "2gis") Phrases.BY_2GIS else Phrases.BY_YANDEX }
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val off = i.action == Intent.ACTION_SCREEN_OFF
            talker.sleep(off)
            if (!off) watch.post { awake(if (i.action == Intent.ACTION_USER_PRESENT) "водитель на месте" else "экран включился", slept()) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTE, note(State.LOADING))
        if (!Prefs.enabled) {
            // Служба поднята системой или в обход start(), а водитель Тоя выключил.
            Journal.w("toy", "выключен водителем: служба не запускается")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        keys = HardKeyClient(this) { event, long -> key(event, if (long) "служба клавиш, долгое" else "служба клавиш") }
        car = VehicleExecutor(this, keys)
        focus = AudioFocusController(this)
        cloud = CloudClient(this)
        mouth = MouthV2(this, cloud)
        chimes = VoiceChimes()
        talker = VoiceOrchestrator(focus, chimes, mouth, cloud, car, memory, this)
        mic = MicEngine(talker, focus::inCall)
        stt = Stt(this, talker::woke)
        watchThread.start()
        watch = Handler(watchThread.looper)
        self = this
        registerReceiver(screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        })
        mouth.talking = { talker.active }
        mouth.hearing = { stt.exactReady }
        mouth.hear = { wave -> if (stt.exactReady) stt.decode(wave).get(20, TimeUnit.SECONDS) else null }
        car.start()
        hardkeys()
        talker.attach(mic, stt)
        stt.load(Prefs.wake)
        mouth.load()
        mic.start()
        state(if (Prefs.wake) State.IDLE else State.READY)
        ticks = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()
        watch.postDelayed(pulse, PULSE_MS)
        listenNet()
    }

    // ---------- сон и пробуждение (поток toy-watch) ----------

    /** Спала ли магнитола с прошлой проверки: во сне elapsedRealtime идёт, а uptimeMillis стоит. */
    private fun slept(): Boolean {
        val now = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()
        val gap = now - ticks
        ticks = now
        if (gap > SLEPT_MS) Journal.w("toy", "магнитола спала ${gap / 1000} с")
        return gap > SLEPT_MS
    }

    private val pulse = object : Runnable {
        override fun run() {
            if (self !== this@VoiceService) return
            if (slept()) awake("конец сна", true)
            Keeper.check(this@VoiceService)
            // Событие экрана теряется во сне: источник правды это сама система.
            talker.sleep(!getSystemService(PowerManager::class.java).isInteractive)
            mic.check()
            // Вход раз за разом открывается и молчит нулями: система не отдаёт микрофон службе, поднятой из фона.
            if (mic.deadOpens >= DEAD_OPENS && !talker.active) revive(this@VoiceService, "микрофон отдаёт нули")
            watch.postDelayed(this, PULSE_MS)
        }
    }

    private fun awake(why: String, slept: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!slept && now - wokeAt < AWAKE_GAP_MS) return
        wokeAt = now
        Journal.w("toy", "проверка связей: $why")
        car.revive(slept)
        Keeper.check(this)
        if (slept) main.post { CarUi.self?.woke() }
        if (Prefs.hardkey) keys.poke(slept)
        if (mic.check() && slept && !talker.active) mic.reopen()
        cloud.prewarm()
    }

    private fun listenNet() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                watch.post {
                    val now = SystemClock.elapsedRealtime()
                    if (now - onlineAt < AWAKE_GAP_MS) return@post
                    onlineAt = now
                    Journal.w("toy", "сеть есть")
                    cloud.fresh()
                    cloud.refreshCity()
                    mouth.warm()
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            net = cb
        } catch (e: RuntimeException) {
            Journal.w("toy", "за сетью не слежу: ${e.javaClass.simpleName}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!::talker.isInitialized) return START_NOT_STICKY
        // Система подняла службу сама: из фона Android 11 не даёт ей микрофон, пока не откроется экран.
        if (intent == null) revive(this, "перезапуск системой")
        when (intent?.action) {
            ACTION_TALK -> talk()
            ACTION_SAY -> intent.getStringExtra("text")?.let { talker.announce(it) }
            ACTION_ASK -> intent.getStringExtra("text")?.let { talker.command(it) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (self === this) self = null
        dropOrb()
        if (::talker.isInitialized) {
            try { unregisterReceiver(screen) } catch (_: IllegalArgumentException) {}
            net?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: RuntimeException) {} }
            watchThread.quitSafely()
            main.removeCallbacksAndMessages(null)
            talker.close()
            mic.close()
            stt.close()
            mouth.close()
            chimes.close()
            cloud.close()
            keys.close()
            car.close()
        }
        super.onDestroy()
    }

    // ---------- управление ----------

    /** Нажатие кнопки голоса из любого канала. Повторы того же нажатия отбрасываются. */
    fun key(e: KeyEvent, from: String) {
        if (!Prefs.hardkey || !filter.accept(e.action, e.downTime, e.repeatCount, SystemClock.elapsedRealtime())) return
        Journal.w("key", "кнопка голоса: $from")
        talker.press("508")
    }

    /** Кнопка на экране, в уведомлении или плавающая. */
    fun talk() = talker.press("btn")

    /** Настройки изменились. */
    fun refresh(micChanged: Boolean = false) = main.post {
        hardkeys()
        if (micChanged) mic.reopen()
        talker.refresh()
        showOrb(state)
    }.let { }

    private fun hardkeys() {
        if (Prefs.hardkey == keysOn) return
        keysOn = Prefs.hardkey
        if (keysOn) keys.start() else keys.stop()
    }

    override fun turnOff(why: String) {
        Prefs.enabled = false
        Journal.w("toy", "выключен: $why")
        main.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // ---------- состояние ----------

    override fun state(s: State) {
        state = s
        main.post {
            if (self !== this || state != s) return@post
            getSystemService(NotificationManager::class.java).notify(NOTE, note(s))
            showOrb(s)
        }
    }

    override fun line(who: String, text: String) {
        synchronized(lines) {
            lines.addLast("$who: $text")
            while (lines.size > 30) lines.removeFirst()
        }
        Journal.w(who, text)
    }

    // ---------- для перевода экрана ----------

    /** Включён задний ход. Опрашивает службу машины, поэтому зовётся не из главного потока. */
    fun reversing() = car.reversing()

    /** Той молчит, и облако свободно: можно спросить перевод надписей, не задерживая ответ водителю. */
    fun quiet() = !talker.active && !cloud.busy

    fun translate(texts: List<String>): CloudClient.Words = cloud.screen(texts)

    /** Строка состояния для StatusReceiver. Опрашивает службы машины, поэтому зовётся не из главного потока. */
    fun status(): Map<String, String> {
        val t = car.telemetry()
        val ready = car.ready()
        fun flag(ok: Boolean) = if (ok) "1" else "0"
        return mapOf(
            "rate" to mic.rate.toString(),
            "rms" to String.format(Locale.US, "%.4f", mic.rms),
            "hardkey" to flag(Prefs.hardkey && keys.connected),
            "scene509" to keys.scene509,
            "adapter" to flag(ready),
            "power" to flag(car.power.connected),
            "media" to flag(car.media.connected),
            "speed" to (t.speed?.toString() ?: "na"),
            "range" to (t.rangeKm?.toString() ?: "na"),
            "soc" to (t.soc?.toString() ?: "na"),
            "tts" to Prefs.ttsMode + "/" + if (mouth.localReady) "local_ok" else "local_no",
            "cache" to mouth.cache.count().toString(),
            "city" to cloud.city(),
            "stt" to flag(stt.exactReady),
            "wake" to flag(stt.wakeReady),
            "src" to mic.source.toString(),
            "fx" to flag(Prefs.hwFx),
            "gear" to t.gear.ifEmpty { "na" },
            "spd_ok" to (t.speedValid?.let { flag(it) } ?: "na"),
            "turns" to talker.recorder.count().toString(),
        )
    }

    /** Чёрный ящик для `deploy_toy.py --history`. */
    fun history(): String = talker.recorder.dump()

    // ---------- уведомление и плавающая кнопка ----------

    private fun note(s: State): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(NotificationChannel(CH, "Той", NotificationManager.IMPORTANCE_LOW))
        val talk = PendingIntent.getService(this, 1, Intent(this, VoiceService::class.java).setAction(ACTION_TALK), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_toy)
            .setContentTitle("Той")
            .setContentText(s.title)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Говорить", talk).build())
            .build()
    }

    private fun showOrb(s: State) {
        if (!Prefs.floating || !Settings.canDrawOverlays(this)) return dropOrb()
        val density = resources.displayMetrics.density
        val v = orb ?: View(this).also { view ->
            val size = (56 * density).toInt()
            val lp = WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP or Gravity.END; x = size / 3; y = size * 2 }
            view.setOnClickListener { talk() }
            view.setOnLongClickListener { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
            view.contentDescription = "Той: нажмите, чтобы говорить"
            try {
                getSystemService(WindowManager::class.java).addView(view, lp)
                orb = view
            } catch (e: RuntimeException) {
                Diag.err("экран", "кнопка не показана: ${e.javaClass.simpleName}")
            }
        }
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(s.color)
            setStroke((2 * density).toInt(), 0x334CC3C9)
        }
        v.visibility = if (s == State.SLEEP) View.GONE else View.VISIBLE
    }

    private fun dropOrb() {
        orb?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: RuntimeException) {} }
        orb = null
    }

    companion object {
        private const val NOTE = 1
        const val CH = "toy"
        const val ACTION_TALK = "ru.bz3x.assistant.TALK"
        const val ACTION_SAY = "ru.bz3x.assistant.SAY"
        const val ACTION_ASK = "ru.bz3x.assistant.ASK"
        @Volatile var self: VoiceService? = null
        @Volatile var state = State.LOADING
        val lines = ArrayDeque<String>()

        private const val PULSE_MS = 30_000L
        private const val SLEPT_MS = 3_000L
        private const val AWAKE_GAP_MS = 10_000L
        private const val DEAD_OPENS = 4
        private const val REVIVE_GAP_MS = 600_000L
        @Volatile private var revivedAt = -REVIVE_GAP_MS

        fun start(ctx: Context) {
            if (!Prefs.enabled) return
            ctx.startForegroundService(Intent(ctx, VoiceService::class.java))
        }

        /**
         * Поднять службу через видимый на секунду экран: только так Android 11 отдаёт микрофон службе, запущенной
         * не водителем. Не чаще раза в 10 минут, чтобы экран не мелькал.
         */
        fun revive(ctx: Context, why: String) {
            val now = SystemClock.elapsedRealtime()
            if (!Prefs.enabled || now - revivedAt < REVIVE_GAP_MS) return
            revivedAt = now
            Journal.w("toy", "открываю экран на секунду: $why")
            try {
                ctx.startActivity(Intent(ctx, MainActivity::class.java).putExtra("quiet", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
            } catch (e: RuntimeException) {
                Journal.w("toy", "экран не открылся: ${e.javaClass.simpleName}")
            }
        }

        /** Строка готовности для экрана Той. Машину не опрашивает. */
        fun info(): String {
            val s = self ?: return "служба не запущена"
            return "слух: " + (if (s.stt.exactReady) "готов" else "загрузка") + "; голос: " + (if (s.mouth.localReady) "готов" else "загрузка") +
                ", записей ${s.mouth.cache.count()} из ${Phrases.CATALOG.size}; машина: " + (if (s.car.adapter.connected) "на связи" else "нет связи") +
                "; кнопка на руле: " + when (s.keys.scene509) { "ok" -> "моя"; "busy" -> "занята штатным помощником"; "free" -> "свободна"; else -> "нет службы" }
        }
    }
}
