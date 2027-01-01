package ru.bz3x.assistant.car

import android.car.Car
import android.car.VehiclePropertyIds
import android.car.hardware.property.CarPropertyManager
import android.content.Context
import android.location.LocationManager
import android.os.SystemClock
import ru.bz3x.assistant.Journal

/**
 * То, что Android отдаёт обычному приложению без AIDL: температура за бортом и вторая точка зрения на скорость.
 * Штатный сервис при пустом свойстве отвечает «0 км/ч», поэтому для запретов на ходу нужен ещё один источник.
 */
class AndroidCar(private val ctx: Context) {
    @Volatile private var car: Car? = null
    @Volatile private var props: CarPropertyManager? = null
    @Volatile private var retryAt = 0L

    private fun float(prop: Int): Float? {
        if (SystemClock.elapsedRealtime() < retryAt) return null
        return try {
            if (props == null) {
                car = Car.createCar(ctx)
                props = car?.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager
            }
            props?.getProperty<Any>(prop, 0)?.value as? Float
        } catch (e: SecurityException) {
            null // право CAR_SPEED водитель не выдал
        } catch (t: Throwable) {
            Journal.w("car", "android.car недоступен: $t")
            close()
            retryAt = SystemClock.elapsedRealtime() + RETRY_MS
            null
        }
    }

    fun outside(): Float? = float(VehiclePropertyIds.ENV_OUTSIDE_TEMPERATURE)?.takeIf { it in -60f..70f }

    /** После сна машины связь с android.car берётся заново. */
    fun reset() {
        close()
        retryAt = 0
    }

    /** Наибольшая скорость по Android Car и GPS, км/ч. null: ни один источник не ответил. */
    fun speedKmh(): Int? {
        val a = float(VehiclePropertyIds.PERF_VEHICLE_SPEED)?.let { Math.round(Math.abs(it) * 3.6f) }
        return listOfNotNull(a, gpsKmh()).maxOrNull()
    }

    private fun gpsKmh(): Int? = try {
        val l = ctx.getSystemService(LocationManager::class.java)?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        val fresh = l != null && SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos < 5_000_000_000L
        if (l != null && fresh && l.hasSpeed()) Math.round(l.speed * 3.6f) else null
    } catch (_: SecurityException) {
        null
    }

    fun close() {
        try { car?.disconnect() } catch (_: Exception) {}
        car = null
        props = null
    }

    private companion object {
        const val RETRY_MS = 30_000L
    }
}
