package ru.bz3x.assistant.car

/** Пауза между попытками подключиться к службе машины: 1, 2, 4 … 60 с. */
object Backoff {
    const val FIRST = 1_000L
    const val MAX = 60_000L
    fun next(pause: Long) = minOf(pause * 2, MAX)
}
