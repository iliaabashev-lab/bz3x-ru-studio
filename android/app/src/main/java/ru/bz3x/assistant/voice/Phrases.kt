package ru.bz3x.assistant.voice

/** Постоянные ответы и каталог записей голоса. */
object Phrases {
    const val REPEAT = "Извините, не расслышал. Повторите, пожалуйста"
    const val NO_NET = "Интернета сейчас нет, но машиной управлять могу"
    /** Те же слова говорит worker/index.js, совпадение сверяет android/tools/validate.py. */
    const val NO_DATA = "Извините, точных данных сейчас не нашёл"
    const val CANT = "Извините, такого я не умею"
    const val NO_CITY = "Извините, не знаю такого города"
    const val NO_CALL = "Хорошо, не звоню"
    const val BYE = "Хорошо, выключаюсь. Включить меня снова можно на экране приложения"
    const val BAD_KEY = "Облако не принимает мой ключ"
    const val WAIT = "Слишком много вопросов подряд, подождите минуту, пожалуйста"
    const val NO_TOKEN = "Чтобы отвечать на вопросы, мне нужен ключ облака"
    const val NOTHING = "Мне пока нечего повторить"
    const val THANKS = "Пожалуйста, обращайтесь"
    const val HELLO = "Здравствуйте, рад вас слышать"
    const val WHO = "Я Той, ваш помощник. Управляю климатом, окнами, светом, сиденьями и музыкой. А с интернетом отвечаю ещё и на вопросы"
    const val CHECK = "Здравствуйте, я Той. Слышу вас хорошо и говорю этим голосом"
    const val HOME_KEPT = "Хорошо, запомнил адрес дома"
    const val WORK_KEPT = "Хорошо, запомнил адрес работы"
    const val BY_2GIS = "Хорошо, буду вести через 2ГИС"
    const val BY_YANDEX = "Хорошо, буду вести через Яндекс Навигатор"

    const val WHERE = "Куда едем?"
    const val WHICH_SEAT = "Какое положение: первое, второе или третье?"
    const val SEAT_BY_BUTTON = "Запомнить сиденье можно только кнопкой на двери"
    const val SEATS_THREE = "Положений всего три: первое, второе и третье"
    const val SEAT_REAR = "Извините, задними сиденьями управлять не могу"
    const val SEAT_LEVELS = "Могу поставить от одного до трёх"
    const val PERCENTS = "Могу поставить от нуля до ста процентов"
    const val LID_BY_HAND = "Лючок закрывается только рукой"
    const val HIGH_BEAM = "Дальний свет включается рычагом"
    const val FAN_LEVELS = "Обдув могу поставить от одного до семи"
    const val DEGREES = "Могу поставить от 18 до 32 градусов"

    /** Другие способы сказать то же самое: частые ответы не должны звучать как заведённые. */
    private val OTHER = mapOf(
        THANKS to listOf("Всегда пожалуйста", "Рад помочь"),
        HELLO to listOf("Здравствуйте, я на связи"),
        NO_CALL to listOf("Хорошо, звонок отменил"),
    )
    fun options(text: String) = listOf(text) + OTHER[text].orEmpty()

