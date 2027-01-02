package ru.bz3x.assistant.voice

/**
 * Ответ на одну команду. [alone]: как он звучит, когда команда одна, первым стоит основной вариант. [next]: та же мысль
 * внутри общего ответа: «закрываю окна». [fact]: это показания, а не действие. [once]: внутри чужое имя или место,
 * такую запись незачем хранить вечно.
 */
class Reply(val alone: List<String>, val next: String, val fact: Boolean = false, val once: Boolean = false) {
    constructor(say: String) : this(listOf(say), RuText.lower(say.trim().trimEnd('.')))
    val say get() = alone[0]
}

/**
 * Все реплики Тоя о машине. Голос один: вежливо, по-человечески, коротко, на «вы», о себе в мужском роде. Отсюда их берёт
 * исполнитель, отсюда же [Phrases.CATALOG] знает, какие записи голоса готовить заранее. Слова подобраны так, чтобы ударение
 * было одно: его для офлайн-голоса задаёт android/tools/stress.txt, и тест не пропустит слово, которого там нет.
 */
object Lines {
    private fun does(next: String, vararg first: String) = Reply((first.toList() + "Хорошо, $next").distinct(), next)
    private fun fact(text: String, once: Boolean = false) = Reply(listOf(text), RuText.lower(text), fact = true, once = once)
    /** «Поставил на единицу», а не «на один». */
    private fun step(n: Int) = if (n == 1) "единицу" else n.toString()
    private fun sorry(next: String, tail: String = "") = Reply(listOf("Извините, $next$tail"), next)

    /** Включить или выключить: «Конечно, включаю подогрев руля», «Хорошо, выключаю подогрев руля». */
    fun power(on: Boolean, what: String) =
        if (on) does("включаю $what", "Конечно, включаю $what") else does("выключаю $what", "Хорошо, выключаю $what", "Конечно, выключаю $what")

    // ---------- климат ----------

    fun sync(on: Boolean) = if (on) does("делаю одну температуру для всех") else does("разделяю температуру водителя и пассажира")
    fun recirc(on: Boolean) = if (on) power(true, "рециркуляцию") else does("пускаю свежий воздух с улицы")
    fun temp(t: Double, passenger: Boolean): Reply {
        val n = (if (passenger) "пассажиру " else "") + RuText.degrees(t)
        return does("ставлю $n", "Сделал, поставил $n")
    }
    fun tempFloor(t: Double) = Reply(listOf("Меньше машина не умеет, поставил ${RuText.degrees(t)}"), "ставлю ${RuText.degrees(t)}, меньше машина не умеет")
    fun tempStep(up: Boolean, t: Double): Reply {
        val how = if (up) "теплее" else "прохладнее"
        return does("делаю $how, ${RuText.degrees(t)}", "Конечно, сделал $how, теперь ${RuText.degrees(t)}")
    }
    fun tempEdge(up: Boolean, t: Double) = Reply("${if (up) "Теплее" else "Прохладнее"} уже не получится, сейчас ${RuText.degrees(t)}")
    fun fan(n: Int) = does("ставлю обдув на ${step(n)}", "Сделал, поставил обдув на ${step(n)}")
    fun flow(to: String) = does(
        "направляю воздух " + when (to) {
            "face" -> "в лицо"
            "face_feet" -> "в лицо и к ногам"
            "feet" -> "к ногам"
            "feet_windshield" -> "к ногам и на лобовое стекло"
            else -> "на лобовое стекло"
        },
    )
    /** [what]: «подогрев» или «вентиляцию». Второй уровень это обычное «включи». */
    fun seat(what: String, zone: String, level: Int): Reply {
        val whole = what + when (zone) { "passenger" -> " сиденья пассажира"; "both" -> " передних сидений"; else -> " сиденья" }
        return when (level) {
            0 -> power(false, whole)
            SEAT_USUAL -> power(true, whole)
            else -> does("ставлю $whole на ${step(level)}", "Сделал, поставил $whole на ${step(level)}")
        }
    }

    // ---------- кузов ----------

