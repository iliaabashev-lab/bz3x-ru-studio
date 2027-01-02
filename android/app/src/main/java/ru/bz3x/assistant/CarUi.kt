package ru.bz3x.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.res.Configuration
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

    override fun onServiceConnected() {
        self = this
        screenChanged()
        Journal.w("carui", "служба подключена, перевод: ${Prefs.screenRu}")
    }

    override fun onDestroy() {
        if (self === this) self = null
        screen?.close()
        screen = null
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
        if (!on) {
            screen?.close()
            screen = null
        } else {
            val s = screen ?: ScreenRu(this).also { screen = it }
            s.refresh()
        }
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
        screen?.refresh()
    }

    /** День сменился ночью или наоборот: у надписей другие цвета. */
    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        screen?.refresh()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        screen?.onEvent(e)
    }

    companion object {
        @Volatile
        var self: CarUi? = null

        private const val SCREEN_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED
        private const val SCREEN_FLAGS = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
    }
}