    /**
     * Каждое предложение, которое Той говорит сам, по порядку важности: записи голоса готовятся сверху вниз. Одно предложение
     * это одна запись. Сначала ответы на обычные команды, потом куски для связок команд, потом редкие числа и другие варианты.
     */
    val CATALOG: List<String> by lazy {
        val on = listOf(true, false)
        val power = on.flatMap { o ->
            listOf("кондиционер", "климат", "подогрев руля", "обдув лобового стекла", "обогрев заднего стекла").map { Lines.power(o, it) }
        }
        val daily = power + listOf(Lines.window("driver", 100), Lines.window("driver", 0), Lines.window("all", 0), Lines.window("all", 100), Lines.shade(100), Lines.shade(0)) +
            on.map(Lines::volumeStep) + listOf("next", "pause", "play", "prev").map(Lines::media) +
            listOf("подогрев", "вентиляцию").flatMap { w -> listOf(2, 0).map { Lines.seat(w, "driver", it) } } +
            listOf(22, 21, 23, 20, 24).map { Lines.temp(it.toDouble(), false) } + listOf(23, 22, 24, 21, 25, 20).flatMap { t -> on.map { Lines.tempStep(it, t.toDouble()) } } + on.map(Lines::recirc)
        val body = listOf("passenger", "front", "rear", "rear_left", "rear_right").flatMap { z -> listOf(100, 0).map { Lines.window(z, it) } } + listOf(
            Lines.trunk("open"), Lines.trunk("close"), Lines.trunk("stop"), Lines.shadeStop(), Lines.chargePort(), Lines.PARK, Lines.NO_SPEED,
        ) + on.map(Lines::doors) + on.map(Lines::mirrors) + on.map(Lines::cameras) + on.map(Lines::screen) + on.map(Lines::mute) + on.map(Lines::brightnessStep) + on.map(Lines::sync) +
            listOf("свет в салоне", "подсветку салона", "автоматический климат", "очистку воздуха", "ионизатор", "автоудержание", "беспроводную зарядку", "затемнение зеркал", "Bluetooth").flatMap { w -> on.map { Lines.power(it, w) } } +
            listOf("eco", "sport", "comfort").map(Lines::driveMode) + listOf("auto", "low", "position", "off").map(Lines::headlights) + listOf("off", "low", "medium", "high").map(Lines::regen) +
            listOf("face", "face_feet", "feet", "feet_windshield", "windshield").map(Lines::flow) + (1..7).map(Lines::fan) + (1..3).map(Lines::seatMemory)
        val talk = listOf(REPEAT, NO_NET, NO_DATA, CANT, THANKS, HELLO, NO_CALL, WAIT)
        val rare = listOf(
            BYE, WHO, CHECK, NO_CITY, BAD_KEY, NO_TOKEN, NOTHING, HOME_KEPT, WORK_KEPT, BY_2GIS, BY_YANDEX, WHERE, WHICH_SEAT, SEAT_BY_BUTTON, SEATS_THREE, SEAT_REAR, SEAT_LEVELS,
            PERCENTS, LID_BY_HAND, HIGH_BEAM, FAN_LEVELS, DEGREES,
        )
        val refusals = with(Lines) {
            listOf(
                CANT, LATE, NO_LINK, NO_SUCH, DENIED, REFUSED, UNPROVED, NO_VOLUME, NO_FAN, NO_TEMP, NO_BRIGHTNESS, NO_HOLD, NO_COLOR, SHADE_BLIND, SHADE_THERE, CAMERAS_SAME, CAMERAS_GONE, PLAYER_SILENT,
                NO_HOME, NO_WORK, NO_NAVIGATOR, NO_CONTACTS, CONTACTS_BROKEN, MAY_NOT_CALL, NO_PHONE, NO_BLUETOOTH,
            ) + on.map(::volumeEdge) + on.map(::holdSame) + on.map(::radioSame) + listOf(tempEdge(true, 32.0), tempEdge(false, 18.0), tempFloor(18.0), panel("Wi-Fi"), panel("Bluetooth"), byHand("Wi-Fi")) +
                listOf("запас хода", "заряд", "скорость", "пробег", "температуру на улице", "давление в шинах").map(::unseen)
        }
        val numbers = (18..32).map { Lines.temp(it.toDouble(), false) } + (18..28).flatMap { t -> on.map { Lines.tempStep(it, t.toDouble()) } } + (1..3).flatMap { n ->
            listOf("подогрев", "вентиляцию").flatMap { w -> listOf("driver", "passenger", "both").map { Lines.seat(w, it, n) } }
        } + listOf("подогрев", "вентиляцию").flatMap { w -> listOf("passenger", "both").map { Lines.seat(w, it, 0) } } + (10..100 step 10).map(Lines::volume) + (10..90 step 10).flatMap { listOf(Lines.window("driver", it), Lines.shade(it)) } +
            (1..8).map(Lines::ambientLevel) + listOf("желтый", "голубой", "синий", "зеленый", "красный", "фиолетовый", "розовый", "белый", "оранжевый").map(Lines::ambientColor) +
            (10..100 step 10).map(Lines::brightness) + (50..500 step 10).map(Lines::range) + (5..100).map(Lines::battery) + (-30..35).map(Lines::outside) + Lines.speed(0) + (20..26).map { Lines.tires(it / 10.0) }
        val main = (daily + body + refusals).map { it.say }
        // Связка: «Хорошо, закрываю окна. И включаю подогрев руля.»
        val pairs = (daily + body).flatMap { listOf("Хорошо, " + it.next, "И " + it.next) }
        val failed = listOf("trunk", "mirrors_fold", "doors_lock", "charge_port_open", "seat_memory", "window", "sunshade", "seat_heat", "climate_temp").map { "А " + Replies.failed(it) } + RuText.upper(Lines.PARK.next)
        (talk + main.take(daily.size) + rare.take(3) + main.drop(daily.size) + rare + pairs.take(2 * daily.size) + numbers.map { it.say } + (talk + rare).flatMap(::options) + (daily + body).flatMap { it.alone } + failed + pairs)
            .flatMap { RuText.sentences(RuText.forSpeech(it)) }.map { RuText.closed(it) }.distinct()
    }
}
