package ru.bz3x.assistant.car

import android.content.Context
import android.media.AudioManager
import ru.bz3x.assistant.Journal
import ru.bz3x.assistant.voice.CarPort
import ru.bz3x.assistant.voice.Lines
import ru.bz3x.assistant.voice.Reply
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Единственное место, где Той управляет машиной. Сюда приходят действия и офлайн-роутера, и облака.
 * Порядок: проверка имени и границ → запрет на ходу → вызов сервиса → проверка ответа → короткая честная фраза.
 * Согласие звучит только когда сервис принял команду; где ответа у сервиса нет, состояние перечитывается. Слова: [Lines].
 */
class VehicleExecutor(private val ctx: Context, hardKey: HardKeyClient) : CarPort {
    /** [call] заполнен, когда нужно подтверждение звонка. */
    class Result(val reply: Reply, val ok: Boolean = true, val call: AppActions.Contact? = null) {
        constructor(say: String, ok: Boolean = true, call: AppActions.Contact? = null) : this(Reply(say), ok, call)
        val say get() = reply.say
    }

    /** [speed] уже проверена SpeedGate; [gear]: P, R, N, D или пусто; [speedValid]: сервис подтвердил скорость приборки. */
    class Telemetry(
        val speed: Int?, val rangeKm: Int?, val soc: Int?, val outside: Float?, val climateSet: Float?, val gear: String = "", val speedValid: Boolean? = null,
    )

    val adapter = CarAdapterClient(ctx)
    val power = CarPowerClient(ctx)
    val media = MediaCenterClient(ctx)
    val keys = hardKey
    private val androidCar = AndroidCar(ctx)
    private val apps = AppActions(ctx)
    private val audio = ctx.getSystemService(AudioManager::class.java)
    @Volatile private var worker = hands()
    private val shade = Executors.newSingleThreadExecutor { Thread(it, "toy-shade") }
    @Volatile private var shadeRun = 0

