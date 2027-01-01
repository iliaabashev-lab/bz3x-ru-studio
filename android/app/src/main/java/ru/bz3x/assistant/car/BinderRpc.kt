package ru.bz3x.assistant.car

import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException

/** Ответ вызова: либо значение, либо причина отказа. Исключения наружу не выходят. */
class Reply<out T>(val value: T?, val error: String?) {
    val ok get() = error == null
}

/** Вызовы Binder без .aidl-файлов: дескриптор и код берутся из [Aidl]. */
object BinderRpc {
    /** Исполнитель уже ответил «машина молчит»: запоздалая команда машине не уходит. */
    private const val LATE = "отменено по времени"

    /** Обычный вызов: ждёт ответ и обязательно читает исключение сервиса. */
    fun <T> call(binder: IBinder?, rpc: Rpc, write: Parcel.() -> Unit = {}, read: Parcel.() -> T): Reply<T> {
        require(!rpc.oneway) { "${rpc.name}: oneway, нужен send" }
        if (binder == null) return Reply(null, "нет связи")
        if (Thread.currentThread().isInterrupted) return Reply(null, LATE)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return guard(rpc) {
            try {
                data.writeInterfaceToken(rpc.descriptor)
                data.write()
                if (!binder.transact(rpc.code, data, reply, 0)) return@guard Reply(null, "сервис не знает код ${rpc.code}")
                reply.readException()
                Reply(reply.read(), null)
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }

    /** Вызов без ответа: FLAG_ONEWAY, reply = null. */
    fun send(binder: IBinder?, rpc: Rpc, write: Parcel.() -> Unit = {}): Reply<Unit> {
        require(rpc.oneway) { "${rpc.name}: не oneway, нужен call" }
        if (binder == null) return Reply(null, "нет связи")
        if (Thread.currentThread().isInterrupted) return Reply(null, LATE)
        val data = Parcel.obtain()
        return guard(rpc) {
            try {
                data.writeInterfaceToken(rpc.descriptor)
                data.write()
                if (binder.transact(rpc.code, data, null, IBinder.FLAG_ONEWAY)) Reply(Unit, null)
                else Reply(null, "сервис не знает код ${rpc.code}")
            } finally {
                data.recycle()
            }
        }
    }

    private inline fun <T> guard(rpc: Rpc, body: () -> Reply<T>): Reply<T> = try {
        body()
    } catch (e: DeadObjectException) {
        Reply(null, "${rpc.name}: сервис умер")
    } catch (e: RemoteException) {
        Reply(null, "${rpc.name}: ${e.message ?: "сбой связи"}")
    } catch (e: SecurityException) {
        Reply(null, "${rpc.name}: нет прав")
    } catch (e: RuntimeException) {
        // readException пересылает IllegalArgument, IllegalState, NullPointer сервиса.
        Reply(null, "${rpc.name}: ${e.javaClass.simpleName}")
    }
}
