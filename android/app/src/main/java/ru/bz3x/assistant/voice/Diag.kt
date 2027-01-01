package ru.bz3x.assistant.voice

import ru.bz3x.assistant.Journal

/** Последняя ошибка для строки состояния: её читает скрипт установки через StatusReceiver. */
object Diag {
    @Volatile var lastErr = ""
        private set

    /** Куда пишется журнал. В тестах подменяется. */
    var log: (String, String) -> Unit = { tag, text -> Journal.w(tag, text) }

    fun err(where: String, what: String) {
        lastErr = "$where: $what".replace(Regex("[;\"\\s]+"), " ").trim().take(140)
        log("err", lastErr)
    }
}