    private fun pane(zone: String) = when (zone) {
        "passenger" -> "окно пассажира"
        "rear_left" -> "левое заднее окно"
        "rear_right" -> "правое заднее окно"
        "front" -> "передние окна"
        "rear" -> "задние окна"
        "all" -> "окна"
        else -> "окно"
    }
    private fun moves(what: String, percent: Int) = when {
        percent <= 0 -> does("закрываю $what", "Хорошо, сейчас закрою $what")
        percent >= 100 -> does("открываю $what", "Хорошо, сейчас открою $what")
        else -> does("ставлю $what на ${RuText.percent(percent)}")
    }
    fun window(zone: String, percent: Int) = moves(pane(zone), percent)
    fun shade(percent: Int) = moves("шторку", percent)
    fun shadeStop() = does("останавливаю шторку")
    fun trunk(what: String) = when (what) {
        "open" -> moves("багажник", 100)
        "close" -> moves("багажник", 0)
        else -> does("останавливаю багажник")
    }
    fun doors(lock: Boolean) = if (lock) does("закрываю двери", "Сделал, закрыл двери") else does("открываю двери", "Сделал, открыл двери")
    fun chargePort() = does("открываю лючок зарядки", "Хорошо, сейчас открою лючок зарядки")
    fun seatMemory(n: Int) = does("ставлю сиденье ${listOf("в первое", "во второе", "в третье")[(n - 1).coerceIn(0, 2)]} положение")
    fun mirrors(fold: Boolean) = if (fold) does("складываю зеркала", "Хорошо, сейчас сложу зеркала") else does("раскладываю зеркала", "Хорошо, сейчас разложу зеркала")

    // ---------- свет и экран ----------

    fun ambientLevel(n: Int) = does("ставлю подсветку на $n из 8", "Сделал, поставил подсветку на $n из 8")
    private val PAINT = mapOf(
        "желтый" to "жёлтой", "голубой" to "голубой", "синий" to "синей", "зеленый" to "зелёной", "красный" to "красной",
        "фиолетовый" to "фиолетовой", "розовый" to "розовой", "белый" to "белой", "оранжевый" to "оранжевой",
    )
    fun ambientColor(color: String) = does("делаю подсветку ${PAINT[color] ?: color}")
    fun headlights(mode: String) = when (mode) {
        "auto" -> does("перевожу фары в автоматический режим")
        "low" -> power(true, "ближний свет")
        "position" -> power(true, "габариты")
        else -> power(false, "фары")
    }
    fun brightness(percent: Int) = does("ставлю яркость экрана на ${RuText.percent(percent)}", "Сделал, поставил яркость экрана на ${RuText.percent(percent)}")
    fun brightnessStep(up: Boolean) = does(if (up) "делаю экран ярче" else "делаю экран темнее")
    fun screen(on: Boolean) = if (on) power(true, "экран") else does("гашу экран")

    // ---------- движение ----------

    fun driveMode(mode: String) = power(true, when (mode) { "eco" -> "экономичный режим"; "sport" -> "спортивный режим"; else -> "обычный режим" })
    fun regen(level: String) = when (level) {
        "off" -> power(false, "рекуперацию")
        "low" -> does("ставлю слабую рекуперацию")
        "medium" -> does("ставлю среднюю рекуперацию")
        else -> does("ставлю сильную рекуперацию")
    }
    fun holdSame(on: Boolean) = Reply(if (on) "Автоудержание уже включено" else "Автоудержание уже выключено")
    fun cameras(on: Boolean) = if (on) does("показываю камеры", "Конечно, показываю камеры") else does("убираю камеры")

    // ---------- музыка ----------

    fun media(what: String) = when (what) {
        "pause" -> does("ставлю на паузу")
        "next" -> does("включаю следующую")
        "prev" -> does("возвращаю предыдущую")
        else -> power(true, "музыку")
    }
    fun playing(what: String) = fact("Сейчас играет: $what", once = true)
    fun volume(percent: Int) = does("ставлю громкость на ${RuText.percent(percent)}", "Сделал, поставил громкость на ${RuText.percent(percent)}")
    fun volumeStep(up: Boolean) = if (up) does("делаю громче", "Хорошо, делаю погромче") else does("делаю тише", "Хорошо, делаю потише")
    fun volumeEdge(up: Boolean) = Reply(if (up) "Громче уже не получится" else "Тише уже не получится")
    fun mute(on: Boolean) = if (on) power(false, "звук") else does("возвращаю звук")

    // ---------- приложения ----------

    fun navigate(where: String) = Reply(listOf("Хорошо, ищу в навигаторе: $where"), "ищу в навигаторе: $where", once = true)
    fun open(app: String) = Reply(listOf("Хорошо, открываю $app"), "открываю $app", once = true)
    fun noApp(app: String) = Reply(listOf("Извините, не нашёл приложение $app"), "не нашёл приложение $app", once = true)
    fun calling(name: String) = Reply(listOf("Хорошо, звоню: $name. Скажите «отмена», если передумали"), "звоню: $name. Скажите «отмена», если передумали", once = true)
    fun noContact(name: String) = Reply(listOf("Извините, не нашёл в контактах: $name"), "не нашёл в контактах: $name", once = true)
    fun radioSame(on: Boolean) = Reply(if (on) "Блютуз уже включён" else "Блютуз уже выключен")
    fun panel(what: String) = Reply("Сам переключить $what не могу, но открыл его настройки")
    fun byHand(what: String) = Reply("Переключите $what рукой, мне машина его не даёт")

