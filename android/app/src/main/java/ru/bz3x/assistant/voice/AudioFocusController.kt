package ru.bz3x.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import ru.bz3x.assistant.Journal

/** Приглушает музыку на время разговора с Тоем. Во время звонка фокус не просит. */
class AudioFocusController(ctx: Context) : FocusPort {
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(SPEECH)
        .setOnAudioFocusChangeListener { }
        .build()
    private var held = false

    override fun inCall() = am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION

    /** false: идёт звонок. Отказ системы вне звонка Тоя не останавливает: он ответит поверх музыки. */
    @Synchronized
    override fun take(): Boolean {
        if (inCall()) return false
        if (held) return true
        held = try {
            am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (e: RuntimeException) {
            Diag.err("звук", "фокус: ${e.javaClass.simpleName}")
            false
        }
        if (!held) Journal.w("focus", "система не приглушила музыку")
        return true
    }

    @Synchronized
    override fun drop() {
        if (!held) return
        held = false
        try { am.abandonAudioFocusRequest(request) } catch (e: RuntimeException) { Diag.err("звук", "фокус не отпущен: ${e.javaClass.simpleName}") }
    }

    companion object {
        val SPEECH: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val MEDIA: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }
}
