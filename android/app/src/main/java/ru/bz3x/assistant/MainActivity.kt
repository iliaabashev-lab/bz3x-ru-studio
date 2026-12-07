package ru.bz3x.assistant

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Экран Той на магнитоле: готовность по пунктам, настройки, обучение кнопкам экранов. Студия передаёт сюда ключ
 * облака и адреса через extras (token, base, home, work, navigator) и флаг quiet, чтобы экран сразу закрылся.
 */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var checks: TextView
    private lateinit var log: TextView
    private lateinit var learn: Button
    private var cloud = "не проверено"

    private val bgColor = 0xFF0E1418.toInt()
    private val panel = 0xFF151D22.toInt()
    private val text = 0xFFE3EBEF.toInt()
    private val mute = 0xFF8B9AA3.toInt()
    private val acc = 0xFF4CC3C9.toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val quiet = take(intent)
        VoiceService.start(this)
        if (quiet) {
            // Запуск при загрузке или от студии: служба стартует, пока экран на переднем плане, и экран закрывается.
            ui.postDelayed({ finish() }, 1500)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE, Manifest.permission.ACCESS_FINE_LOCATION), 1)
        }
        build()
        tick()
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        if (take(i)) finish()
    }

    /** Настройки от студии. Ключ в журнал не пишется. */
    private fun take(i: Intent?): Boolean {
        val e = i?.extras ?: return false
        e.getString("token")?.let { Prefs.token = it; marker(it); Journal.w("setup", "ключ облака получен") }
        e.getString("base")?.let { Prefs.base = it }
        e.getString("home")?.let { Prefs.home = it }
        e.getString("work")?.let { Prefs.work = it }
        e.getString("navigator")?.let { Prefs.navigator = it }
        return e.getBoolean("quiet", false)
    }

    /** SHA-256 ключа в папке приложения: студия по нему видит, что ключ принят, и не шлёт его повторно. */
    private fun marker(token: String) {
        val dir = getExternalFilesDir(null) ?: return
        try {
            val hex = java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }
            java.io.File(dir, "token.sha256").writeText(hex + "\n")
        } catch (x: Exception) {
            Journal.w("setup", "отметка ключа не записана: ${x.javaClass.simpleName}")
        }
    }

    private fun build() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(28), dp(32), dp(32))
            setBackgroundColor(bgColor)
        }
        root.addView(TextView(this).apply {
            this.text = "Той"
            textSize = 34f
            letterSpacing = -0.03f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(this@MainActivity.text)
        })
        status = label(18f, acc).also { root.addView(it) }
        root.addView(label(15f, mute).apply { this.text = "Скажите «Той» и команду, как водителю. Кнопка в правом верхнем углу экрана тоже включает слух." })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(16), 0, dp(8)) }
        row.addView(button("Говорить") { VoiceService.self?.talk() })
        row.addView(button("Проверить голос") { say("Привет. Я Той. Слышу вас и говорю этим голосом.") })
        row.addView(button("Проверить облако") { bg.execute { cloud = Brain(this).health(); ui.post { tick(false) } } })
        root.addView(row)

        root.addView(section("Готовность"))
        checks = label(16f, text).also { root.addView(it) }
        val fix = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        fix.addView(button("Спецвозможности") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        fix.addView(button("Поверх окон") { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) })
        fix.addView(button("Уведомления") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
        root.addView(fix)

        root.addView(section("Настройки"))
        root.addView(Switch(this).apply {
            this.text = "Откликаться на «Той»"
            textSize = 17f
            setTextColor(this@MainActivity.text)
            isChecked = Prefs.wake
            minHeight = dp(56)
            setOnCheckedChangeListener { _, v -> Prefs.wake = v; VoiceService.self?.refresh() }
        })
        root.addView(field("Адрес дома", Prefs.home) { Prefs.home = it })
        root.addView(field("Адрес работы", Prefs.work) { Prefs.work = it })
        val navBtn = button("") {}
        fun navText() { navBtn.text = "Навигатор: " + if (Prefs.navigator == "2gis") "2ГИС" else "Яндекс Навигатор" }
        navText()
        navBtn.setOnClickListener { Prefs.navigator = if (Prefs.navigator == "2gis") "yandex" else "2gis"; navText() }
        root.addView(navBtn)
        val micBtn = button("") {}
        val mics = listOf(6 to "распознавание речи", 1 to "обычный микрофон", 7 to "связь (эхоподавление)")
        fun micText() { micBtn.text = "Микрофон: " + (mics.firstOrNull { it.first == Prefs.mic }?.second ?: Prefs.mic.toString()) }
        micText()
        micBtn.setOnClickListener {
            val i = mics.indexOfFirst { it.first == Prefs.mic }
            Prefs.mic = mics[(i + 1) % mics.size].first
            micText()
            restart()
        }
        root.addView(micBtn)
        root.addView(label(15f, mute).apply { this.text = "Скорость голоса" })
        root.addView(SeekBar(this).apply {
            max = 50
            progress = ((Prefs.speed - 0.8f) * 100).toInt().coerceIn(0, 50)
            minimumHeight = dp(48)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) Prefs.speed = 0.8f + p / 100f }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) { say("Так звучит эта скорость.") }
            })
        })

        root.addView(section("Обучение кнопкам машины"))
        root.addView(label(15f, mute).apply {
            this.text = "На стоянке скажите «Той, научись включать обогрев руля», нажмите рукой нужные кнопки и скажите «Той, готово». Той запомнит нажатия и дальше будет делать это голосом. Запись экранов на 15 минут нужна для разбора: программа переноса забирает её кнопкой 2."
        })
        learn = button("") { Prefs.learnUntil = if (learning()) 0 else System.currentTimeMillis() + 15 * 60_000; tick(false) }
        root.addView(learn)

        root.addView(section("Последние фразы"))
        log = label(15f, text).also { root.addView(it) }
        setContentView(ScrollView(this).apply { setBackgroundColor(bgColor); addView(root) })
    }

    private fun learning() = System.currentTimeMillis() < Prefs.learnUntil

    private fun restart() {
        stopService(Intent(this, VoiceService::class.java))
        ui.postDelayed({ VoiceService.start(this) }, 500)
    }

    private fun say(t: String) {
        startService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_SAY).putExtra("text", t))
    }

    private fun tick(loop: Boolean = true) {
        if (!::status.isInitialized) return
        status.text = VoiceService.state.title + if (VoiceService.partial.isNotBlank() && VoiceService.state == VoiceService.State.LISTENING) ": " + VoiceService.partial else ""
        fun mark(ok: Boolean, s: String) = (if (ok) "✓ " else "✗ ") + s
        val acs = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val nls = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        val car = ComponentName(this, CarUi::class.java).flattenToString()
        val nav = ComponentName(this, ru.bz3x.assistant.cluster.NavListener::class.java).flattenToString()
        checks.text = listOf(
            mark(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED, "микрофон"),
            mark(Settings.canDrawOverlays(this), "кнопка поверх экрана"),
            mark(acs.contains(car), "кнопки машины (спецвозможности)"),
            mark(nls.contains(nav), "подсказки навигатора на приборку"),
            mark(checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED, "контакты для звонков"),
            mark(Prefs.token.isNotBlank(), "ключ облака"),
            "• " + cloud,
            "• " + VoiceService.info(),
        ).joinToString("\n")
        learn.text = if (learning()) "Обучение идёт, осталось ${(Prefs.learnUntil - System.currentTimeMillis()) / 60_000 + 1} мин. Остановить" else "Начать обучение на 15 минут"
        log.text = synchronized(VoiceService.lines) { VoiceService.lines.toList().takeLast(12).joinToString("\n") }.ifBlank { "Пока тихо." }
        if (loop) ui.postDelayed({ tick() }, 700)
    }

    // ---------- элементы ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(size: Float, color: Int) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, 1.35f)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun section(t: String) = TextView(this).apply {
        text = t
        textSize = 20f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(this@MainActivity.text)
        setPadding(0, dp(28), 0, dp(8))
    }

    private fun button(t: String, f: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        textSize = 16f
        setTextColor(this@MainActivity.text)
        minHeight = dp(56)
        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(panel); setStroke(dp(1), 0x1ACDE1EB) }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(6), dp(12), dp(6)) }
        setPadding(dp(20), 0, dp(20), 0)
        setOnClickListener { f() }
    }

    private fun field(hint: String, value: String, save: (String) -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        box.addView(label(15f, mute).apply { text = hint })
        val e = EditText(this).apply {
            setText(value)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextColor(this@MainActivity.text)
            setHintTextColor(mute)
            this.hint = "улица, дом, город"
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(52)
            setOnFocusChangeListener { v, has -> if (!has) save((v as EditText).text.toString()) }
        }
        box.addView(e)
        return box
    }

    override fun onPause() {
        currentFocus?.clearFocus()
        super.onPause()
    }
}
