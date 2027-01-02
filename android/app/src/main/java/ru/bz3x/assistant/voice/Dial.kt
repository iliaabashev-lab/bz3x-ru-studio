package ru.bz3x.assistant.voice

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Дозвон до облака. В мобильной сети каждое десятое подключение к Cloudflare виснет совсем, а остальные открываются за
 * десятую долю секунды (замер 2 января 2027: 5 из 48). Ждать зависшее незачем: через [stepMs] рядом стучится следующее,
 * берётся первое ответившее. Открытое соединение остаётся в запасе системы, и вопрос уходит по нему.
 */
class Dial(private val net: Executor, private val stepMs: Long = 400, private val tries: Int = 5, private val knock: () -> Unit) {
    private var race: CompletableFuture<Boolean>? = null

    /** Начать дозвон; уже идущий не повторяется. */
    @Synchronized
    fun start(): CompletableFuture<Boolean> {
        race?.takeIf { !it.isDone }?.let { return it }
        val open = CompletableFuture<Boolean>()
        race = open
        val lost = AtomicInteger()
        val one = Runnable {
            try {
                knock()
                open.complete(true)
            } catch (_: Exception) { // любой сбой сети это проигранная попытка, а не падение службы
                if (lost.incrementAndGet() == tries) open.complete(false)
            }
        }
        try {
            net.execute {
                for (i in 0 until tries) {
                    try { net.execute(one) } catch (_: RejectedExecutionException) { open.complete(false) }
                    if (wait(open, stepMs) != null) break
                }
            }
        } catch (_: RejectedExecutionException) {
            open.complete(false)
        }
        return open
    }

    /** true: соединение открыто. Не дольше [limitMs]. */
    fun ready(limitMs: Long): Boolean = wait(start(), limitMs) ?: false

    private fun wait(f: CompletableFuture<Boolean>, ms: Long): Boolean? = try {
        f.get(ms, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        null
    } catch (_: ExecutionException) {
        false
    }
}
