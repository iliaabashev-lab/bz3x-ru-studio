package ru.bz3x.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import ru.bz3x.assistant.car.HardKeyClient

/**
 * Служба спецвозможностей. Делает две вещи: ловит кнопку голоса, если штатная служба клавиш её не отдала, и
 * переводит китайские надписи, если перевод включён. При выключенном переводе события экрана не запрашиваются,
 * окна не читаются, поверх экрана ничего не рисуется.
 */
class CarUi : AccessibilityService() {
    private var screen: ScreenRu? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        self = this
        screenChanged()
        Journal.w("carui", "служба подключена, перевод: ${Prefs.screenRu}")
    }

    override fun onDestroy() {
        if (self === this) self = null
        main.removeCallbacksAndMessages(null)
        drop()
        super.onDestroy()
    }

    /** Перевод включили или выключили: меняется и набор событий, которые присылает система. */
    fun screenChanged() {
        val on = Prefs.screenRu
        serviceInfo = serviceInfo?.apply {
            eventTypes = if (on) SCREEN_EVENTS else 0
            flags = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS or if (on) SCREEN_FLAGS else 0
            // С задержкой система сливает события одного вида и теряет, какое окно изменилось; частоту держит ScreenRu.
            notificationTimeout = 0
        }
        if (on) guarded { (screen ?: ScreenRu(this) { t -> main.post { broken(t) } }.also { screen = it }).refresh() } else drop()
    }

    private fun drop() {
        val s = screen
        screen = null
        try { s?.close() } catch (t: Throwable) { Journal.w("carui", "перевод не закрылся: $t") }
    }

    /** Перевод экрана живёт в одном процессе с голосом. Любая его ошибка остаётся здесь и голос не останавливает. */
    private inline fun guarded(action: () -> Unit) {
        try { action() } catch (t: Throwable) { broken(t) }
    }

    private fun broken(t: Throwable) {
        Journal.w("carui", "перевод экрана остановлен, через минуту начнёт заново: $t")
        drop()
        main.removeCallbacksAndMessages(null)
        main.postDelayed({ if (self === this && Prefs.screenRu) screenChanged() }, RETRY_MS)
    }

    override fun onKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode != HardKeyClient.KEYCODE_VR || !Prefs.hardkey || !Prefs.enabled) return false
        val service = VoiceService.self ?: return false
        service.key(e, "спецвозможности")
        return true
    }

    override fun onInterrupt() {}

    /** Магнитола проснулась: экран перечитывается целиком, перевод не ждёт первого события. */
    fun woke() {
        guarded { screen?.refresh() }
    }

    /** День сменился ночью или наоборот: у надписей другие цвета. */
    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        guarded { screen?.refresh() }
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        guarded { screen?.onEvent(e) }
    }

    companion object {
        @Volatile
        var self: CarUi? = null

        private const val RETRY_MS = 60_000L
        private const val SCREEN_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED
        private const val SCREEN_FLAGS = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
    }
}
