package ru.bz3x.assistant.car

/**
 * Одно действие. Имена и границы общие для офлайн-роутера и облака: список ниже повторяет ACTIONS в
 * worker/index.js, совпадение проверяет android/tools/validate.py.
 */
data class CarAction(
    val name: String,
    val value: Double? = null,
    val on: Boolean? = null,
    val zone: String = "",
    val text: String = "",
) {
    override fun toString() = listOfNotNull(
        name, value?.let { if (it == Math.rint(it)) it.toInt().toString() else it.toString() },
        on?.let { if (it) "on" else "off" }, zone.ifEmpty { null }, text.ifEmpty { null },
    ).joinToString(" ")
}

/** Чего требует действие: число в границах, вкл/выкл, зона или слово из списка. */
class Spec(
    val min: Double? = null,
    val max: Double? = null,
    val switch: Boolean = false,
    val zones: Set<String> = emptySet(),
    val words: Set<String> = emptySet(),
    val free: Boolean = false,
)

object CarActions {
    private val FRONT = setOf("driver", "passenger", "both")
    private val WINDOWS = setOf("driver", "passenger", "front", "rear", "rear_left", "rear_right", "all")

    val ALL: Map<String, Spec> = mapOf(
        "climate_power" to Spec(switch = true),
        "climate_temp" to Spec(16.0, 32.0, zones = FRONT),
        "climate_temp_step" to Spec(-10.0, 10.0, zones = FRONT),
        "climate_ac" to Spec(switch = true),
        "climate_auto" to Spec(switch = true),
        "climate_sync" to Spec(switch = true),
        "climate_recirc" to Spec(switch = true),
        "climate_defrost_front" to Spec(switch = true),
        "climate_defrost_rear" to Spec(switch = true),
        "climate_fan" to Spec(1.0, 7.0),
        "climate_fan_step" to Spec(-6.0, 6.0),
        "climate_flow" to Spec(words = setOf("face", "face_feet", "feet", "feet_windshield", "windshield")),
        "climate_purify" to Spec(switch = true),
        "climate_ion" to Spec(switch = true),
        "seat_heat" to Spec(0.0, 3.0, zones = FRONT),
        "seat_vent" to Spec(0.0, 3.0, zones = FRONT),
        "wheel_heat" to Spec(switch = true),
        "window" to Spec(0.0, 100.0, zones = WINDOWS),
        "sunshade" to Spec(0.0, 100.0),
        "sunshade_stop" to Spec(),
        "trunk" to Spec(words = setOf("open", "close", "stop")),
        "doors_lock" to Spec(switch = true),
        "charge_port_open" to Spec(),
        "seat_memory" to Spec(1.0, 3.0),
        "mirrors_fold" to Spec(switch = true),
        "mirrors_antiglare" to Spec(switch = true),
        "ambient" to Spec(switch = true),
        "ambient_level" to Spec(0.0, 100.0),
        "ambient_color" to Spec(
            words = setOf("желтый", "голубой", "синий", "зеленый", "красный", "фиолетовый", "розовый", "белый", "оранжевый"),
        ),
        "cabin_light" to Spec(switch = true),
        "headlights" to Spec(words = setOf("auto", "low", "position", "off")),
        "drive_mode" to Spec(words = setOf("eco", "comfort", "sport")),
        "regen" to Spec(words = setOf("off", "low", "medium", "high")),
        "auto_hold" to Spec(switch = true),
        "cameras_360" to Spec(switch = true),
        "wireless_charge" to Spec(switch = true),
        "screen_brightness" to Spec(0.0, 100.0),
        "screen_brightness_step" to Spec(-100.0, 100.0),
        "screen_power" to Spec(switch = true),
        "media" to Spec(words = setOf("play", "pause", "next", "prev")),
        "now_playing" to Spec(),
        "volume" to Spec(0.0, 100.0),
        "volume_step" to Spec(-100.0, 100.0),
        "volume_mute" to Spec(switch = true),
        "bluetooth" to Spec(switch = true),
        "wifi" to Spec(switch = true),
        "navigate" to Spec(free = true),
        "open_app" to Spec(free = true),
        "call" to Spec(free = true),
        "car_status" to Spec(words = setOf("range", "battery", "speed", "odometer", "tires", "outside", "all")),
    )

