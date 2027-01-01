package ru.bz3x.assistant.voice

import ru.bz3x.assistant.car.CarAction
import java.util.Calendar

/** Куда идёт фраза. */
sealed class Route {
    /** Выполнить на месте, без сети. */
    class Local(val actions: List<CarAction>) : Route()
    /** Ответ без машины и без сети. */
    class Say(val text: String) : Route()
    object Cancel : Route()
    object TurnOff : Route()
    object Repeat : Route()
    class Profile(val field: String, val value: String) : Route()
    /** В облако. [local]: что выполнить, если связи нет, а команда внутри фразы ясна. */
    class Cloud(val why: String, val local: List<CarAction>) : Route()
    /** Распознано слишком мало: решает облако по звуку или просьба повторить. */
    object Junk : Route()
}

/**
 * Команды машины без интернета. Фраза приводится к простому виду, делится на части («закрой окна и включи
 * климат», «закрой окна, сделай 22»), каждая часть сверяется с разборщиками по порядку. Часть, которую понять не удалось, условие
 * («если», «когда») и вопросы о мире уходят в облако: угадывать запрещено.
 */
object OfflineCommandRouter {
    private class Say(val text: String) : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    /** Часть фразы: слова и удобные проверки по началу слова. */
    private class Part(val text: String, val raw: String) {
        val words = text.split(' ').filter { it.isNotEmpty() }
        val num = RuText.number(text)
        fun w(vararg stems: String) = words.any { x -> stems.any { s -> if (s.startsWith("=")) x == s.substring(1) else x.startsWith(s) } }
        fun re(r: Regex) = r.containsMatchIn(text)

        val off = w("выключ", "отключ", "выруб", "погас", "потуш", "туши", "гаси", "убери", "убрать", "деактив", "=стоп", "прекрат", "хватит", "сними", "=офф")
        val on = !off && w("включ", "вруб", "запуст", "запусти", "актив", "зажг", "зажеч", "сдела", "постав", "дай", "подай", "нужн", "хочу", "покаж", "вруби", "=он", "установ", "выстав")
        val open = w("откро", "открыв", "открыт", "приоткр", "распахн", "опуст", "отвор", "разблок", "отопри", "отпер", "отпир")
        val close = w("закро", "закрыв", "закрыт", "прикр", "захлоп", "запри", "запер", "запир", "заблок", "подним", "поднят")
        val more = w("больше", "выше", "сильн", "посильн", "прибав", "добав", "увелич", "быстр", "побыстр", "подним", "повыс", "ярче", "поярч", "громч", "погромч", "=плюс")
        val less = w("меньше", "ниже", "слаб", "послаб", "убав", "уменьш", "сниз", "медлен", "помедлен", "темн", "потемн", "тускл", "тиш", "потиш", "=минус", "опуст")
        val most = w("максим", "полную", "полностью", "наибольш", "=100")
        val least = w("миним", "наимень", "чуть", "слегка", "немног")
        // Короткая фраза без глагола: «кондиционер», «подогрев руля» значат «включи».
        val bare = words.size <= 3 && !open && !close && !more && !less
    }

    private val FILLER = setOf(
        "пожалуйста", "слушай", "давай", "давайка", "ка", "ну", "а", "можешь", "сможешь", "можно", "мне", "нам", "быстро", "быстренько",
        "будь", "добр", "добра", "плиз", "тогда", "короче", "так", "вот", "эй", "еще", "уже", "просто", "прошу", "друг", "дружище",
        "снова", "опять", "обратно", "сейчас", "вообще", "тут", "там", "э", "эм", "мм", "ммм", "ээ", "сразу", "ты", "же", "бы", "не", "могла", "мог",
    )
    private val CONDITION = Regex("(^| )(если|когда|пока|чтобы|чтоб|после|перед|через|каждый|каждую|потому|иначе|кроме|вместо|напомни)( |$)")
    private val QUESTION = Regex("^(?:(?:с|на|в|во|о|об|до|по|у|за|от|из|к) )?(кто|что|где|когда|почему|зачем|отчего|какой|какая|какое|какие|каков|сколько|как|чем|чей|расскажи|объясни|посоветуй|подскажи|скажи|переведи|посчитай|найди|узнай|погугли|правда|есть ли|будет ли|стоит ли)( |$)")
    // «и ноги», «и пассажиру», «и руля»: продолжение той же команды, а не новая.
    private val TAIL = Regex("^(в |на |за )?(водител[а-я]*|пассажир[а-я]*|лиц[оа]|ног[иа]|стекл[оа]|лобов[а-я]*|перед[а-я]*|задн[а-я]*|сзади|спереди|лев[а-я]*|прав[а-я]*|пол|рул[а-я]*|сиден[а-я]*|кресл[а-я]*)( (окн[а-я]*|стекл[а-я]*|сиден[а-я]*))?$")

