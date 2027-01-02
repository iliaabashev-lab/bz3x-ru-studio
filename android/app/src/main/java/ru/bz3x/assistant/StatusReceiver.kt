package ru.bz3x.assistant

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import ru.bz3x.assistant.voice.Diag

/** SHA-256 ключа облака в шестнадцатеричном виде: по нему студия узнаёт ключ, не видя его самого. */
fun tokenSha256(token: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

/**
 * Состояние Той: `am broadcast --user N -f 32 -n ru.bz3x.assistant/.StatusReceiver` печатает в ответе одну строку
 * `sha=…;v=2;mic=1;rate=48000;rms=…;hardkey=1;scene509=ok;adapter=1;power=1;media=1;speed=0;range=412;soc=78;
 * tts=auto/local_ok;cache=58;city=…;last_err=…;screen_tr=0;btn=0;ww=1;on=1` и поля прежней версии, которые читает
 * студия: overlay, carui, ru, labels, missed. words: сколько надписей перевело облако, guard: может ли Той сам вернуть
 * службу CarUi в список включённых. mic: выбранный источник, 0 без права на микрофон. fx: разрешена ли
 * встроенная обработка микрофона, gear: передача, spd_ok: подтвердил ли сервис скорость приборки, turns: записей в
 * чёрном ящике. С `--ez history true` ответ это сам ящик: JSON последних 20 обращений, см. FlightRecorder.
 * На Android 11 shell не читает папку приложения у водителя, поэтому ответ даёт само приложение. Отправителю нужно
 * право DUMP: оно есть у adb shell и не даётся обычным приложениям. Ключ не отдаётся, только его SHA-256.
 */
class StatusReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!Toy.ready(ctx)) {
            resultCode = Activity.RESULT_CANCELED
            resultData = "error=водитель не разблокирован"
            return
        }
        val pending = goAsync()
        Thread({
            try {
                pending.resultData = if (intent.getBooleanExtra("history", false)) VoiceService.self?.history() ?: "[]" else line(ctx)
                pending.resultCode = Activity.RESULT_OK
            } catch (e: RuntimeException) {
                pending.resultCode = Activity.RESULT_CANCELED
                pending.resultData = "error=" + e.javaClass.simpleName
            } finally {
                pending.finish()
            }
        }, "toy-status").start()
    }

    private fun line(ctx: Context): String {
        fun flag(ok: Boolean) = if (ok) "1" else "0"
        val acs = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val car = ComponentName(ctx, CarUi::class.java)
        val token = Prefs.token
        val live = VoiceService.self?.status() ?: emptyMap()
        val allowed = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val out = LinkedHashMap<String, String>()
        out["sha"] = if (token.isBlank()) "" else tokenSha256(token)
        out["v"] = "2"
        out["mic"] = if (allowed) Prefs.mic.toString() else "0"
        for ((key, none) in LIVE) out[key] = live[key] ?: none
        out["last_err"] = Diag.lastErr
        out["screen_tr"] = flag(Prefs.screenRu)
        out["btn"] = flag(Prefs.floating)
        out["ww"] = flag(Prefs.wake)
        out["on"] = flag(Prefs.enabled)
        out["run"] = flag(VoiceService.self != null)
        out["overlay"] = flag(Settings.canDrawOverlays(ctx))
        out["carui"] = flag(acs.split(':').any { ComponentName.unflattenFromString(it) == car })
        out["ru"] = flag(Prefs.screenRu)
        out["labels"] = ScreenRu.shown.toString()
        out["missed"] = ScreenRu.misses.toString()
        out["words"] = ScreenRu.words.toString()
        out["guard"] = flag(Keeper.allowed(ctx))
        // Разделители и кавычки внутри значений сломали бы разбор строки.
        return out.entries.joinToString(";") { (k, v) -> k + "=" + v.replace(Regex("[;=\"\\r\\n]"), " ") }
    }

    private companion object {
        // Поля службы голоса и что писать, пока она не запущена.
        val LIVE = listOf(
            "rate" to "0", "rms" to "0", "hardkey" to "0", "scene509" to "na", "adapter" to "0", "power" to "0", "media" to "0",
            "speed" to "na", "range" to "na", "soc" to "na", "tts" to "off", "cache" to "0", "city" to "", "stt" to "0", "wake" to "0", "src" to "0",
            "fx" to "0", "gear" to "na", "spd_ok" to "na", "turns" to "0",
        )
    }
}