    /** null: действие верно; иначе чего не хватает. Молча значения не подправляются. */
    fun check(a: CarAction): String? {
        val s = ALL[a.name] ?: return "незнакомое действие ${a.name}"
        if (s.min != null && s.max != null) {
            val v = a.value ?: return "${a.name}: нет числа"
            if (v.isNaN() || v < s.min || v > s.max) return "${a.name}: $v вне ${s.min.toInt()}..${s.max.toInt()}"
        }
        if (s.switch && a.on == null) return "${a.name}: нет вкл/выкл"
        if (s.zones.isNotEmpty() && a.zone.isNotEmpty() && a.zone !in s.zones) return "${a.name}: зона ${a.zone}"
        if (s.words.isNotEmpty() && a.text !in s.words) return "${a.name}: ${a.text.ifEmpty { "нет значения" }}"
        if (s.free && a.text.isBlank()) return "${a.name}: нет текста"
        return null
    }
}

/** Что нельзя на ходу. Порог 3 км/ч задан владельцем; неизвестная скорость считается движением. */
object SafetyGate {
    const val LIMIT_KMH = 3
    const val REFUSAL = "На ходу не буду, сначала остановитесь"
    const val NO_SPEED = "Не вижу скорость машины, поэтому не буду"

    fun needsParking(a: CarAction): Boolean = when (a.name) {
        "trunk" -> a.text != "stop"
        "mirrors_fold" -> a.on == true
        "seat_memory", "charge_port_open" -> true
        "doors_lock" -> a.on == false
        "headlights" -> a.text == "off"
        else -> false
    }

    /** null: можно. */
    fun refuse(a: CarAction, speedKmh: Int?): String? = when {
        !needsParking(a) -> null
        speedKmh == null -> NO_SPEED
        speedKmh > LIMIT_KMH -> REFUSAL
        else -> null
    }
}

/**
 * Скорость, которой можно верить. При пустом свойстве штатный сервис отвечает «0 км/ч», и без проверки багажник
 * открылся бы на ходу. Ноль приборки принимается, только если сервис подтвердил его (getCarSpeedVd), стоит
 * передача P или то же показывает независимый источник. Любой источник с движением важнее остальных.
 */
object SpeedGate {
    /** [instrument]: приборка; [valid]: её признак верности; [parked]: передача P; [other]: Android Car и GPS. null: неизвестно. */
    fun speed(instrument: Int?, valid: Boolean?, parked: Boolean?, other: Int?): Int? {
        val shown = instrument?.takeIf { it in 0..300 }
        val top = listOfNotNull(shown, other).maxOrNull()
        return when {
            top != null && top > SafetyGate.LIMIT_KMH -> top
            parked == true -> top ?: 0
            other != null -> top
            valid == true -> shown
            else -> null
        }
    }
}

/** Пересчёт величин в единицы машины. Источник формул: раздел «Откуда единицы» в AIDL_VERIFIED_MAP.md. */
object Units {
    const val TEMP_MIN = 18.0
    const val TEMP_MAX = 32.0

    fun tempByte(celsius: Double): Byte = Math.round((celsius.coerceIn(TEMP_MIN, TEMP_MAX) - 18.0) * 2).toInt().toByte()
    fun windowPos(percent: Double): Float = (percent.coerceIn(0.0, 100.0) * 2).toFloat()
    fun ambientLevel(percent: Double): Int = Math.ceil(percent.coerceIn(0.0, 100.0) * 8 / 100).toInt().coerceIn(1, 8)
    fun brightness(percent: Double): Int = Math.round(10 + percent.coerceIn(0.0, 100.0) * 245 / 100).toInt()
    fun brightnessPercent(raw: Int): Int = Math.round((raw.coerceIn(10, 255) - 10) * 100 / 245.0).toInt()

    /** Давление в барах. Сервис не называет единицу: бары, килопаскали и psi различаются величиной. 0: нет данных. */
    fun tireBar(v: Float): Double? = when {
        v >= 1f && v <= 6f -> v.toDouble()
        v >= 100f && v <= 600f -> v / 100.0
        v >= 15f && v <= 87f -> v * 0.0689476
        else -> null
    }
}
