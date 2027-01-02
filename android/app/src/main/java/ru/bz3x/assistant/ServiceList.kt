package ru.bz3x.assistant

/** Список включённых служб спецвозможностей. Чистый Kotlin без Android: проверяется обычным тестом (ServiceListTest). */
object ServiceList {
    private fun full(s: String): String {
        val at = s.indexOf('/')
        return if (at > 0 && s.startsWith(".", at + 1)) s.substring(0, at + 1) + s.substring(0, at) + s.substring(at + 1) else s
    }

    private fun items(list: String?) = list.orEmpty().split(':').filter { it.isNotBlank() && it != "null" }

    fun has(list: String?, service: String) = items(list).any { full(it) == full(service) }

    /** Список с нашей службой в конце. Чужие записи остаются как были: в том же порядке и в том же виде. */
    fun with(list: String?, service: String) = if (has(list, service)) items(list).joinToString(":") else (items(list) + service).joinToString(":")

    fun without(list: String?, service: String) = items(list).filter { full(it) != full(service) }.joinToString(":")
}