    // ---------- показания ----------

    /** Запас хода больше сотни до десятков: точность до километра у прогноза мнимая. */
    fun roundRange(km: Int) = if (km > 100) Math.round(km / 10.0).toInt() * 10 else km
    fun range(km: Int) = fact("Заряда хватит примерно на ${RuText.km(roundRange(km))}")
    fun battery(percent: Int) = fact("Батарея заряжена на ${RuText.percent(percent)}")
    fun batteryAndRange(percent: Int?, km: Int?) = listOfNotNull(percent?.let(::battery), km?.let(::range)).map { it.say }.joinToString(". ").ifEmpty { null }?.let { fact(it) }
    fun speed(kmh: Int) = if (kmh <= 0) fact("Сейчас мы стоим на месте") else fact("Сейчас едем $kmh км/ч", once = true)
    fun odometer(km: Int) = fact("Машина проехала ${RuText.km(km)}", once = true)
    fun outside(t: Int) = fact("На улице сейчас ${RuText.deg(t)}")
    fun tires(bar: Double) = fact("Во всех шинах примерно ${RuText.tenth(bar)} бара")
    fun tires(wheels: List<Pair<String, Double>>) = fact("Давление в шинах разное: " + wheels.joinToString(", ") { "${it.first} ${RuText.tenth(it.second)}" }, once = true)
    fun unseen(what: String) = sorry("машина сейчас не показывает $what")

    // ---------- отказы ----------

    val PARK = Reply(listOf("Извините, на ходу нельзя. Остановитесь, и я сделаю"), "на ходу нельзя, сначала остановитесь")
    val NO_SPEED = Reply("Не вижу скорость машины, поэтому не рискну")
    val CANT = sorry("такого я не умею")
    val LATE = sorry("машина не ответила вовремя", ". Попробуйте ещё раз")
    val NO_LINK = sorry("связь с машиной пропала", ". Попробуйте ещё раз")
    val NO_SUCH = sorry("в этой машине такого нет")
    val DENIED = sorry("машина не дала мне доступ")
    val REFUSED = sorry("машина не приняла команду", ". Попробуйте ещё раз")
    val UNPROVED = Reply("Команду отправил, но машина её не подтвердила")
    val NO_VOLUME = Reply("Громкость машина мне не отдаёт, попробуйте на руле")
    val NO_FAN = Reply("Не вижу, как сейчас дует. Назовите число от одного до семи")
    val NO_TEMP = Reply("Не вижу, сколько сейчас градусов. Назовите число")
    val NO_BRIGHTNESS = Reply("Не вижу, какая сейчас яркость. Назовите процент")
    val NO_HOLD = Reply("Не вижу, включено ли автоудержание. Нажмите кнопку сами, пожалуйста")
    val NO_COLOR = sorry("такого цвета в машине нет")
    val SHADE_BLIND = Reply("Не вижу положение шторки. Могу открыть её, закрыть или остановить")
    val SHADE_THERE = Reply("Шторка уже в этом положении")
    val CAMERAS_SAME = Reply("Камеры уже на экране, или машина их сейчас не даёт")
    val CAMERAS_GONE = Reply("Камеры уже убраны")
    val PLAYER_SILENT = Reply("Плеер не говорит, что сейчас играет")
    val NO_HOME = Reply("Пока не знаю, где ваш дом. Скажите: мой дом, и адрес")
    val NO_WORK = Reply("Пока не знаю, где ваша работа. Скажите: моя работа, и адрес")
    val NO_NAVIGATOR = Reply("Не нашёл навигатор. Поставьте Яндекс Навигатор или 2ГИС")
    val NO_CONTACTS = sorry("нет доступа к контактам")
    val CONTACTS_BROKEN = sorry("контакты не читаются")
    val MAY_NOT_CALL = sorry("мне не разрешили звонить")
    val NO_PHONE = sorry("в машине нет телефона")
    val NO_BLUETOOTH = sorry("в машине нет Bluetooth")

    const val SEAT_USUAL = 2 // «включи подогрев» без числа, см. OfflineCommandRouter
}