    /** [raw]: текст распознавания без обращения. [now]: часы магнитолы, нужны только для «который час». */
    fun route(raw: String, now: Calendar = Calendar.getInstance()): Route {
        val stripped = WakeWord.strip(raw)
        val text = RuText.norm(stripped)
        if (text.count { it.isLetter() } < 2) return Route.Junk
        talk(text, stripped, now)?.let { return it }

        if (weather(text)) {
            // Погода всегда из облака; без связи про «сейчас» честно отвечает датчик за бортом.
            val today = Regex("градус|температур|холодн|тепло|жарко").containsMatchIn(text) && !Regex("завтра|будет|вечер|ноч|утр|недел|выходн").containsMatchIn(text)
            return Route.Cloud("погода", if (today) one("car_status", text = "outside") else emptyList())
        }

        val condition = CONDITION.containsMatchIn(text)
        val plan = try { best(text, stripped) } catch (s: Say) { return Route.Say(s.text) }
        if (plan.actions.isEmpty()) {
            val meaningful = text.split(' ').count { it !in FILLER && it.length > 1 }
            return if (meaningful == 0) Route.Junk else Route.Cloud(if (QUESTION.containsMatchIn(text)) "вопрос" else "не команда", emptyList())
        }
        return when {
            condition -> Route.Cloud("условие", emptyList())
            plan.failed -> Route.Cloud("понял не всё", emptyList())
            plan.strange >= 2 -> Route.Cloud("лишние слова", plan.actions)
            else -> Route.Local(plan.actions)
        }
    }

    // ---------- погода ----------

    private val SKY = Regex("(^| )(погод|прогноз|дожд|снег|снеж|гроз|осадк|гололед|туман|метел|ливень|ливн|мороз|влажност|ветр[аоуе]м?( |$)|какой ветер|ветер (сегодня|завтра|сильн))")
    private val AIR_TALK = Regex("градус|температур|холод|тепл|жар|прохлад|душн")
    private val OUTDOORS = Regex("(^| )(на улице|снаружи|в городе|завтра|послезавтра|вечером|ночью|утром|днем|на выходных|на неделе)( |$)")
    private val CAR_TALK = Regex("за бортом|забортн|салон|климат|печк|кондиц|кондей|кондиш|обдув|вентилят|стекл|окн|окон|сиден|руль|руля|подогр|обогр|машин|воздух с улиц|шторк|двер|багажн|свет|фар")

    /** «Какая температура на улице», «будет ли дождь», «завтра теплее?»: вопрос о погоде, климат не трогать. */
    private fun weather(t: String) = !CAR_TALK.containsMatchIn(t) && (SKY.containsMatchIn(t) || AIR_TALK.containsMatchIn(t) && OUTDOORS.containsMatchIn(t))

    // ---------- выбор деления ----------

    private class Plan(val actions: List<CarAction>, val failed: Boolean, val strange: Int)

    private fun plan(parts: List<Part>): Plan {
        val found = ArrayList<CarAction>()
        var failed = false
        var strange = 0
        for (p in parts) {
            val a = command(p)
            if (a == null) failed = true
            else {
                found += a
                if (a.none { it.name in FREE }) strange += p.words.count { !known(it) }
            }
        }
        return Plan(found, failed, strange)
    }

    private const val VERBS = "включи|выключи|выруби|вруби|отключи|сделай|поставь|установи|открой|закрой|приоткрой|прикрой|подними|опусти|прибавь|убавь|добавь|уменьши|увеличь|" +
        "сложи|разложи|покажи|убери|погаси|зажги|запусти|останови|заблокируй|разблокируй|подогрей|согрей|очисти|проветри|позвони|поехали"
    private val BEFORE_VERB = Regex("(?:\\s*[,;.]\\s*|\\s+)(?:(?:и|а|но)\\s+)?(?:(?:ещ[её]|потом|затем|также|заодно)\\s+)?(?=(?:$VERBS)(?![а-яё]))", RegexOption.IGNORE_CASE)
    private val COMMA = Regex("\\s*[,;](?!\\d)\\s*(?:(?:а|и)\\s+)?(?:(?:ещ[её]|также|потом)\\s+)?")

    /**
     * Фразу делят по-разному: по «и», перед каждым глаголом, по запятым. Берётся деление, где понята каждая часть и
     * команд больше, чем при простом. Одинаковые команды («теплее, мне холодно») не складываются.
     */
    private fun best(text: String, raw: String): Plan {
        var stop: Say? = null
        val plain = try { plan(split(text, raw)) } catch (s: Say) { stop = s; null }
        val byVerb = BEFORE_VERB.split(raw.trim()).filter { it.isNotBlank() }
        fun commas(s: String) = if (TRIP.containsMatchIn(RuText.norm(s))) s else COMMA.replace(s, " и ")
        var top = plain?.takeIf { !it.failed }
        for (pieces in listOf(byVerb, listOf(commas(raw)), byVerb.map(::commas))) {
            val parts = pieces.flatMap { split(RuText.norm(it), it) }
            if (parts.size < 2) continue
            val p = try { plan(parts) } catch (_: Say) { continue }
            if (p.failed || p.actions.size <= (top?.actions?.size ?: 1) || p.actions.distinctBy { it.name to it.zone }.size < p.actions.size) continue
            top = p
        }
        return top ?: plain ?: throw stop!!
    }

    // ---------- деление на части ----------

    private val TRIP = Regex("^(поехали|поедем|едем|маршрут|веди|проложи|построй|позвони|набери|отвези|довези) ?")

    private fun split(text: String, raw: String): List<Part> {
        // Свободный текст (адрес, имя) не делится: «поехали на Мира и Ленина».
        if (TRIP.containsMatchIn(text)) return listOf(Part(text, raw))
        val bits = text.replace(Regex(" (а также|а потом|а затем|а еще|и еще|еще и|затем|потом|плюс) "), " и ").split(" и ").map { it.trim() }.filter { it.isNotEmpty() }
        val joined = ArrayList<String>()
        for (b in bits) if (joined.isNotEmpty() && TAIL.matches(b)) joined[joined.size - 1] += " и $b" else joined += b
        var verb = ""
        return joined.map { b ->
            val first = b.substringBefore(' ')
            val p = Part(b, raw)
            // «включи климат и подогрев руля»: глагол относится и ко второй части.
            if (p.on || p.off || p.open || p.close || p.more || p.less) { verb = first; p }
            else if (verb.isNotEmpty()) Part("$verb $b", raw) else p
        }
    }

