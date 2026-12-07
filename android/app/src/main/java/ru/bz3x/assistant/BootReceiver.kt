package ru.bz3x.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Автозапуск после включения магнитолы и после обновления приложения. Android 11 даёт микрофон службе, только
 * если её запустил видимый экран, поэтому сначала на секунду открывается экран Той (это разрешено приложению
 * с правом «поверх окон»), он и запускает службу.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Journal.w("boot", intent.action ?: "")
        try {
            ctx.startActivity(Intent(ctx, MainActivity::class.java).putExtra("quiet", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } catch (t: Throwable) {
            Journal.w("boot", "экран не открылся: $t")
            VoiceService.start(ctx)
        }
    }
}
