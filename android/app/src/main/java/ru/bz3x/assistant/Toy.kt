package ru.bz3x.assistant

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class Toy : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Journal.init(this)
    }
}

/** Журнал в папке приложения на общем хранилище: студия забирает его кнопкой 2 вместе со снимками экранов. */
object Journal {
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun init(ctx: Context) {
        file = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "toy.log")
    }

    @Synchronized
    fun w(tag: String, msg: String) {
        Log.i("Toy", "$tag: $msg")
        val f = file ?: return
        try {
            if (f.length() > 512_000) f.renameTo(File(f.parentFile, "toy.old.log"))
            f.appendText("${fmt.format(Date())} $tag: $msg\n")
        } catch (_: Exception) {
        }
    }
}

/** Настройки и профиль водителя. Хранятся только в машине (ТЗ: контакты и профиль локально). */
object Prefs {
    const val DEFAULT_BASE = "https://toy.iliaabashev.workers.dev"
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("toy", Context.MODE_PRIVATE)
        if (sp.getString("device", "").isNullOrEmpty()) sp.edit().putString("device", UUID.randomUUID().toString()).apply()
    }

    private fun s(k: String, d: String = "") = sp.getString(k, d) ?: d
    private fun put(k: String, v: String) = sp.edit().putString(k, v).apply()

    // Ключ пишется на диск сразу (commit): студия вскоре перезагружает магнитолу.
    var token: String get() = s("token"); set(v) { sp.edit().putString("token", v.trim()).commit() }
    var base: String get() = s("base", DEFAULT_BASE); set(v) = put("base", v.trim().trimEnd('/'))
    val device: String get() = s("device")
    var home: String get() = s("home"); set(v) = put("home", v.trim())
    var work: String get() = s("work"); set(v) = put("work", v.trim())
    var navigator: String get() = s("navigator", "yandex"); set(v) = put("navigator", v)
    var wake: Boolean get() = sp.getBoolean("wake", true); set(v) = sp.edit().putBoolean("wake", v).apply()
    var speed: Float get() = sp.getFloat("speed", 1.0f); set(v) = sp.edit().putFloat("speed", v).apply()
    var mic: Int get() = sp.getInt("mic", 6); set(v) = sp.edit().putInt("mic", v).apply()
    var learnUntil: Long get() = sp.getLong("learn", 0); set(v) = sp.edit().putLong("learn", v).apply()
    var temp: Int get() = sp.getInt("temp", 0); set(v) = sp.edit().putInt("temp", v).apply()

    fun facts(): List<String> = try {
        val a = JSONArray(s("facts", "[]")); (0 until a.length()).map { a.getString(it) }
    } catch (_: Exception) {
        emptyList()
    }

    fun addFact(f: String) {
        val list = (facts() + f.trim()).takeLast(30)
        put("facts", JSONArray(list).toString())
    }

    fun forgetFacts() = put("facts", "[]")
}
