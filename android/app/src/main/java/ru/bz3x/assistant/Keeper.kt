package ru.bz3x.assistant

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings

/**
 * Держит службу CarUi включённой. Система убирает её из списка, если приложение остановили принудительно, а после сна
 * или обновления служба бывает в списке, но не подключена. Право WRITE_SECURE_SETTINGS выдаёт deploy_toy.py (pm grant),
 * без него проверка молча ничего не делает. Чужие службы в списке не меняются. Перевод выключен: список не трогается вовсе.
 */
object Keeper {
    private const val TWICE_MS = 20_000L
    private const val TOGGLE_MS = 600_000L
    private var lostAt = 0L
    private var toggledAt = -TOGGLE_MS

    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Зовётся после включения машины, после сна и раз в полминуты. */
    @Synchronized
    fun check(ctx: Context) {
        if (!Prefs.screenRu || !allowed(ctx)) return
        val own = ComponentName(ctx, CarUi::class.java).flattenToString()
        val now = SystemClock.elapsedRealtime()
        try {
            val list = Settings.Secure.getString(ctx.contentResolver, KEY)
            if (!ServiceList.has(list, own)) {
                write(ctx, ServiceList.with(list, own))
                Journal.w("carui", "службу убрали из списка, вернул")
                lostAt = 0
            } else if (CarUi.self != null) {
                lostAt = 0
            } else if (lostAt == 0L) {
                lostAt = now
            } else if (now - lostAt >= TWICE_MS && now - toggledAt >= TOGGLE_MS) {
                // В списке есть, а не подключена: система подключает службу заново, только когда список изменился.
                toggledAt = now
                write(ctx, ServiceList.without(list, own))
                write(ctx, ServiceList.with(Settings.Secure.getString(ctx.contentResolver, KEY), own))
                Journal.w("carui", "служба в списке, но не работала: включил заново")
            }
        } catch (e: RuntimeException) {
            Journal.w("carui", "список служб не записан: ${e.javaClass.simpleName}")
        }
    }

    private fun write(ctx: Context, list: String) {
        Settings.Secure.putString(ctx.contentResolver, KEY, list)
        if (list.isNotEmpty()) Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }

    private const val KEY = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
}
