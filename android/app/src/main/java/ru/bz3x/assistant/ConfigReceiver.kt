package ru.bz3x.assistant

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.io.File

/**
 * Настройки от студии: `am broadcast --user N -f 32 -n ru.bz3x.assistant/.ConfigReceiver --es token <ключ>`
 * и по желанию `--es home`, `--es work`, `--es navigator yandex|2gis`, `--ez screen_translate`, `--ez floating_button`,
 * `--ez hardkey`, `--ez wakeword`, `--ei mic_mode 1|7`, `--es tts_mode auto|cloud|local`, `--es default_city`,
 * `--es worker_url https://…`, `--ez hw_fx` (встроенная обработка микрофона). Сначала проверяются все значения, потом
 * пишутся: наполовину принятых настроек не бывает. Отправителю нужно право DUMP: оно есть у adb shell и не даётся обычным приложениям. Ответ: result=-1 и JSON {"sha": SHA-256 принятого ключа,
 * "version": versionCode}; при ошибке result=0 и {"error": текст}. Сам ключ в ответ и в журнал не попадает.
 */
class ConfigReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val answer = JSONObject()
        if (!Toy.ready(ctx)) {
            fail(answer.put("error", "водитель не разблокирован: хранилище приложения закрыто"))
            return
        }
        val token = intent.getStringExtra("token")?.trim()
        if (token != null && token.isEmpty()) {
            fail(answer.put("error", "пустой ключ облака"))
            return
        }
        val navigator = intent.getStringExtra("navigator")
        if (navigator != null && navigator !in NAVIGATORS) {
            fail(answer.put("error", "навигатор $navigator не поддерживается: ${NAVIGATORS.joinToString()}"))
            return
        }
        val mic = if (intent.hasExtra("mic_mode")) intent.getIntExtra("mic_mode", 0) else null
        val mode = intent.getStringExtra("tts_mode")
        val city = intent.getStringExtra("default_city")?.trim()
        val worker = intent.getStringExtra("worker_url")?.trim()
        val wrong = when {
            mic != null && mic !in MICS -> "mic_mode $mic не поддерживается: ${MICS.joinToString()}"
            mode != null && mode !in TTS_MODES -> "tts_mode $mode не поддерживается: ${TTS_MODES.joinToString()}"
            city != null && (city.isEmpty() || city.length > 60) -> "default_city: пустое или слишком длинное название"
            worker != null && !WORKER.matches(worker) -> "worker_url: нужен адрес вида https://имя.домен"
            else -> null
        }
        if (wrong != null) {
            fail(answer.put("error", wrong))
            return
        }
        intent.getStringExtra("home")?.let { Prefs.home = it }
        intent.getStringExtra("work")?.let { Prefs.work = it }
        navigator?.let { Prefs.navigator = it }
        if (token != null) {
            Prefs.token = token
            Journal.w("setup", "ключ облака получен от студии")
            writeTokenMarker(ctx, token)?.let { answer.put("marker_error", it) }
        }
        intent.flag("screen_translate")?.let { Prefs.screenRu = it }
        intent.flag("floating_button")?.let { Prefs.floating = it }
        intent.flag("hardkey")?.let { Prefs.hardkey = it }
        intent.flag("wakeword")?.let { Prefs.wake = it }
        mic?.let { Prefs.mic = it }
        val fx = intent.flag("hw_fx")
        fx?.let { Prefs.hwFx = it }
        mode?.let { Prefs.ttsMode = it }
        city?.let { Prefs.city = it }
        worker?.let { Prefs.base = it }
        if (intent.hasExtra("screen_translate")) CarUi.self?.screenChanged()
        VoiceService.self?.refresh(mic != null || fx != null)
        val current = Prefs.token
        answer.put("sha", if (current.isBlank()) "" else tokenSha256(current))
        answer.put("version", versionCode(ctx))
        resultCode = Activity.RESULT_OK
        resultData = answer.toString()
    }

    private fun fail(answer: JSONObject) {
        Journal.w("setup", "настройки от студии не приняты: ${answer.optString("error")}")
        resultCode = Activity.RESULT_CANCELED
        resultData = answer.toString()
    }

    companion object {
        val NAVIGATORS = listOf("yandex", "2gis")
        val MICS = listOf(1, 7)
        val TTS_MODES = listOf("auto", "cloud", "local")
        private val WORKER = Regex("https://[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(/[A-Za-z0-9._/-]*)?")

        /** --ez приходит логическим, но `--es ключ true` тоже понимается. null: ключа нет или значение чужое. */
        private fun Intent.flag(key: String): Boolean? {
            if (!hasExtra(key)) return null
            return when (getStringExtra(key)?.lowercase()) {
                null -> getBooleanExtra(key, false)
                "true", "1", "on" -> true
                "false", "0", "off" -> false
                else -> null
            }
        }

        private fun versionCode(ctx: Context): Long =
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
    }
}

/**
 * SHA-256 ключа в папке приложения: студия по нему видит, что ключ принят, и не шлёт его повторно.
 * Возвращает текст ошибки, если отметку записать не удалось (ключ при этом принят).
 */
fun writeTokenMarker(ctx: Context, token: String): String? {
    val dir = ctx.getExternalFilesDir(null) ?: return "общее хранилище не подключено"
    return try {
        File(dir, "token.sha256").writeText(tokenSha256(token) + "\n")
        null
    } catch (x: Exception) {
        Journal.w("setup", "отметка ключа не записана: ${x.javaClass.simpleName}")
        x.javaClass.simpleName
    }
}