    // ---------- разговор без машины ----------

    private val CANCEL = Regex("^(отмена|отмени|отменить|отбой|стоп|хватит|замолчи|молчи|помолчи|тихо|заткнись|не надо|не нужно|забудь|ничего|все|все спасибо|проехали|нет|закройся|отстань)$")
    private val OFF = Regex("^(выключись|отключись|выключайся|отключайся|усни|спать|иди спать)$")
    private val REPEAT = Regex("^(повтори|повтори еще раз|еще раз|что ты сказал|не расслышал|не понял)$")

    private fun talk(t: String, raw: String, now: Calendar): Route? {
        val s = t.split(' ').filter { it !in setOf("пожалуйста", "ну", "а", "слушай", "той", "так", "давай") }.joinToString(" ")
        if (CANCEL.matches(s)) return Route.Cancel
        if (OFF.matches(s)) return Route.TurnOff
        if (REPEAT.matches(s)) return Route.Repeat
        if (Regex("^(не|ничего не) (трогай|включай|выключай|открывай|закрывай|делай|звони|меняй)").containsMatchIn(s)) return Route.Cancel
        if (Regex("^(который( сейчас)? час|сколько( сейчас)? врем[а-я]+|(скажи |подскажи )?врем[а-я]+( сейчас)?|какое( сейчас)? время)$").matches(s))
            return Route.Say("%d:%02d".format(now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE)))
        if (Regex("^(какой|какое|что)( сейчас| сегодня)* (день|число|дата|день недели)( недели)?( сегодня| сейчас)*$").matches(s) || s == "какая сегодня дата")
            return Route.Say("${DAYS[now.get(Calendar.DAY_OF_WEEK) - 1]}, ${now.get(Calendar.DAY_OF_MONTH)} ${MONTHS[now.get(Calendar.MONTH)]}")
        if (Regex("^(спасибо|благодарю|спасибо большое|молодец|красавчик|хорош|умница)$").matches(s)) return Route.Say("Пожалуйста")
        if (Regex("^(привет|здравствуй|здравствуйте|доброе утро|добрый день|добрый вечер|здорово)$").matches(s)) return Route.Say("Привет")
        if (Regex("^(что ты умеешь|что умеешь|что ты можешь|помощь|справка|кто ты|как тебя зовут)$").matches(s))
            return Route.Say("Я Той. Управляю климатом, окнами, светом, сиденьями и музыкой, а с интернетом отвечаю на вопросы")
        return profile(t, raw)
    }

    private fun profile(t: String, raw: String): Route? {
        for ((re, field) in PROFILE) {
            val m = re.find(raw.trim()) ?: continue
            val v = m.groupValues[1].trim().trimEnd('.', '!')
            if (v.length >= 3) return Route.Profile(field, v)
        }
        if (Regex("(веди|вести|навигатор|маршрут).*(через|в) (2 ?гис|2 gis|два гис|дубль ?гис)").containsMatchIn(t)) return Route.Profile("navigator", "2gis")
        if (Regex("(веди|вести|навигатор|маршрут).*(через|в) яндекс").containsMatchIn(t)) return Route.Profile("navigator", "yandex")
        return null
    }

    private val PROFILE = listOf(
        Regex("^(?:запомни[,:]? )?(?:мой дом|адрес дома|мой домашний адрес)(?: это| находится)?[ ,:—-]+(.+)$", RegexOption.IGNORE_CASE) to "home",
        Regex("^(?:запомни[,:]? )?(?:моя работа|адрес работы|мой рабочий адрес)(?: это| находится)?[ ,:—-]+(.+)$", RegexOption.IGNORE_CASE) to "work",
    )
    private val DAYS = listOf("Воскресенье", "Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота")
    private val MONTHS = listOf("января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря")

    // ---------- команды ----------

    private val PARSERS: List<(Part) -> List<CarAction>?> = listOf(
        this::trip, this::status, this::screen, this::bodyHeat, this::defrost, this::seats, this::shade, this::chargePort,
        this::trunk, this::windows, this::locks, this::mirrors, this::cameras, this::charger, this::drive, this::lights,
        this::air, this::temperature, this::climate, this::sound, this::player, this::links, this::apps,
    )

    private fun command(p: Part): List<CarAction>? = PARSERS.firstNotNullOfOrNull { it(p) }

    private fun one(name: String, value: Double? = null, on: Boolean? = null, zone: String = "", text: String = "") =
        listOf(CarAction(name, value, on, zone, text))

    /** Вкл/выкл: явный глагол или короткая фраза без глагола. null: намерение неясно. */
    private fun toggle(p: Part, name: String): List<CarAction>? = when {
        p.off -> one(name, on = false)
        p.on || p.bare -> one(name, on = true)
        else -> null
    }

    private fun front(p: Part): String {
        val d = p.w("водител", "мое", "моего", "моем", "левое", "левого", "левом")
        val pas = p.w("пассажир", "правое", "правого", "правом", "жене", "жены")
        return when {
            p.w("оба", "обоих", "обе", "обеим", "всем", "всех", "=все") || (d && pas) -> "both"
            pas -> "passenger"
            d -> "driver"
            else -> ""
        }
    }

    // Навигатор и звонки стоят первыми: дальше идёт свободный текст с любыми словами.
    private val GO = Regex("^(?:(?:давай|ну|а)[ ,]+)*(?:поехали|поедем|едем|поехать|маршрут|проложи(?: маршрут)?|построй(?: маршрут)?|веди(?: меня)?|отвези(?: меня)?|довези(?: меня)?|навигатор)[ ,]*(?:маршрут )?(?:до |на |в |к |домой)?(.*)$", RegexOption.IGNORE_CASE)
    private val CALL = Regex("^(?:(?:давай|ну|а)[ ,]+)*(?:позвони|набери|звони|вызови|сделай звонок)[ ,]+(?:пожалуйста[ ,]+)?(.+)$", RegexOption.IGNORE_CASE)
    private val NEAR = Regex("(?:найди|покажи|где)(?: мне| тут| здесь)?(?: ближайш[а-я]+| рядом| есть| поблизости)* (заправк[а-я]+|зарядк[а-я]+|зарядн[а-я]+ станци[а-я]+|кафе|аптек[а-я]+|парковк[а-я]+|мойк[а-я]+|шиномонтаж[а-я]*|магазин[а-я]*|больниц[а-я]+|банкомат[а-я]*|гостиниц[а-я]+|автосервис[а-я]*)")

    private fun trip(p: Part): List<CarAction>? {
        val raw = p.raw.trim().trimEnd('.', '!', '?')
        if (Regex("^(поехали |едем |поедем |давай |веди )?(домой|на работу)$").matches(p.text))
            return one("navigate", text = if (p.text.endsWith("домой")) "дом" else "работа")
        CALL.find(raw)?.let { m -> if (!p.w("такси", "эвакуатор", "скорую", "полици")) return one("call", text = m.groupValues[1].trim()) }
        NEAR.find(p.text)?.let { return one("navigate", text = it.groupValues[1]) }
        val m = GO.find(raw) ?: return null
        val where = m.groupValues[1].trim()
        return when {
            p.text.contains("домой") -> one("navigate", text = "дом")
            Regex("^работу$", RegexOption.IGNORE_CASE).matches(where) -> one("navigate", text = "работа")
            where.length >= 2 -> one("navigate", text = where)
            p.w("навигатор") -> one("open_app", text = "навигатор")
            p.w("маршрут") -> throw Say("Куда едем?")
            else -> null
        }
    }

    private fun status(p: Part): List<CarAction>? {
        val ask = p.re(QUESTION) || p.w("покаж", "провер", "осталось") || p.words.size <= 3
        fun s(what: String) = one("car_status", text = what)
        return when {
            p.on && !p.w("покаж") || p.off -> null
            p.re(Regex("запас ход|(сколько|много|далеко).*(проед|хватит|километр)|на сколько хватит")) && !p.w("до", "между") -> s("range")
            p.w("давлени") && ask || p.w("шин", "колес") && ask && !p.w("шиномонт") -> s("tires")
            p.w("пробег", "одометр") && ask -> s("odometer")
            p.w("скорост") && ask && !p.w("вентилятор", "обдув", "ветр", "свет", "звук", "интернет", "максим") -> s("speed")
            p.re(Regex("(заряд|батаре|аккумулятор)")) && ask && !p.w("беспровод", "телефон", "станци", "=до", "врем", "порт", "лючок", "разъем") && !p.open && !p.close -> s("battery")
            p.re(Regex("за бортом|забортн")) && !p.w("завтра", "будет") && p.num == null -> s("outside")
            p.re(Regex("^(состояни[ея] машины|статус машины|как машина|что с машиной)$")) -> s("all")
            else -> null
        }
    }

    private fun screen(p: Part): List<CarAction>? {
        val it = p.w("экран", "диспле", "монитор", "яркост")
        if (p.w("подсвет", "амбиент", "атмосфер")) return null
        if (!it) return when {
            p.re(Regex("^(сделай )?(ярче|поярче|темнее|потемнее)$")) -> one("screen_brightness_step", if (p.w("ярч", "поярч")) 20.0 else -20.0)
            else -> null
        }
        val n = p.num
        return when {
            n != null && n in 0.0..100.0 -> one("screen_brightness", n)
            n != null -> throw Say("Яркость от нуля до ста процентов")
            p.most -> one("screen_brightness", 100.0)
            p.least && !p.more && !p.less -> one("screen_brightness", 5.0)
            p.w("половин") -> one("screen_brightness", 50.0)
            p.more || p.w("ярч") -> one("screen_brightness_step", 20.0)
            p.less -> one("screen_brightness_step", -20.0)
            p.w("яркост") -> null
            p.off -> one("screen_power", on = false)
            p.on -> one("screen_power", on = true)
            else -> null
        }
    }

    private val HEAT = arrayOf("подогр", "обогр", "грей", "нагре", "погре", "согре", "прогре", "греть", "грет", "тепл")

    /** Подогрев сиденья и руля одной фразой: «подогрев сиденья и руля». */
    private fun bodyHeat(p: Part): List<CarAction>? {
        if (!p.w("руль", "руля", "рулю", "рулев", "баранк")) return null
        if (!p.w(*HEAT)) return null
        val on = !p.off
        val wheel = CarAction("wheel_heat", on = on)
        return if (p.w("сиден", "кресл")) seats(p)?.plus(wheel) else listOf(wheel)
    }

    private fun defrost(p: Part): List<CarAction>? {
        val mirrors = p.w("зеркал") && p.w(*HEAT)
        val glass = p.w("стекл", "стекол", "лобов", "окн")
        val rear = mirrors || (p.w("задн") && glass && (p.w(*HEAT) || p.w("обду", "запот")))
        val front = !rear && ((p.w("лобов") && (p.w(*HEAT) || p.w("обду", "дуй", "подуй", "запот") || p.on || p.off) && !p.w("ног")) ||
            (glass && p.w("запот", "обдув", "обдуй", "отпот", "антизапот", "размороз")) || (p.w(*HEAT) && glass))
        return when {
            rear -> one("climate_defrost_rear", on = !p.off)
            front -> one("climate_defrost_front", on = !p.off)
            else -> null
        }
    }

    private fun seats(p: Part): List<CarAction>? {
        val seat = p.w("сиден", "кресл", "попу", "попа", "спину", "пятую")
        if (p.w("памят", "позици", "положени", "посадк") || (p.w("сиден", "кресл") && p.w("номер"))) {
            if (p.w("запомн", "сохран", "запиш")) throw Say("Запоминаю сиденье только кнопкой на двери")
            val n = p.num?.toInt() ?: RuText.ordinal(p.text) ?: return if (p.w("посадк", "памят") || seat) throw Say("Какое положение: один, два или три?") else null
            return if (n in 1..3) one("seat_memory", n.toDouble()) else throw Say("Положений три: один, два и три")
        }
        val vent = seat && p.w("вентил", "обду", "продув", "охлад", "провет", "дуй", "остуд")
        val heat = !vent && (p.w("подогр") || seat && p.w(*HEAT))
        if (!vent && !heat) return null
        if (p.w("задн", "сзади")) throw Say("Задними сиденьями управлять не могу")
        // Число после «на» или «уровень»; двойка при простом «включи».
        val n = p.num
        val level = when {
            p.off -> 0.0
            n != null -> if (n in 0.0..3.0) n else throw Say("Уровни от одного до трёх")
            p.most || p.w("сильн", "посильн") -> 3.0
            p.least || p.w("слаб", "послаб") -> 1.0
            p.w("средн") -> 2.0
            p.on || p.bare || p.w(*HEAT) || vent -> SEAT_USUAL
            else -> return null
        }
        return one(if (vent) "seat_vent" else "seat_heat", level, zone = front(p).ifEmpty { "driver" })
    }

    /** Насколько открыть, %. null: во фразе нет ни глагола, ни доли. */
    private fun share(p: Part): Double? {
        val half = p.w("половин", "наполовину", "середин")
        val n = p.num
        return when {
            n != null && p.close && !p.w("подним") && n in 1.0..99.0 -> 100 - n
            n != null && n in 0.0..100.0 -> n
            n != null -> throw Say("Могу от нуля до ста процентов")
            half -> 50.0
            p.w("треть") -> 33.0
            p.w("четверть") -> 25.0
            p.w("приоткр", "щел") || (p.open && p.least) -> 15.0
            p.w("прикр") -> 15.0
            p.close -> 0.0
            p.open -> 100.0
            p.w("провет") -> 15.0
            else -> null
        }
    }

    private fun shade(p: Part): List<CarAction>? {
        if (!p.w("шторк", "штор", "крыш", "=люк", "=люка", "панорам")) return null
        if (p.w("=стоп", "останов", "хватит")) return one("sunshade_stop")
        return share(p)?.let { one("sunshade", it) }
    }

    private fun chargePort(p: Part): List<CarAction>? {
        if (!(p.w("лючок", "лючк") || p.w("порт", "разъем", "гнезд") && p.w("заряд"))) return null
        return when {
            p.open -> one("charge_port_open")
            p.close -> throw Say("Лючок закрывается рукой")
            else -> null
        }
    }

    private fun trunk(p: Part): List<CarAction>? {
        if (!(p.w("багажн") || p.re(Regex("(5|пят[а-я]+|задн[а-я]+) двер")))) return null
        return when {
            p.w("=стоп", "останов") -> one("trunk", text = "stop")
            p.open -> one("trunk", text = "open")
            p.close || p.w("опуст") -> one("trunk", text = "close")
            else -> null
        }
    }

    private fun windows(p: Part): List<CarAction>? {
        val many = p.w("окна", "окон", "окнам", "стекла", "форточки")
        if (!(many || p.w("окно", "окошк", "окну", "стекло", "форточк") || p.w("провет") && !p.w("сиден"))) return null
        val v = share(p) ?: return null
        val rear = p.w("задн", "сзади")
        val left = p.w("лев")
        val right = p.w("прав")
        val zone = when {
            p.w("=все", "всех", "провет") -> "all"
            rear && left -> "rear_left"
            rear && right -> "rear_right"
            rear -> "rear"
            p.w("пассажир") && p.w("водител") -> "front"
            p.w("пассажир") || right -> "passenger"
            p.w("водител", "=мое", "=моё") || left -> "driver"
            p.w("передн", "спереди") -> "front"
            many -> "all"
            else -> "driver"
        }
        return one("window", v, zone = zone)
    }

    private fun locks(p: Part): List<CarAction>? {
        if (!p.w("двер", "замк", "замок", "машин", "центральн")) return null
        return when {
            p.open -> one("doors_lock", on = false)
            p.close -> one("doors_lock", on = true)
            else -> null
        }
    }

    private fun mirrors(p: Part): List<CarAction>? {
        if (p.w("антиблик") || p.w("зеркал") && p.w("затемн", "ослепл", "слепит")) return toggle(p, "mirrors_antiglare") ?: one("mirrors_antiglare", on = true)
        if (!p.w("зеркал")) return null
        return when {
            p.w("разлож", "раскр", "разверн", "расправ") || p.open -> one("mirrors_fold", on = false)
            p.w("слож", "сверн", "складыв", "прижм", "убери") || p.close -> one("mirrors_fold", on = true)
            else -> null
        }
    }

    private fun cameras(p: Part): List<CarAction>? {
        if (!(p.w("камер") || p.re(Regex("(^| )360( |$)|кругов[а-я]+ обзор|вид сверху")))) return null
        return when {
            p.off || p.close -> one("cameras_360", on = false)
            p.on || p.open || p.bare -> one("cameras_360", on = true)
            else -> null
        }
    }

    private fun charger(p: Part): List<CarAction>? =
        if (p.w("беспровод") || p.w("заряд") && p.w("телефон")) toggle(p, "wireless_charge") else null

    private fun drive(p: Part): List<CarAction>? {
        if (p.re(Regex("авто ?(холд|хольд|удерж)|auto ?hold|автохолд|автохольд|удержани|холд"))) return toggle(p, "auto_hold")
        if (p.w("рекупер") || p.re(Regex("торможени[а-я]+ (двигател|мотор)"))) {
            val n = p.num?.toInt()
            val t = when {
                p.off -> "off"
                n == 1 || p.least || p.w("слаб", "низк") || p.less -> "low"
                n == 2 || p.w("средн", "стандарт", "обычн", "нормальн") -> "medium"
                n == 3 || p.most || p.w("высок") || p.more -> "high"
                p.on -> "medium"
                else -> return null
            }
            return one("regen", text = t)
        }
        if (!(p.w("режим") || p.on || p.words.size <= 2)) return null
        val t = when {
            p.w("климат", "печк", "кондиц", "сиден") -> return null
            p.w("эко", "экономичн", "экологич") -> "eco"
            p.w("спорт") && !p.w("новост", "радио") -> "sport"
            p.w("комфорт") || p.w("режим") && p.w("обычн", "нормальн", "стандарт") -> "comfort"
            else -> return null
        }
        return one("drive_mode", text = t)
    }

    private val COLORS = linkedMapOf(
        "красн" to "красный", "син" to "синий", "голуб" to "голубой", "бирюз" to "голубой", "зелен" to "зеленый", "желт" to "желтый",
        "фиолет" to "фиолетовый", "сирен" to "фиолетовый", "розов" to "розовый", "бел" to "белый", "оранж" to "оранжевый",
    )

    private fun lights(p: Part): List<CarAction>? {
        if (p.w("фар", "ближн", "габарит", "дальн")) {
            return when {
                p.w("дальн") -> throw Say("Дальний свет включается рычагом")
                p.off -> one("headlights", text = "off")
                p.w("авто") -> one("headlights", text = "auto")
                p.w("габарит") -> one("headlights", text = "position")
                p.on || p.bare -> one("headlights", text = "low")
                else -> null
            }
        }
        if (p.w("подсвет", "амбиент", "эмбиент", "атмосфер")) {
            val color = p.words.firstNotNullOfOrNull { x -> COLORS.entries.firstOrNull { x.startsWith(it.key) }?.value }
            val n = p.num
            return when {
                p.off -> one("ambient", on = false)
                color != null -> one("ambient_color", text = color)
                n != null && n in 0.0..100.0 -> one("ambient_level", n)
                p.most || p.w("ярч", "поярч") -> one("ambient_level", 100.0)
                p.least || p.less -> one("ambient_level", 25.0)
                p.on || p.bare -> one("ambient", on = true)
                else -> null
            }
        }
        if (p.w("=свет", "=света", "плафон", "лампочк", "освещени")) return toggle(p, "cabin_light")
        return null
    }

    private val FLOW_WORD = arrayOf("дуй", "дуть", "дует", "подуй", "обдув", "поток", "направ", "воздух", "ветер")

    private fun air(p: Part): List<CarAction>? {
        if (p.w("рециркул", "циркул") || p.w("внутренн") && p.w("воздух")) return toggle(p, "climate_recirc")
        if (p.w("воздух") && p.w("свеж", "улиц", "наружн", "забор")) return one("climate_recirc", on = p.close || p.off || p.w("перекр"))
        if (p.w("иониз")) return toggle(p, "climate_ion")
        if (p.w("очист", "очищ") && p.w("воздух", "салон") || p.w("очистител") || p.re(Regex("(пм|pm) ?2"))) return toggle(p, "climate_purify")
        if (!p.off && p.w(*FLOW_WORD)) {
            val face = p.w("лиц")
            val feet = p.w("ног")
            val glass = p.w("стекл", "лобов")
            val t = when {
                face && feet -> "face_feet"
                feet && glass -> "feet_windshield"
                face -> "face"
                feet -> "feet"
                glass -> "windshield"
                else -> ""
            }
            if (t.isNotEmpty()) return one("climate_flow", text = t)
        }
        if (p.w("вентилят", "обдув", "оборот") || p.w(*FLOW_WORD) && (p.more || p.less || p.most)) {
            val n = p.num
            return when {
                n != null -> if (n in 1.0..7.0) one("climate_fan", n) else if (n == 0.0) one("climate_power", on = false) else throw Say("Вентилятор от одного до семи")
                p.off -> one("climate_power", on = false)
                p.most -> one("climate_fan", 7.0)
                p.less -> one("climate_fan_step", -1.0)
                p.more -> one("climate_fan_step", 1.0)
                p.least -> one("climate_fan", 1.0)
                p.on || p.bare -> one("climate_power", on = true)
                else -> null
            }
        }
        return null
    }

    private fun temperature(p: Part): List<CarAction>? {
        if (p.w("громк", "звук", "процент", "рубл", "километр", "минут", "час")) return null
        val zone = front(p)
        val n = p.num
        val warm = p.w("тепле", "потепле", "жарче")
        val cool = p.w("холодне", "похолодне", "прохладне", "попрохладне")
        val topic = p.w("градус", "температур", "климат", "печк")
        if (p.w("улиц")) return null // «на улице холодно» не просьба к климату
        if (warm || cool) return one("climate_temp_step", (if (warm) 1 else -1) * (n?.takeIf { it in 0.5..10.0 } ?: 1.0), zone = zone)
        if (p.re(Regex("(^| )(холодно|замерз[а-я]*|мерзну|прохладно|зябко)( |$)")) && p.words.size <= 4) return one("climate_temp_step", 2.0, zone = zone)
        if (p.re(Regex("(^| )(жарко|жара|душно|запарил[а-я]*)( |$)")) && p.words.size <= 4) return one("climate_temp_step", -2.0, zone = zone)
        if (p.w("температур") && (p.more || p.less) && (n == null || n <= 10)) return one("climate_temp_step", (if (p.more) 1 else -1) * (n ?: 1.0), zone = zone)
        if (n == null) return if (p.w("температур") && p.most) one("climate_temp", 32.0, zone = zone) else if (p.w("температур") && p.least) one("climate_temp", 18.0, zone = zone) else null
        // «Поставь 22»: число без предмета понимается как температура, только если похоже на неё.
        val loose = p.on && p.words.size <= 3 && n in 16.0..30.0
        if (!topic && !loose) return null
        if (!p.on && !topic) return null
        if (p.re(QUESTION)) return null
        return if (n in 16.0..32.0) one("climate_temp", n, zone = zone) else throw Say("Могу от 18 до 32 градусов")
    }

    private fun climate(p: Part): List<CarAction>? {
        if (p.w("кондиц", "кондей", "кондиш", "конде")) return toggle(p, "climate_ac")
        if (p.w("синхрон") || p.w("одинаков") && p.w("температур")) return one("climate_sync", on = !p.off)
        if (p.w("раздельн") && p.w("климат", "температур")) return one("climate_sync", on = false)
        if (p.w("климат", "печк", "отоплен") || p.w("обогр", "прогре", "согре") && p.w("салон", "машин")) {
            if (p.w("авто")) return one("climate_auto", on = !p.off)
            return toggle(p, "climate_power") ?: if (p.w(*HEAT)) one("climate_power", on = true) else null
        }
        return null
    }

    private fun sound(p: Part): List<CarAction>? {
        val topic = p.w("громк", "звук", "громч", "погромч", "тиш", "потиш")
        if (!topic) return null
        val n = p.num
        val much = p.w("намного", "сильно", "гораздо", "значительн")
        return when {
            p.re(QUESTION) -> null
            n != null && (p.w("громч", "погромч", "прибав", "добав", "увелич") && p.w("=на")) && n <= 50 -> one("volume_step", n)
            n != null && (p.w("тиш", "потиш", "убав", "уменьш") && p.w("=на")) && n <= 50 -> one("volume_step", -n)
            n != null -> if (n in 0.0..100.0) one("volume", n) else throw Say("Громкость от нуля до ста")
            p.most -> one("volume", 100.0)
            p.w("половин") -> one("volume", 50.0)
            p.w("громч", "погромч") || p.more -> one("volume_step", if (much) 25.0 else 10.0)
            p.w("тиш", "потиш") || p.less -> one("volume_step", if (much) -25.0 else -10.0)
            p.least -> one("volume", 5.0)
            p.off || p.re(Regex("без звука")) -> one("volume_mute", on = true)
            p.w("звук") && p.on -> one("volume_mute", on = false)
            else -> null
        }
    }

    private fun player(p: Part): List<CarAction>? {
        val topic = p.w("музык", "песн", "трек", "плеер", "композиц", "мелоди")
        return when {
            p.re(Regex("(что|кто)( это| сейчас)?( за)? ?(играет|поет|песня|трек|музыка)|как называется (песня|трек)")) -> one("now_playing")
            p.re(Regex("^(пауза|на паузу|поставь (на )?паузу|поставь паузу)$")) || topic && (p.off || p.w("пауз", "останов")) -> one("media", text = "pause")
            p.w("следующ", "друг") && topic || p.re(Regex("^(дальше|следующ[а-я]+|переключи|листай|пропусти)$")) || topic && p.w("переключ", "пропуст", "смени", "дальше") -> one("media", text = "next")
            p.w("предыдущ", "прошл", "назад", "прежн") && (topic || p.words.size <= 2) -> one("media", text = "prev")
            p.re(Regex("^(играй|продолжи|продолжай|воспроизведи|плей)( (музыку|песню|воспроизведение))?$")) -> one("media", text = "play")
            topic && (p.on || p.w("игра", "продолж")) && p.words.count { !known(it) } == 0 && !p.w("яндекс") -> one("media", text = "play")
            else -> null
        }
    }

    private fun links(p: Part): List<CarAction>? = when {
        p.w("блютуз", "блютус", "bluetooth", "блютез") -> toggle(p, "bluetooth")
        p.w("вайфай", "wifi", "вай") -> toggle(p, "wifi")
        else -> null
    }

    private val APPS = arrayOf(
        "ютуб", "youtube", "яндекс", "карты", "карту", "браузер", "телеграм", "ватсап", "рустор", "радио", "настройк", "приложени",
        "навигатор", "телефон", "календар", "галере", "2гис",
    )

    private fun apps(p: Part): List<CarAction>? {
        if (!((p.open || p.on) && p.w(*APPS))) return null
        val name = p.words.filter { it !in FILLER && !Regex("^(открой|открыть|запусти|включи|покажи|приложение|поставь|сделай)$").matches(it) }.joinToString(" ")
        return if (name.length >= 3 && name.split(' ').size <= 3) one("open_app", text = name) else null
    }

    // ---------- знакомые слова ----------

    private const val SEAT_USUAL = 2.0
    private val FREE = setOf("navigate", "call", "open_app", "car_status", "now_playing")
    private val SMALL = setOf("и", "в", "на", "до", "по", "с", "у", "за", "к", "из", "от", "для", "мой", "моя", "мою", "мое", "моем", "все", "всех", "всем", "это", "этот", "нас", "я", "авто")
    private val STEMS = listOf(
        "включ", "вруб", "запуст", "актив", "зажг", "зажеч", "сдела", "постав", "дай", "подай", "нужн", "хочу", "покаж", "установ", "выстав", "выключ",
        "отключ", "выруб", "погас", "потуш", "туш", "гас", "убер", "убра", "деактив", "стоп", "останов", "прекрат", "хватит", "сними", "откро", "открыв", "открыт", "приоткр",
        "распахн", "опуст", "отвор", "разблок", "отопр", "отпер", "закро", "закрыв", "закрыт", "прикр", "захлоп", "запр", "запер", "заблок", "подним",
        "подня", "больше", "выше", "сильн", "посильн", "прибав", "добав", "увелич", "быстр", "побыстр", "повыс", "ярч", "поярч", "громч", "погромч", "плюс", "меньше",
        "ниже", "слаб", "послаб", "убав", "уменьш", "сниз", "медлен", "темн", "потемн", "тускл", "тиш", "потиш", "минус", "максим", "полн", "миним", "чуть", "слегка", "немног",
        "водител", "пассажир", "лев", "прав", "передн", "задн", "сзади", "спереди", "обо", "оба", "обе", "жен", "экран", "диспле", "монитор", "яркост", "процент", "половин", "наполовин",
        "середин", "трет", "четверт", "подогр", "обогр", "грей", "грет", "нагре", "погре", "согре", "прогре", "тепл", "потепл", "жар", "руль", "руля", "рулю", "рулев", "баранк", "сиден", "кресл", "поп",
        "спин", "стекл", "стекол", "лобов", "окн", "окон", "окош", "форточ", "запот", "отпот", "антизапот", "размороз", "зеркал", "обду", "дуй", "дуть", "дует", "подуй", "памят", "позици",
        "положени", "посадк", "номер", "вентил", "продув", "охлад", "провет", "остуд", "уровен", "скорост", "шторк", "штор", "крыш", "люк", "люч", "панорам", "порт", "разъем",
        "гнезд", "заряд", "багажн", "двер", "пят", "замк", "замок", "машин", "центральн", "антиблик", "затемн", "разлож", "раскр", "разверн", "расправ", "слож", "сверн", "складыв",
        "прижм", "камер", "360", "кругов", "обзор", "вид", "сверху", "беспровод", "телефон", "холд", "хольд", "автохол", "удерж", "автоудерж", "hold", "auto", "рекупер", "торможен", "двигател", "мотор",
        "режим", "эко", "спорт", "комфорт", "обычн", "нормальн", "стандарт", "средн", "низк", "высок", "езд", "фар", "ближн", "габарит", "свет", "подсвет", "амбиент", "эмбиент", "атмосфер", "фонов",
        "цвет", "салон", "плафон", "лампоч", "освещен", "верхн", "рециркул", "циркул", "внутренн", "воздух", "свеж", "улиц", "наружн", "забор", "перекр", "иониз", "очист", "очищ", "пм", "pm", "поток", "направ",
        "ветер", "лиц", "ног", "оборот", "градус", "температур", "климат", "печк", "холод", "похолод", "прохлад", "попрохлад", "замерз", "мерзн", "зябк", "душн", "запарил", "кондиц", "конде", "кондиш", "синхрон", "одинаков",
        "раздельн", "отоплен", "автомат", "громк", "звук", "намного", "сильно", "гораздо", "музык", "песн", "трек", "плеер", "композиц", "мелоди", "пауз", "следующ", "друг", "переключ", "пропуст", "смени",
        "дальше", "предыдущ", "прошл", "назад", "прежн", "игра", "продолж", "блютуз", "блютус", "bluetooth", "wifi", "вайфай", "щел", "весь", "всю", "ослепл", "слепит", "экономичн", "первы", "второ", "перв", "втор",
    ) + COLORS.keys

    private fun known(w: String) = w in FILLER || w in SMALL || w.first().isDigit() || STEMS.any { w.startsWith(it) }
}
