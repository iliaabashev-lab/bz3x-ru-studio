package ru.bz3x.assistant.car

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import ru.bz3x.assistant.Journal

/**
 * Связь с одной штатной службой машины: подключается сама, следит за её смертью и возвращается
 * с растущей паузой 1, 2, 4 … 60 с. Службы нет в прошивке или она не пускает: паузы остаются, Той работает без неё.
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

    protected val main = Handler(Looper.getMainLooper())
    private var started = false
    private var bound = false
    private var pause = Backoff.FIRST

    private val death = IBinder.DeathRecipient { main.post { lost("служба умерла") } }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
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

    fun start() = main.post {
        if (!started) {
            started = true
            bind()
        }
    }

    open fun stop() {
        main.post {
            started = false
            main.removeCallbacks(retry)
            drop()
            onLost()
        }
    }

    private fun bind() {
        if (!started || connected) return
        drop()
        val intent = Intent().setComponent(component)
        if (action != null) intent.action = action
        val ok = try {
            ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            lastError = "$title: нет прав"
            false
        }
        bound = true
        if (!ok) lost(lastError.ifEmpty { "служба не найдена" })
    }

    private fun lost(why: String) {
        if (!started) return
        lastError = if (why.startsWith(title)) why else "$title: $why"
        Journal.w("car", "$lastError, повтор через ${pause / 1000} с")
        drop()
        onLost()
        main.removeCallbacks(retry)
        main.postDelayed(retry, pause)
        pause = Backoff.next(pause)
    }

    private fun drop() {
        root?.let { try { it.unlinkToDeath(death, 0) } catch (_: NoSuchElementException) {} }
        root = null
        if (bound) {
            bound = false
            try { ctx.unbindService(conn) } catch (_: IllegalArgumentException) {}
        }
    }

    /** Поток main. */
    protected open fun onReady(binder: IBinder) {}
    protected open fun onLost() {}
}
