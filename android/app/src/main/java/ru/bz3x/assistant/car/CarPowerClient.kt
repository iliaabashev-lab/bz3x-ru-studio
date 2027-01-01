package ru.bz3x.assistant.car

import android.content.ComponentName
import android.content.Context

/** Главный экран: яркость, погасить и вернуть. Перезагрузки и DISPLAY_OFF здесь нет намеренно. */
class CarPowerClient(ctx: Context) : ServiceLink(
    ctx, "CarPower", ComponentName("com.gxa.car.power", "com.gxa.car.power.CarPowerService"),
    "com.gxa.intent.action.gxa.carpower",
) {
    fun brightness(): Int? =
        BinderRpc.call(root, Aidl.Power.getBrightness, { writeInt(MAIN) }) { readInt() }.value?.takeIf { it in 0..MAX }

    /** null: принято; иначе причина. */
    fun setBrightness(level: Int): String? {
        val r = BinderRpc.call(root, Aidl.Power.setBrightness, {
            writeInt(MAIN)
            writeInt(level.coerceIn(MIN, MAX))
        }) { readInt() != 0 }
        return r.error ?: if (r.value == true) null else "служба отказала"
    }

    fun screen(on: Boolean): String? {
        val r = BinderRpc.call(root, Aidl.Power.setCarPowerModeWithDisplayID, {
            writeInt(MAIN)
            writeInt(if (on) NORMAL else SCREEN_OFF)
        }) { }
        if (!on) return r.error
        val w = BinderRpc.call(root, Aidl.Power.setScreenOn) { readInt() != 0 }
        return r.error ?: w.error
    }

    companion object {
        const val MIN = 10
        const val MAX = 255
        private const val MAIN = 1
        private const val NORMAL = 16
        private const val SCREEN_OFF = 18
    }
}
