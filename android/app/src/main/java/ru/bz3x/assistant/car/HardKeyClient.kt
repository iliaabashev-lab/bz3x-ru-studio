package ru.bz3x.assistant.car

import android.content.ComponentName
import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.view.KeyEvent
import ru.bz3x.assistant.Journal

/**
 * Кнопка голоса на руле (KEYCODE_VR = 508) через InputCoreService. Сцена 509 слушается всегда, 545 только
 * пока открыт диалог. На одну сцену служба держит одного подписчика и чужую подписку молча отбрасывает,
 * поэтому занятость проверяется до и после подписки.
 */
class HardKeyClient(ctx: Context, private val onKey: (KeyEvent, longPress: Boolean) -> Unit) : ServiceLink(
    ctx, "HardKey", ComponentName("com.gxa.car.hardkey", "com.gxa.car.hardkey.InputCoreService"), null,
) {
    /** free: свободна, подписки ещё нет; busy: занял чужой; ok: слушает Той; na: службы нет. */
    @Volatile var scene509 = "na"
        private set
    private var dialog = false
    private val ui = Handler(Looper.getMainLooper())

    // Сильная ссылка: без неё объект соберёт сборщик мусора и служба снимет подписку.
    private val callback = object : Binder() {
        init { attachInterface(null, Aidl.KeyCallback.DESCRIPTOR) }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != Aidl.KeyCallback.onKeyEvent.code && code != Aidl.KeyCallback.onKeyLongPress.code)
                return super.onTransact(code, data, reply, flags)
            data.enforceInterface(Aidl.KeyCallback.DESCRIPTOR)
            val event = if (data.readInt() != 0) KeyEvent.CREATOR.createFromParcel(data) else null
            val scene = data.readInt()
            data.readInt() // targetDisplay
            if (event != null) {
                val long = code == Aidl.KeyCallback.onKeyLongPress.code
                Journal.w("key", "keyCode=${event.keyCode} action=${event.action} repeat=${event.repeatCount} scene=$scene long=$long")
                if (event.keyCode == KEYCODE_VR) ui.post { onKey(event, long) }
            }
            return true
        }
    }

    private val recheck = Runnable { subscribe() }

    override fun onReady(binder: IBinder) = subscribe()

    override fun onLost() {
        line.removeCallbacks(recheck)
        scene509 = "na"
    }

    private fun subscribe() {
        line.removeCallbacks(recheck)
        if (!connected || scene509 == "ok") return
        when (taken()) {
            null -> scene509 = "na"
            true -> scene509 = "busy"
            false -> {
                scene509 = "free"
                add(SCENE_BG)
                scene509 = if (taken() == true) "ok" else "free"
                if (scene509 == "ok" && dialog) add(SCENE_ON)
            }
        }
        Journal.w("key", "сцена 509: $scene509")
        // Штатного помощника могли отключить позже: проверка раз в 30 с, пока кнопка не наша.
        if (scene509 != "ok") line.postDelayed(recheck, RECHECK_MS)
    }

    /**
     * После сна служба клавиш могла забыть подписку, оставшись живой: связь цела, а кнопка молчит. Своя подписка
     * снимается и ставится заново; если сцена и без нас занята, её взял штатный помощник.
     */
    override fun onPoke(slept: Boolean) {
        if (dialog) return // идёт разговор: кнопка только что работала
        if (slept && scene509 == "ok") {
            remove(SCENE_BG)
            scene509 = "free"
        }
        subscribe()
    }

    private fun taken(): Boolean? {
        val r = BinderRpc.call(root, Aidl.HardKey.isRegisteredScene, {
            writeStringList(listOf(SCENE_BG.toString()))
            writeInt(0)
        }) { readInt() != 0 }
        if (!r.ok) lastError = "HardKey: ${r.error}"
        return r.value
    }

    private fun scene(rpc: Rpc, scene: Int) {
        val r = BinderRpc.call(root, rpc, { writeStrongBinder(callback); writeInt(scene) }) { }
        if (!r.ok) {
            lastError = "HardKey: ${r.error}"
            Journal.w("key", lastError)
        }
    }

    private fun add(s: Int) {
        scene(Aidl.HardKey.addKeyEventCallBack, s)
        scene(Aidl.HardKey.addLongPressCallBack, s)
    }

    private fun remove(s: Int) {
        scene(Aidl.HardKey.removeKeyEventCallBack, s)
        scene(Aidl.HardKey.removeLongPressCallBack, s)
    }

    /** Диалог открыт: сцена 545 с высоким приоритетом, чтобы отмена кнопкой доходила до Тоя. */
    fun dialog(on: Boolean) {
        line.post {
            if (dialog != on) {
                dialog = on
                if (connected && scene509 == "ok") if (on) add(SCENE_ON) else remove(SCENE_ON)
            }
        }
    }

    override fun stop() {
        line.post {
            if (connected && scene509 == "ok") {
                if (dialog) remove(SCENE_ON)
                remove(SCENE_BG)
            }
        }
        super.stop()
    }

    companion object {
        const val KEYCODE_VR = 508
        const val SCENE_BG = 509
        const val SCENE_ON = 545
        private const val RECHECK_MS = 30_000L
    }
}
