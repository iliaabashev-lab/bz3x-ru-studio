package ru.bz3x.assistant.car

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.RemoteException
import ru.bz3x.assistant.Journal
import java.util.concurrent.Executor

/**
 * Связь с одной штатной службой машины: подключается сама, следит за её смертью и возвращается
 * с растущей паузой 1, 2, 4 … 60 с. Службы нет в прошивке или она не пускает: паузы остаются, Той работает без неё.
 * У каждой связи свой поток: зависшая служба машины не вешает ни экран Тоя, ни соседние связи.
 */
abstract class ServiceLink(
    private val ctx: Context,
    val title: String,
    private val component: ComponentName,
    private val action: String?,
) {
    @Volatile protected var root: IBinder? = null
        private set
    val connected get() = root?.isBinderAlive == true
    @Volatile var lastError = ""
        protected set

    private val thread = HandlerThread("toy-link-$title").apply { start() }
    protected val line = Handler(thread.looper)
    /** Один и тот же исполнитель на все привязки: система запрещает менять его у одного ServiceConnection. */
    private val executor = Executor { line.post(it) }
    private var started = false
    private var bound = false
    private var waiting = false
    private var pause = Backoff.FIRST

    private val death = IBinder.DeathRecipient { line.post { lost("служба умерла") } }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (!bound) return // связь уже закрыта, ответ пришёл с опозданием
            waiting = false
            line.removeCallbacks(slow)
            try {
                service.linkToDeath(death, 0)
            } catch (_: RemoteException) {
                lost("служба умерла при подключении")
                return
            }
            root = service
            pause = Backoff.FIRST
            lastError = ""
            Journal.w("car", "$title: на связи")
            onReady(service)
        }

        override fun onServiceDisconnected(name: ComponentName) = lost("отключилась")
        override fun onBindingDied(name: ComponentName) = lost("привязка умерла")
        override fun onNullBinding(name: ComponentName) = lost("служба не отдаёт интерфейс")
    }

    private val retry = Runnable { bind() }
    private val slow = Runnable { if (waiting) lost("не ответила за ${CONNECT_MS / 1000} с") }

    fun start() = line.post {
        if (!started) {
            started = true
            bind()
        }
    }

    open fun stop() {
        line.post {
            started = false
            line.removeCallbacks(retry)
            line.removeCallbacks(slow)
            drop()
            onLost()
        }
    }

    /** Служба Тоя закрывается: связь больше не понадобится. */
    fun close() {
        stop()
        thread.quitSafely()
    }

    /** Машина проснулась: связь проверяется сразу, пауза перед повтором сбрасывается. [slept]: был настоящий сон. */
    fun poke(slept: Boolean) {
        line.post {
            if (!started) return@post
            pause = Backoff.FIRST
            val b = root
            if (b != null && b.isBinderAlive && b.pingBinder()) onPoke(slept)
            else if (b != null) lost("после сна не отвечает")
            else if (!waiting) { line.removeCallbacks(retry); bind() }
        }
    }

    private fun bind() {
        if (!started || connected) return
        drop()
        val intent = Intent().setComponent(component)
        if (action != null) intent.action = action
        val ok = try {
            ctx.bindService(intent, Context.BIND_AUTO_CREATE, executor, conn)
        } catch (e: SecurityException) {
            lastError = "$title: нет прав"
            false
        }
        bound = true // и при отказе: система всё равно держит запись о привязке
        waiting = ok
        if (ok) line.postDelayed(slow, CONNECT_MS) else lost(lastError.takeIf { it.endsWith("нет прав") } ?: "служба не найдена")
    }

    private fun lost(why: String) {
        if (!started) return
        lastError = if (why.startsWith(title)) why else "$title: $why"
        Journal.w("car", "$lastError, повтор через ${pause / 1000} с")
        drop()
        onLost()
        line.removeCallbacks(retry)
        line.postDelayed(retry, pause)
        pause = Backoff.next(pause)
    }

    private fun drop() {
        waiting = false
        line.removeCallbacks(slow)
        root?.let { try { it.unlinkToDeath(death, 0) } catch (_: NoSuchElementException) {} }
        root = null
        if (bound) {
            bound = false
            try { ctx.unbindService(conn) } catch (_: IllegalArgumentException) {}
        }
    }

    /** Все три зовутся из потока этой связи. */
    protected open fun onReady(binder: IBinder) {}
    protected open fun onLost() {}
    protected open fun onPoke(slept: Boolean) {}

    private companion object {
        const val CONNECT_MS = 15_000L
    }
}