    private fun hands(): ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "toy-car") }

    fun start() = listOf(adapter, power, media).forEach { it.start() }

    fun close() {
        shade.shutdownNow() // шторка на полпути остановится сама, см. watchShade
        listOf(adapter, power, media).forEach { it.close() }
        worker.shutdownNow()
        androidCar.close()
    }

    /** Выполнить. Зависший сервис не держит голос: на действие даётся [LIMIT_MS]. */
    override fun run(a: CarAction): Result {
        CarActions.check(a)?.let {
            Journal.w("car", "отклонено: $it")
            return Result(Lines.CANT, false)
        }
        val r = timed { act(a) } ?: Result(Lines.LATE, false)
        Journal.w("car", "$a → ${if (r.ok) "принято" else "отказ"}: ${r.say}")
        return r
    }

    /** Машина проснулась: связи проверяются заново. */
    fun revive(slept: Boolean) {
        listOf(adapter, power, media).forEach { it.poke(slept) }
        if (slept) androidCar.reset()
    }

    /** Отвечает ли подсервис климата. Не из главного потока. */
    fun ready() = timed(STATUS_MS) { adapter.ready() } ?: false

    private fun <T> timed(limit: Long = LIMIT_MS, body: () -> T): T? {
        val on = worker
        val begun = AtomicBoolean()
        val f = try { on.submit(Callable { begun.set(true); body() }) } catch (_: RejectedExecutionException) { return null }
        return try {
            f.get(limit, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            Journal.w("car", "сервис машины молчит дольше $limit мс")
            f.cancel(true)
            // Поток застрял в чужом сервисе: следующая команда пойдёт по новому, а эта, очнувшись, ничего не сделает.
            if (begun.get() && worker === on) { worker = hands(); on.shutdownNow() }
            null
        } catch (e: InterruptedException) {
            f.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (e: Exception) {
            Journal.w("car", "исполнитель: ${e.cause ?: e}")
            null
        }
    }

    // ---------- показания ----------

    private fun chassis(rpc: Rpc) = adapter.getInt(Aidl.ChassisAdapter.SUB, rpc)

    private fun gear(): String = when (chassis(Aidl.ChassisAdapter.getCarGearMode)) {
        Aidl.Gear.P -> "P"
        Aidl.Gear.R -> "R"
        Aidl.Gear.N -> "N"
        Aidl.Gear.D -> "D"
        else -> ""
    }

    /** Включена передача R: на экране камера, закрывать его нельзя. */
    fun reversing() = gear() == "R"

    private fun speedValid(): Boolean? = when (chassis(Aidl.ChassisAdapter.getCarSpeedVd)) {
        Aidl.SpeedValid.VALID -> true
        Aidl.SpeedValid.NOT_VALID -> false
        else -> null
    }

    private fun speed(gear: String = gear(), valid: Boolean? = speedValid()): Int? =
        SpeedGate.speed(chassis(Aidl.ChassisAdapter.getInstrumentCarSpeed), valid, gear.isNotEmpty().let { if (it) gear == "P" else null }, androidCar.speedKmh())

    private fun range() = adapter.getInt(Aidl.General.SUB, Aidl.General.getClusterVehicleRangeMileage)?.takeIf { it in 1..2000 }
    private fun soc() = adapter.getFloat(Aidl.DriveModeAdapter.SUB, Aidl.DriveModeAdapter.getDriveModeBattDisp)
        ?.takeIf { it > 0f && it <= 100f }?.let { Math.round(it) }

    private fun setTemp(area: Int) =
        adapter.getFloat(Aidl.HvacAdapter.SUB, Aidl.HvacAdapter.getHvacTemperature) { writeInt(area) }?.takeIf { it in 15f..33f }

    override fun telemetry(): Telemetry =
        timed(STATUS_MS) {
            val gear = gear()
            val valid = speedValid()
            Telemetry(speed(gear, valid), range(), soc(), androidCar.outside(), setTemp(Aidl.Area.FRONT_LEFT), gear, valid)
        }
            ?: Telemetry(null, null, null, null, null)

    private fun status(what: String): Result = when (what) {
        "range" -> range()?.let { Result(Lines.range(it)) } ?: no("запас хода")
        "battery" -> soc()?.let { Result(Lines.battery(it)) } ?: no("заряд")
        "speed" -> speed()?.let { Result(Lines.speed(it)) } ?: no("скорость")
        "odometer" -> adapter.getInt(Aidl.ClusterAdapter.SUB, Aidl.ClusterAdapter.getTotalMileage)?.takeIf { it in 1..2_000_000 }
            ?.let { Result(Lines.odometer(it)) } ?: no("пробег")
        "outside" -> androidCar.outside()?.let { Result(Lines.outside(Math.round(it))) } ?: no("температуру на улице")
        "tires" -> tires()
        else -> Lines.batteryAndRange(soc(), range())?.let { Result(it) } ?: no("заряд")
    }

    private fun tires(): Result {
        val wheels = listOf(
            "спереди слева" to Aidl.Area.FRONT_LEFT, "спереди справа" to Aidl.Area.FRONT_RIGHT,
            "сзади слева" to Aidl.Area.REAR_LEFT, "сзади справа" to Aidl.Area.REAR_RIGHT,
        ).mapNotNull { (name, area) ->
            adapter.getFloat(Aidl.ChassisAdapter.SUB, Aidl.ChassisAdapter.getTirePressure) { writeInt(area) }
                ?.let { Units.tireBar(it) }?.let { name to it }
        }
        if (wheels.isEmpty()) return no("давление в шинах")
        val same = wheels.size == 4 && wheels.maxOf { it.second } - wheels.minOf { it.second } < 0.15
        return Result(if (same) Lines.tires(wheels.sumOf { it.second } / 4) else Lines.tires(wheels))
    }

    private fun no(what: String) = Result(Lines.unseen(what), false)

    // ---------- действия ----------

    private fun act(a: CarAction): Result {
        if (SafetyGate.needsParking(a)) SafetyGate.refuse(a, speed())?.let { return Result(it, false) }
        val on = a.on == true
        val v = a.value ?: 0.0
        return when (a.name) {
            "climate_power" -> hvac(Aidl.HvacAdapter.setVrHvacSwitch, on, "климат")
            "climate_ac" -> hvac(Aidl.HvacAdapter.setVrHvacACSwitch, on, "кондиционер")
            "climate_auto" -> hvac(Aidl.HvacAdapter.setVrHvacAutoSwitch, on, "автоматический климат")
            "climate_sync" -> sync(on)
            "climate_temp" -> temp(a.zone, v)
            "climate_temp_step" -> tempStep(a.zone, v)
            "climate_recirc" -> hv(
                Aidl.HvacAdapter.setVrHvacAirCirculationMode, Lines.recirc(on),
                if (on) Aidl.Circulation.HVAC_AIR_INNER_CIRCULATION else Aidl.Circulation.HVAC_AIR_OUTSIDE_CIRCULATION,
            )
            "climate_defrost_front" -> hv(
                Aidl.HvacAdapter.setVrDefrostSwitch, Lines.power(on, "обдув лобового стекла"), Aidl.Area.FRONT, state(on),
            )
            "climate_defrost_rear" -> hv(
                Aidl.HvacAdapter.setVrDefrostSwitch, Lines.power(on, "обогрев заднего стекла"),
                Aidl.Area.REAR, state(on),
            )
            "climate_fan" -> fan(v.toInt())
            "climate_fan_step" -> adapter.getInt(Aidl.HvacAdapter.SUB, Aidl.HvacAdapter.getHvacWindSpeed) { writeInt(Aidl.Area.FRONT) }
                ?.takeIf { it in 0..7 }?.let { fan((it + v.toInt()).coerceIn(1, 7)) }
                ?: Result(Lines.NO_FAN, false)
            "climate_flow" -> flow(a.text)
            "climate_purify" -> hv(
                Aidl.HvacAdapter.setPm25CleanReq, Lines.power(on, "очистку воздуха"),
                if (on) Aidl.IonPopup.HVAC_ION_POPUP_REQ else Aidl.IonPopup.HVAC_ION_POPUP_NO_REQ,
            )
            "climate_ion" -> hv(Aidl.HvacAdapter.setVrHvacIonSwitch, Lines.power(on, "ионизатор"), state(on))
            "seat_heat" -> seat(Aidl.SeatAdapter.setHvacSeatHeatingLevel, a.zone, v.toInt(), "подогрев")
            "seat_vent" -> seat(Aidl.SeatAdapter.setHvacSeatVentilatingLevel, a.zone, v.toInt(), "вентиляцию")
            "wheel_heat" -> body(Aidl.BodyAdapter.setSteerHeatState, state(on), Lines.power(on, "подогрев руля"))
            "window" -> window(a.zone.ifEmpty { "driver" }, v)
            "sunshade" -> shade(v)
            "sunshade_stop" -> { shadeRun++; shadeOrder(Aidl.SunShade.STOP, Lines.shadeStop()) }
            "trunk" -> trunk(a.text)
            "doors_lock" -> locks(on)
            "charge_port_open" -> chargePort()
            "seat_memory" -> said(
                adapter.order(Aidl.IntelligentAdapter.SUB, Aidl.IntelligentAdapter.recallFLSeatMemory) { writeByte(v.toInt().toByte()) },
                Lines.seatMemory(v.toInt()),
            )
            "mirrors_fold" -> body(
                Aidl.BodyAdapter.setRearviewMirrorDeployment, if (on) Aidl.Mirror.FOLD else Aidl.Mirror.UNFOLD,
                Lines.mirrors(on),
            )
            "mirrors_antiglare" -> body(
                Aidl.BodyAdapter.setRearviewMirrorAntiGlare, if (on) Aidl.Common.ACTIVE else Aidl.Common.NOT_ACTIVE,
                Lines.power(on, "затемнение зеркал"),
            )
            "ambient" -> body(Aidl.BodyAdapter.setEnIALUserCfg, state(on), Lines.power(on, "подсветку салона"))
            "ambient_level" -> ambientLevel(v)
            "ambient_color" -> ambientColor(a.text)
            "cabin_light" -> said(
                adapter.order(Aidl.Cabin.SUB, Aidl.Cabin.setVrRoomLampReq) { writeInt(if (on) LAMP_ON else LAMP_OFF) },
                Lines.power(on, "свет в салоне"),
            )
            "headlights" -> headlights(a.text)
            "drive_mode" -> driveMode(a.text)
            "regen" -> regen(a.text)
            "auto_hold" -> autoHold(on)
            "cameras_360" -> cameras(on)
            "wireless_charge" -> body(
                Aidl.BodyAdapter.setPhoneChargeOnAir, state(on), Lines.power(on, "беспроводную зарядку"),
            )
            "screen_brightness" -> said(power.setBrightness(Units.brightness(v)), Lines.brightness(v.toInt()))
            "screen_brightness_step" -> power.brightness()?.let { now ->
                val next = (Units.brightnessPercent(now) + v).coerceIn(0.0, 100.0)
                said(power.setBrightness(Units.brightness(next)), Lines.brightnessStep(v > 0))
            } ?: Result(Lines.NO_BRIGHTNESS, false)
            "screen_power" -> said(power.screen(on), Lines.screen(on))
            "media" -> media(a.text)
            "now_playing" -> media.now()?.let { Result(Lines.playing(listOf(it.author, it.title).filter { s -> s.isNotEmpty() }.joinToString(", "))) }
                ?: Result(Lines.PLAYER_SILENT, false)
            "volume" -> volume(v)
            "volume_step" -> volumeStep(v)
            "volume_mute" -> mute(on)
            "bluetooth" -> apps.bluetooth(on)
            "wifi" -> apps.wifi()
            "navigate" -> apps.navigate(a.text)
            "open_app" -> apps.open(a.text)
            "call" -> apps.find(a.text)
            "car_status" -> status(a.text)
            else -> Result(Lines.CANT, false)
        }
    }

    /** Фраза по причине отказа: null значит «сервис принял». */
    private fun said(error: String?, yes: Reply) = if (error == null) Result(yes) else Result(refusal(error), false)

    private fun refusal(error: String) = when {
        error.contains("нет связи") || error.contains("умер") -> Lines.NO_LINK
        error.contains("-9001") || error.contains("такого") -> Lines.NO_SUCH
        error.contains("прав") -> Lines.DENIED
        else -> Lines.REFUSED
    }

    private fun state(on: Boolean) = if (on) Aidl.Common.COMMON_STATE_ON else Aidl.Common.COMMON_STATE_OFF

    private fun hv(rpc: Rpc, yes: Reply, vararg args: Int) =
        said(adapter.command(Aidl.HvacAdapter.SUB, rpc) { args.forEach { writeInt(it) } }, yes)

    private fun hvac(rpc: Rpc, on: Boolean, what: String) = hv(rpc, Lines.power(on, what), Aidl.Area.FRONT, state(on))

    private fun body(rpc: Rpc, value: Int, yes: Reply) =
        said(adapter.command(Aidl.BodyAdapter.SUB, rpc) { writeInt(value) }, yes)

    private fun sync(on: Boolean): Result {
        val yes = Lines.sync(on)
        val first = hv(Aidl.HvacAdapter.setVrHvacSyncSwitch, yes, state(on))
        if (first.ok) return first
        return said(adapter.order(Aidl.Hvac.SUB, Aidl.Hvac.setHvacSyncState) { writeInt(if (on) 1 else 0) }, yes)
    }

    private fun zones(zone: String) = when (zone) {
        "driver" -> listOf(Aidl.Area.FRONT_LEFT)
        "passenger" -> listOf(Aidl.Area.FRONT_RIGHT)
        else -> listOf(Aidl.Area.FRONT_LEFT, Aidl.Area.FRONT_RIGHT)
    }

    private fun putTemp(area: Int, celsius: Double) =
        adapter.command(Aidl.HvacAdapter.SUB, Aidl.HvacAdapter.setVrHvacTemperature) { writeInt(area); writeByte(Units.tempByte(celsius)) }

    private fun temp(zone: String, celsius: Double): Result {
        val t = celsius.coerceIn(Units.TEMP_MIN, Units.TEMP_MAX)
        val error = zones(zone).firstNotNullOfOrNull { putTemp(it, t) }
        return said(error, if (t > celsius) Lines.tempFloor(t) else Lines.temp(t, zone == "passenger"))
    }

    private fun tempStep(zone: String, step: Double): Result {
        var last = 0.0
        var edge = false
        var moved = false
        for (area in zones(zone)) {
            val now = setTemp(area) ?: return Result(Lines.NO_TEMP, false)
            last = (now + step).coerceIn(Units.TEMP_MIN, Units.TEMP_MAX)
            if (last == now.toDouble()) { edge = true; continue }
            moved = true
            putTemp(area, last)?.let { return Result(refusal(it), false) }
        }
        if (edge && !moved) return Result(Lines.tempEdge(step > 0, last))
        return Result(Lines.tempStep(step > 0, last))
    }

    private fun fan(level: Int): Result = said(
        adapter.order(Aidl.HvacAdapter.SUB, Aidl.HvacAdapter.setVrHvacWindSpeed) { writeInt(Aidl.Area.FRONT); writeInt(level) },
        Lines.fan(level),
    )

    private fun flow(to: String): Result {
        val mode = when (to) {
            "face" -> Aidl.WindMode.HVAC_FACE_MODE
            "face_feet" -> Aidl.WindMode.HVAC_FACE_FOOT_MODE
            "feet" -> Aidl.WindMode.HVAC_FOOT_MODE
            "feet_windshield" -> Aidl.WindMode.HVAC_FOOT_DEFROST_MODE
            else -> Aidl.WindMode.HVAC_DEFROST_MODE
        }
        return hv(Aidl.HvacAdapter.setVrHvacWindMode, Lines.flow(to), Aidl.Area.FRONT, mode)
    }

    private fun seat(rpc: Rpc, zone: String, level: Int, what: String): Result {
        val error = zones(zone.ifEmpty { "driver" }).firstNotNullOfOrNull { area ->
            adapter.command(Aidl.SeatAdapter.SUB, rpc) { writeInt(area); writeInt(level) }
        }
        return said(error, Lines.seat(what, zone.ifEmpty { "driver" }, level))
    }

    private fun window(zone: String, percent: Double): Result {
        val pos = Units.windowPos(percent)
        val yes = Lines.window(zone, percent.toInt())
        val one = when (zone) {
            "driver" -> Aidl.Area.FRONT_LEFT
            "passenger" -> Aidl.Area.FRONT_RIGHT
            "rear_left" -> Aidl.Area.REAR_LEFT
            "rear_right" -> Aidl.Area.REAR_RIGHT
            else -> null
        }
        if (one != null) return said(adapter.command(Aidl.DoorAdapter.SUB, Aidl.DoorAdapter.setWindowPos) { writeInt(one); writeFloat(pos) }, yes)
        val many = when (zone) {
            "front" -> intArrayOf(Aidl.Area.FRONT_LEFT, Aidl.Area.FRONT_RIGHT)
            "rear" -> intArrayOf(Aidl.Area.REAR_LEFT, Aidl.Area.REAR_RIGHT)
            else -> intArrayOf(Aidl.Area.FRONT_LEFT, Aidl.Area.FRONT_RIGHT, Aidl.Area.REAR_LEFT, Aidl.Area.REAR_RIGHT)
        }
        return said(
            adapter.order(Aidl.DoorAdapter.SUB, Aidl.DoorAdapter.setMultiDirectionalWindowPos) { writeFloat(pos); writeIntArray(many) }, yes,
        )
    }

    // ---------- шторка ----------

    private fun shadeOrder(action: Int, yes: Reply) = said(
        adapter.order(Aidl.DoorAdapter.SUB, Aidl.DoorAdapter.setSunShadeOperation) {
            writeInt(Aidl.Area.FRONT); writeInt(action); writeInt(SHADE_NO_POS)
        }, yes,
    )

    private fun shadePos(): Int? =
        adapter.getInt(Aidl.DoorAdapter.SUB, Aidl.DoorAdapter.getSunShadePosition) { writeInt(Aidl.Area.FRONT) }?.takeIf { it in 0..200 }

    private fun shade(percent: Double): Result {
        val run = ++shadeRun
        if (percent <= 0) return shadeOrder(Aidl.SunShade.FULLY_CLOSE, Lines.shade(0))
        if (percent >= 100) return shadeOrder(Aidl.SunShade.FULLY_OPEN, Lines.shade(100))
        // На процент сервис этой машины не умеет: Той пускает шторку и останавливает её по датчику положения.
        val from = shadePos() ?: return Result(Lines.SHADE_BLIND, false)
        val target = (percent * 2).toInt()
        if (Math.abs(target - from) < SHADE_NEAR) return Result(Lines.SHADE_THERE)
        val open = target > from
        val r = shadeOrder(if (open) Aidl.SunShade.FULLY_OPEN else Aidl.SunShade.FULLY_CLOSE, Lines.shade(percent.toInt()))
        if (r.ok) shade.execute { watchShade(run, target, open) }
        return r
    }

    private fun watchShade(run: Int, target: Int, open: Boolean) {
        val until = System.currentTimeMillis() + SHADE_LIMIT_MS
        try {
            while (shadeRun == run && System.currentTimeMillis() < until) {
                val p = shadePos() ?: break
                if (if (open) p >= target - SHADE_LEAD else p <= target + SHADE_LEAD) break
                Thread.sleep(120)
            }
        } catch (_: InterruptedException) {
            // Служба закрывается, а шторка едет: флаг прерывания уже снят, остановка уйдёт машине.
        }
        Thread.interrupted() // прерванный поток иначе не сможет отдать остановку
        if (shadeRun == run) shadeOrder(Aidl.SunShade.STOP, Lines.shadeStop())
    }

    // ---------- проверка чтением ----------

    /** Читает, пока не получит [want] или не выйдет время. null: сервис не отвечает. */
    private fun settled(want: (Int) -> Boolean, read: () -> Int?): Boolean? {
        var seen = false
        repeat(CHECKS) {
            Thread.sleep(CHECK_MS)
            val v = read()
            if (v != null) { seen = true; if (want(v)) return true }
        }
        return if (seen) false else null
    }

    private fun confirmed(error: String?, ok: Boolean?, yes: Reply): Result = when {
        error != null -> Result(refusal(error), false)
        ok == false -> Result(Lines.UNPROVED, false)
        else -> Result(yes)
    }

    private fun trunk(what: String): Result {
        val code = when (what) {
            "open" -> Aidl.Tailgate.PLG_OPEN
            "close" -> Aidl.Tailgate.PLG_CLOSE
            else -> Aidl.Tailgate.PLG_STOP
        }
        return said(adapter.order(Aidl.DoorAdapter.SUB, Aidl.DoorAdapter.setTailgateSwitchSt) { writeInt(code) }, Lines.trunk(what))
    }

    private fun locks(lock: Boolean): Result {
        val want = if (lock) Aidl.DoorLock.LOCK_DOOR else Aidl.DoorLock.UN_LOCK_DOOR
        val error = adapter.command(Aidl.DoorAdapter.SUB, Aidl.DoorAdapter.setAllDoorLockState) { writeInt(want) }
        val ok = if (error == null) settled({ it == want }) { adapter.getInt(Aidl.DoorAdapter.SUB, Aidl.DoorAdapter.getAllDoorLockState) } else null
        return confirmed(error, ok, Lines.doors(lock))
    }

    private fun chargePort(): Result = said(
        adapter.byteOrder(Aidl.CarbinAdapter.SUB, Aidl.CarbinAdapter.unLockPowerFillerCap), Lines.chargePort(),
    )

    private fun headlights(mode: String): Result {
        val code = when (mode) {
            "auto" -> Aidl.HeadLight.AUTO_LIGHT
            "low" -> Aidl.HeadLight.LOW_BEAM
            "position" -> Aidl.HeadLight.POSITION_LIGHT
            else -> Aidl.HeadLight.NOT_ACTIVE
        }
        return body(Aidl.BodyAdapter.setHeadLightMode, code, Lines.headlights(mode))
    }

    private fun ambientLevel(percent: Double): Result {
        if (percent <= 0) return body(Aidl.BodyAdapter.setEnIALUserCfg, state(false), Lines.power(false, "подсветку салона"))
        val level = Units.ambientLevel(percent)
        return said(adapter.order(Aidl.BodyAdapter.SUB, Aidl.BodyAdapter.setEnIALBrightnessLevel) { writeInt(level) }, Lines.ambientLevel(level))
    }

    private fun ambientColor(color: String): Result {
        val code = Aidl.COLORS[color] ?: return Result(Lines.NO_COLOR, false)
        return said(adapter.order(Aidl.BodyAdapter.SUB, Aidl.BodyAdapter.setEnIALUserDefColor) { writeInt(code) }, Lines.ambientColor(color))
    }

    private fun driveMode(mode: String): Result {
        val code = when (mode) {
            "eco" -> Aidl.DriveMode.ECO_MODE
            "sport" -> Aidl.DriveMode.SPORT_MODE
            else -> Aidl.DriveMode.NORMAL_MODE
        }
        val error = adapter.order(Aidl.ChassisAdapter.SUB, Aidl.ChassisAdapter.setDriveModeCurrent) { writeInt(code) }
        val ok = if (error == null) settled({ it == code }) { adapter.getInt(Aidl.ChassisAdapter.SUB, Aidl.ChassisAdapter.getDriveModeCurrent) } else null
        return confirmed(error, ok, Lines.driveMode(mode))
    }

    private fun regen(level: String): Result {
        val code = when (level) {
            "off" -> REGEN_OFF
            "low" -> REGEN_LOW
            "medium" -> REGEN_MEDIUM
            else -> REGEN_HIGH
        }
        val error = adapter.order(Aidl.ChassisAdapter.SUB, Aidl.ChassisAdapter.setEnergyRecoverLevel) { writeInt(code) }
        val ok = if (error == null) settled({ it == code }) { adapter.getInt(Aidl.ChassisAdapter.SUB, Aidl.ChassisAdapter.getEnergyRecoverLevel) } else null
        return confirmed(error, ok, Lines.regen(level))
    }

    private fun holdOn(): Boolean? = when (adapter.getInt(Aidl.ChassisAdapter.SUB, Aidl.ChassisAdapter.getAvhSoftSwitch)) {
        Aidl.AutoHold.ON, Aidl.AutoHold.STANDBY -> true
        Aidl.AutoHold.OFF -> false
        else -> null
    }

    /** Auto Hold у сервиса только кнопкой-переключателем: без чтения состояния нажимать нельзя. */
    private fun autoHold(on: Boolean): Result {
        val now = holdOn() ?: return Result(Lines.NO_HOLD, false)
        if (now == on) return Result(Lines.holdSame(on))
        val error = adapter.order(Aidl.ChassisAdapter.SUB, Aidl.ChassisAdapter.setAvhSoftSwitch) { writeInt(Aidl.Button.PRESS) }
        val ok = if (error == null) settled({ it == (if (on) 1 else 0) }) { holdOn()?.let { if (it) 1 else 0 } } else null
        return confirmed(error, ok, Lines.power(on, "автоудержание"))
    }

    private fun cameras(on: Boolean): Result {
        val read = { adapter.getInt(Aidl.Avm.SUB, Aidl.Avm.getAvmDisplaySt) }
        val before = read()
        val error = adapter.order(Aidl.Avm.SUB, Aidl.Avm.setAvmVRSvmSwitch) { writeInt(if (on) AVM_ON else AVM_OFF) }
        if (error != null) return Result(refusal(error), false)
        // Значений состояния камер контракт не описывает. Картинка могла уже быть такой, как просят: это не отказ.
        if (before != null && settled({ it != before }, read) == false) return Result(if (on) Lines.CAMERAS_SAME else Lines.CAMERAS_GONE)
        return Result(Lines.cameras(on))
    }

    // ---------- плеер и громкость ----------

    private fun media(what: String): Result = when (what) {
        "pause" -> said(media.pause(), Lines.media(what)).orKey(apps, what)
        "next" -> said(media.next(), Lines.media(what)).orKey(apps, what)
        "prev" -> said(media.prev(), Lines.media(what)).orKey(apps, what)
        else -> said(media.play(), Lines.media(what)).orKey(apps, what)
    }

    /** Плеер не из магнитолы (Яндекс Музыка, радио) штатной службе не виден: ему уходит обычная медиакнопка. */
    private fun Result.orKey(apps: AppActions, what: String) = if (ok) this else apps.mediaKey(what)

    private fun volume(percent: Double): Result {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val want = Math.round(percent / 100 * max).toInt().coerceIn(0, max)
        return setVolume(want, Lines.volume(percent.toInt()))
    }

    private fun volumeStep(step: Double): Result {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val d = Math.round(step / 100 * max).toInt().let { if (it == 0) (if (step > 0) 1 else -1) else it }
        val want = (now + d).coerceIn(0, max)
        if (want == now) return Result(Lines.volumeEdge(step > 0))
        return setVolume(want, Lines.volumeStep(step > 0))
    }

    private fun setVolume(want: Int, yes: Reply): Result {
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, want, AudioManager.FLAG_SHOW_UI)
        } catch (e: SecurityException) {
            Journal.w("car", "громкость: $e")
        }
        return if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == want) Result(yes)
        else Result(Lines.NO_VOLUME, false)
    }

    private fun mute(on: Boolean): Result {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
        return if (audio.isStreamMute(AudioManager.STREAM_MUSIC) == on) Result(Lines.mute(on))
        else Result(Lines.NO_VOLUME, false)
    }

    override fun dial(c: AppActions.Contact): Result = apps.dial(c)

    override fun dialog(on: Boolean) = keys.dialog(on)

    companion object {
        private const val LIMIT_MS = 4_000L
        private const val STATUS_MS = 1_500L // показания для облака: вопрос не ждёт молчащую машину
        private const val CHECKS = 6
        private const val CHECK_MS = 200L
        private const val LAMP_ON = 2
        private const val LAMP_OFF = 1
        private const val AVM_ON = 2
        private const val AVM_OFF = 1
        private const val REGEN_LOW = 2
        private const val REGEN_MEDIUM = 3
        private const val REGEN_HIGH = 100
        private const val REGEN_OFF = 101
        private const val SHADE_NO_POS = 255
        private const val SHADE_NEAR = 10
        private const val SHADE_LEAD = 4
        private const val SHADE_LIMIT_MS = 25_000L
    }
}
