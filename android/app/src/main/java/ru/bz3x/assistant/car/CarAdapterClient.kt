package ru.bz3x.assistant.car

import android.content.ComponentName
import android.content.Context
import android.os.IBinder
import android.os.Parcel
import ru.bz3x.assistant.Journal
import java.util.concurrent.ConcurrentHashMap

/** CarAdapterService: 27 подсервисов машины. Каждый берётся по имени один раз и хранится до обрыва связи. */
class CarAdapterClient(ctx: Context) : ServiceLink(
    ctx, "CarAdapter",
    ComponentName("com.gxa.appservice.caradapter", "com.gxa.appservice.caradapter.CarAdapterService"),
    "com.gxa.lib.caradapter.ICarAdapterService",
) {
    private val subs = ConcurrentHashMap<String, IBinder>()

    override fun onLost() = subs.clear()

    /** Подсервис климата получен: машина правда отвечает, а не только держит связь. */
    fun ready() = connected && sub(Aidl.HvacAdapter.SUB) != null

    private fun sub(name: String): IBinder? {
        subs[name]?.let { if (it.isBinderAlive) return it else subs.remove(name) }
        val r = BinderRpc.call(root, Aidl.Root.getCarAdapterService, { writeString(name) }) { readStrongBinder() }
        if (r.value == null) {
            lastError = "CarAdapter.$name: ${r.error ?: "такого подсервиса нет"}"
            Journal.rare("car", lastError)
            return null
        }
        subs[name] = r.value
        return r.value
    }

    fun getInt(name: String, rpc: Rpc, write: Parcel.() -> Unit = {}): Int? =
        value(rpc, BinderRpc.call(sub(name), rpc, write) { readInt() })?.takeIf { it !in BAD }

    fun getFloat(name: String, rpc: Rpc, write: Parcel.() -> Unit = {}): Float? =
        value(rpc, BinderRpc.call(sub(name), rpc, write) { readFloat() })?.takeIf { it.isFinite() && it.toInt() !in BAD }

    /** Команда с ответом CommonState. null: машина приняла; иначе причина отказа. */
    fun command(name: String, rpc: Rpc, write: Parcel.() -> Unit): String? {
        val r = BinderRpc.call(sub(name), rpc, write) { readInt() }
        val why = when {
            !r.ok -> r.error
            r.value == Aidl.Common.COMMON_SUCCEED -> null
            else -> codeText(r.value ?: 0)
        }
        return note(rpc, why)
    }

    /** Команда без кода возврата: ответ «принято» значит только, что сервис не бросил исключение. */
    fun order(name: String, rpc: Rpc, write: Parcel.() -> Unit = {}): String? = note(
        rpc,
        if (rpc.oneway) BinderRpc.send(sub(name), rpc, write).error else BinderRpc.call(sub(name), rpc, write) { }.error,
    )

    /** Команда с ответом-байтом: его значения сервис не описывает, в журнал пишется как есть. */
    fun byteOrder(name: String, rpc: Rpc): String? {
        val r = BinderRpc.call(sub(name), rpc) { readByte() }
        if (r.ok) Journal.w("car", "${rpc.name}: ответ ${r.value}")
        return note(rpc, r.error)
    }

    private fun <T> value(rpc: Rpc, r: Reply<T>): T? {
        note(rpc, r.error)
        return r.value
    }

    private fun note(rpc: Rpc, why: String?): String? {
        if (why != null) {
            lastError = "${rpc.name}: $why"
            Journal.rare("car", lastError)
        }
        return why
    }

    companion object {
        private val BAD = -9004..-9001

        /** Коды ошибок CarAdapterService: словами, для журнала и last_err. */
        fun codeText(code: Int) = when (code) {
            -9001 -> "-9001, недопустимое значение"
            -9002 -> "-9002, сбой службы свойств"
            -9003 -> "-9003, свойство пустое"
            -9004 -> "-9004, служба машины недоступна"
            Aidl.Common.COMMON_FAIL -> "сервис отказал"
            else -> "код $code"
        }
    }
}
