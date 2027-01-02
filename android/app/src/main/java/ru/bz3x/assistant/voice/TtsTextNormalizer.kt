package ru.bz3x.assistant.voice

/**
 * Текст ответа → то, что произносит диктор: числа, даты и единицы словами с падежом и родом, без разметки,
 * ссылок и значков. Те же правила стоят в worker/index.js (`spoken`); общие образцы лежат в
 * worker/test/tts_cases.tsv, их проверяют тесты обеих сторон. Повторная обработка ничего не меняет.
 * Списки NAMES, CAPS, ABBR и YO совпадают с воркером буква в букву: это сверяет android/tools/validate.py.
 */
object TtsTextNormalizer {
    private enum class Case { N, G, D, I, P }

    private const val L = "А-Яа-яЁёA-Za-z"
    private const val END = "(?![$L])"
    /** Точка сокращения съедается, только если предложение продолжается. */
    private const val DOT = "(?:\\.(?=\\s+[а-яё]))?"

    private class Measure(sign: String, val one: String, val few: String, val many: String, val fem: Boolean = false) {
        val re = Regex("^\\s*(?:$sign)")
    }

    private val RUB = Measure("₽|руб$END$DOT|р\\.", "рубль", "рубля", "рублей")
    private val HOUR = Measure("ч$END$DOT", "час", "часа", "часов")
    private val KM = Measure("км$END", "километр", "километра", "километров")
    private val M = Measure("м(?![$L²³])", "метр", "метра", "метров")
    /** Дательный и предложный, единственное и множественное: «к восемнадцати часам», «в пяти километрах». */
    private val OBLIQUE = mapOf(
        "часов" to "часу часам часе часах", "минут" to "минуте минутам минуте минутах", "градусов" to "градусу градусам градусе градусах",
        "процентов" to "проценту процентам проценте процентах", "километров" to "километру километрам километре километрах",
        "метров" to "метру метрам метре метрах", "рублей" to "рублю рублям рубле рублях",
    ).mapValues { it.value.split(' ') }
    private val MEASURES = listOf(
        Measure("[°º]\\s*[CСcс]?$END", "градус", "градуса", "градусов"),
        Measure("%", "процент", "процента", "процентов"),
        Measure("кВт\\s?[·⋅]?\\s?ч\\s?/\\s?100\\s?км$END", "киловатт-час на сто километров", "киловатт-часа на сто километров", "киловатт-часов на сто километров"),
        Measure("л\\s?/\\s?100\\s?км$END", "литр на сто километров", "литра на сто километров", "литров на сто километров"),
        Measure("км/ч$END", "километр в час", "километра в час", "километров в час"),
        Measure("м/с$END", "метр в секунду", "метра в секунду", "метров в секунду"),
        Measure("кВт\\s?[·⋅]?\\s?ч$END", "киловатт-час", "киловатт-часа", "киловатт-часов"),
        Measure("кВт$END", "киловатт", "киловатта", "киловатт"),
        Measure("Вт$END", "ватт", "ватта", "ватт"),
        Measure("В(?=\\s*(?:[.,;!?)]|$))", "вольт", "вольта", "вольт"),
        KM,
        Measure("см$END", "сантиметр", "сантиметра", "сантиметров"),
        Measure("мм рт\\.? ?ст$END$DOT", "миллиметр ртутного столба", "миллиметра ртутного столба", "миллиметров ртутного столба"),
        Measure("мм$END", "миллиметр", "миллиметра", "миллиметров"),
        Measure("(?:м²|кв\\.\\s?м$END)$DOT", "квадратный метр", "квадратных метра", "квадратных метров"),
        M,
        Measure("кг$END", "килограмм", "килограмма", "килограммов"),
        Measure("г(?![$L.])", "грамм", "грамма", "граммов"),
        Measure("т(?![$L.])", "тонна", "тонны", "тонн", true),
        Measure("л\\.\\s?с\\.", "лошадиная сила", "лошадиные силы", "лошадиных сил", true),
        Measure("л$END", "литр", "литра", "литров"),
        Measure("об/мин$END", "оборот в минуту", "оборота в минуту", "оборотов в минуту"),
        Measure("атм$END$DOT", "атмосфера", "атмосферы", "атмосфер", true),
        Measure("бар$END", "бар", "бара", "бар"),
        Measure("кПа$END", "килопаскаль", "килопаскаля", "килопаскалей"),
        Measure("мин$END$DOT", "минута", "минуты", "минут", true),
        Measure("сек$END$DOT", "секунда", "секунды", "секунд", true),
        HOUR,
        Measure("шт$END$DOT", "штука", "штуки", "штук", true),
        Measure("чел$END$DOT", "человек", "человека", "человек"),
        Measure("[ГG][бБbB]$END", "гигабайт", "гигабайта", "гигабайт"),
        Measure("[МM][бБbB]$END", "мегабайт", "мегабайта", "мегабайт"),
        RUB,
        Measure("\\$", "доллар", "доллара", "долларов"),
        Measure("€", "евро", "евро", "евро"),
        Measure("¥", "юань", "юаня", "юаней"),
    )
    private val SCALE = Regex("^\\s*(тыс|млн|млрд|трлн)$END$DOT(?:\\s*(₽|руб$END$DOT|\\$|€))?")
    private val SCALES = mapOf(
        "тыс" to Measure("", "тысяча", "тысячи", "тысяч", true), "млн" to Measure("", "миллион", "миллиона", "миллионов"),
        "млрд" to Measure("", "миллиард", "миллиарда", "миллиардов"), "трлн" to Measure("", "триллион", "триллиона", "триллионов"),
    )

    // ---------- числительные ----------

    private val UNITS = mapOf(
        Case.N to "ноль один два три четыре пять шесть семь восемь девять десять одиннадцать двенадцать тринадцать четырнадцать пятнадцать шестнадцать семнадцать восемнадцать девятнадцать",
        Case.G to "ноля одного двух трёх четырёх пяти шести семи восьми девяти десяти одиннадцати двенадцати тринадцати четырнадцати пятнадцати шестнадцати семнадцати восемнадцати девятнадцати",
        Case.D to "нолю одному двум трём четырём пяти шести семи восьми девяти десяти одиннадцати двенадцати тринадцати четырнадцати пятнадцати шестнадцати семнадцати восемнадцати девятнадцати",
        Case.I to "нолём одним двумя тремя четырьмя пятью шестью семью восемью девятью десятью одиннадцатью двенадцатью тринадцатью четырнадцатью пятнадцатью шестнадцатью семнадцатью восемнадцатью девятнадцатью",
        Case.P to "ноле одном двух трёх четырёх пяти шести семи восьми девяти десяти одиннадцати двенадцати тринадцати четырнадцати пятнадцати шестнадцати семнадцати восемнадцати девятнадцати",
    ).mapValues { it.value.split(' ') }
    private val TENS = mapOf(
        Case.N to "двадцать тридцать сорок пятьдесят шестьдесят семьдесят восемьдесят девяносто",
        Case.G to "двадцати тридцати сорока пятидесяти шестидесяти семидесяти восьмидесяти девяноста",
        Case.D to "двадцати тридцати сорока пятидесяти шестидесяти семидесяти восьмидесяти девяноста",
        Case.I to "двадцатью тридцатью сорока пятьюдесятью шестьюдесятью семьюдесятью восемьюдесятью девяноста",
        Case.P to "двадцати тридцати сорока пятидесяти шестидесяти семидесяти восьмидесяти девяноста",
    ).mapValues { it.value.split(' ') }
    private val HUNDREDS = mapOf(
        Case.N to "сто двести триста четыреста пятьсот шестьсот семьсот восемьсот девятьсот",
        Case.G to "ста двухсот трёхсот четырёхсот пятисот шестисот семисот восьмисот девятисот",
        Case.D to "ста двумстам трёмстам четырёмстам пятистам шестистам семистам восьмистам девятистам",
        Case.I to "ста двумястами тремястами четырьмястами пятьюстами шестьюстами семьюстами восемьюстами девятьюстами",
        Case.P to "ста двухстах трёхстах четырёхстах пятистах шестистах семистах восьмистах девятистах",
    ).mapValues { it.value.split(' ') }
    private val POWERS = listOf(
        "миллиард" to mapOf(Case.N to "миллиард миллиарда миллиардов", Case.G to "миллиарда миллиардов миллиардов", Case.D to "миллиарду миллиардам миллиардам", Case.I to "миллиардом миллиардами миллиардами", Case.P to "миллиарде миллиардах миллиардах"),
        "миллион" to mapOf(Case.N to "миллион миллиона миллионов", Case.G to "миллиона миллионов миллионов", Case.D to "миллиону миллионам миллионам", Case.I to "миллионом миллионами миллионами", Case.P to "миллионе миллионах миллионах"),
        "тысяча" to mapOf(Case.N to "тысяча тысячи тысяч", Case.G to "тысячи тысяч тысяч", Case.D to "тысяче тысячам тысячам", Case.I to "тысячей тысячами тысячами", Case.P to "тысяче тысячах тысячах"),
    )

    /** [one]: как звучит единица в конце («один», «одна», «одну», «одно»); [two]: «два» или «две». */
    private fun below1000(n: Int, c: Case, one: String, two: String): String {
        val out = ArrayList<String>()
        if (n >= 100) out += HUNDREDS.getValue(c)[n / 100 - 1]
        val r = n % 100
        fun small(k: Int) = when {
            k == 1 -> one
            k == 2 && c == Case.N -> two
            else -> UNITS.getValue(c)[k]
        }
        if (r in 1..19) out += small(r)
        else if (r >= 20) {
            out += TENS.getValue(c)[r / 10 - 2]
            if (r % 10 > 0) out += small(r % 10)
        }
        return out.joinToString(" ")
    }

    private fun words(n: Long, c: Case, one: String = UNITS.getValue(c)[1], two: String = "два"): String {
        if (n == 0L) return UNITS.getValue(c)[0]
        val out = ArrayList<String>()
        var rest = n
        var power = 1_000_000_000L
        for ((name, forms) in POWERS) {
            val k = (rest / power).toInt()
            rest %= power
            power /= 1000
            if (k == 0) continue
            val fem = name == "тысяча"
            val f = forms.getValue(c).split(' ')
            // «тысяча рублей», а не «одна тысяча»: так говорят.
            if (k > 1) out += below1000(k, c, if (fem) femOne(c) else UNITS.getValue(c)[1], if (fem) "две" else "два")
            out += when { ends1(k.toLong()) -> f[0]; ends234(k.toLong()) -> f[1]; else -> f[2] }
        }
        if (rest > 0) out += below1000(rest.toInt(), c, one, two)
        return out.joinToString(" ")
    }

    private fun femOne(c: Case) = if (c == Case.N) "одна" else "одной"
    private fun ends1(n: Long) = n % 10 == 1L && n % 100 != 11L
    private fun ends234(n: Long) = n % 10 in 2L..4L && n % 100 !in 12L..14L

    private val ORD = ("нулевой первый второй третий четвёртый пятый шестой седьмой восьмой девятый десятый одиннадцатый двенадцатый " +
        "тринадцатый четырнадцатый пятнадцатый шестнадцатый семнадцатый восемнадцатый девятнадцатый").split(' ')
    private val ORD_TENS = "двадцатый тридцатый сороковой пятидесятый шестидесятый семидесятый восьмидесятый девяностый".split(' ')

    /** Порядковое: [form] это окончание: ый (мужской), ое, ая, ого, ом, ую, ым, ых, ому. */
    private fun ordinal(n: Int, form: String): String {
        val r = n % 100
        val (head, last) = when {
            n == 0 -> 0 to ORD[0]
            r in 1..19 -> n - r to ORD[r]
            r >= 20 && r % 10 == 0 -> n - r to ORD_TENS[r / 10 - 2]
            r >= 20 -> n - r % 10 to ORD[r % 10]
            n % 1000 == 0 && n / 1000 <= 2 -> return (if (n == 1000) "тысячн" else "двухтысячн") + form
            else -> return words(n.toLong(), Case.N) // 1900-й, 2100-й: оставляем количественным
        }
        val stem = last.dropLast(2)
        val tail = if (last == "третий") when (form) {
            "ый" -> "ий"; "ое" -> "ье"; "ая" -> "ья"; "ого" -> "ьего"; "ом" -> "ьем"; "ую" -> "ью"; "ым" -> "ьим"; "ых" -> "ьих"; else -> "ьему"
        } else if (form == "ый") last.takeLast(2) else form
        return (if (head > 0) words(head.toLong(), Case.N) + " " else "") + stem + tail
    }

    // ---------- разбор ----------

    private val GENITIVE = setOf(
        "от", "до", "с", "со", "из", "без", "около", "более", "менее", "больше", "меньше", "свыше", "после", "для", "порядка", "ниже", "выше", "кроме",
    )
    private val MONTHS = listOf("января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря")
    private val DAY_NOMINATIVE = setOf(
        "на", "сегодня", "завтра", "вчера", "сейчас", "это", "по",
        "понедельник", "вторник", "среда", "четверг", "пятница", "суббота", "воскресенье",
    )
    private val NOT_NOUN = setOf("или", "при", "они", "три", "если", "ещё", "еще", "это", "для", "она", "оно", "где", "хотя", "даже", "сегодня", "завтра")

    private val PHONE = Regex("^(?:\\+7|8)[\\s-]*\\(?(\\d{3})\\)?[\\s-]*(\\d{3})[\\s-]*(\\d{2})[\\s-]*(\\d{2})(?!\\d)")
    private val DATE = Regex("^(\\d{1,2})\\.(\\d{1,2})\\.(\\d{4})(?!\\d)")
    private val DAY = Regex("^(\\d{1,2})\\s+(${MONTHS.joinToString("|")})$END")
    private val YEAR = Regex("^(\\d{4})(?:-м|-го|-й)?\\s*(году|года|год|гг?\\.)(?![а-яё])")
    private val TIME = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)(?::[0-5]\\d)?(?!\\d)")
    private val UNTIL = Regex("^\\s+до\\s+\\d{1,2}:00")
    private val SCORE = Regex("^(\\d{1,3}):(\\d{1,3})(?!\\d)")
    private val SUFFIX = Regex("^(\\d{1,4})-(ый|ий|ой|й|ая|я|ое|ее|е|ого|его|го|ому|ему|му|ом|ем|м|ую|ю|ым|ых|х)$END")
    private val NUMBER = Regex("^\\d+(?:[.,]\\d+)?")
    private val SUFFIX_FORM = mapOf(
        "ый" to "ый", "ий" to "ый", "ой" to "ый", "й" to "ый", "ая" to "ая", "я" to "ая", "ое" to "ое", "ее" to "ое", "е" to "ое", "ого" to "ого", "его" to "ого",
        "го" to "ого", "ому" to "ому", "ему" to "ому", "му" to "ому", "ом" to "ом", "ем" to "ом", "м" to "ом", "ую" to "ую", "ю" to "ую", "ым" to "ым", "ых" to "ых", "х" to "ых",
    )

    fun spoken(src: String): String = tidy(yo(numbers(signs(strip(src)))))

    // ---------- слова, на которых дикторы спотыкаются ----------

    /** Латиница, которую водитель слышит каждый день: регистр не важен. */
    private const val NAMES = "wi-?fi=вай-фай;bluetooth=блютуз;bz3x=би зет три икс;toyota=тойота;youtube=ютуб;telegram=телеграм;whatsapp=ватсап;google=гугл;yandex=яндекс;android=андроид;iphone=айфон;apple=эпл;carplay=карплей;tesla=тесла;mercedes(?:-benz)?=мерседес;audi=ауди;lexus=лексус;rutube=рутуб;rustore=рустор;spotify=спотифай;instagram=инстаграм;microsoft=майкрософт;windows=виндоус;chatgpt=чат джи-пи-ти;gemini=джемини;eco=эко;sport=спорт;comfort=комфорт;online=онлайн;offline=офлайн;e-?mail=имейл;km/h=км/ч;km=км;kwh=кВт·ч;kw=кВт"
    /** Сокращения заглавными. Остальные короткие читаются по буквам. */
    private const val CAPS = "BMW=бэ-эм-вэ;ABS=а-бэ-эс;ESP=е-эс-пэ;SRS=эс-эр-эс;LED=лэд;SOC=уровень заряда;SUV=внедорожник;SMS=эсэмэс;OK=окей;LTE=эл-тэ-е;VK=вэ-ка;HDMI=эйч-ди-эм-ай;KIA=киа;AUX=аукс;PIN=пин;AUTO=авто;HOLD=холд;START=старт;STOP=стоп;ON=включено;OFF=выключено"
    private const val ABBR = "США=сэ-шэ-а;ЕС=е-эс;ООН=о-о-эн;ТО=тэ-о;СТО=эс-тэ-о;АЗС=а-зэ-эс;АКБ=а-ка-бэ;ЭБУ=э-бэ-у;ИИ=и-и;ОАЭ=о-а-э;МГУ=эм-гэ-у;НЛО=эн-эл-о;ГИБДД=ги-бэ-дэ-дэ;МКАД=мкад;ЧП=че-пэ;ЖКХ=жэ-ка-ха;АКПП=а-ка-пэ-пэ;ЦСКА=цэ-эс-ка"
    /** Слова, где «е» вместо «ё» всегда ошибка. «Все» и «всё» здесь нет: их различает только смысл. */
    private const val YO = "ещё её моё твоё своё нём причём вперёд днём путём рулём дождём огнём ремнём январём февралём сентябрём октябрём ноябрём декабрём трёх четырёх трём четырём трёхсот четырёхсот идёт пойдёт придёт найдёт войдёт пройдёт уйдёт зайдёт дойдёт подойдёт перейдёт обойдёт произойдёт идём пойдём придём найдём ведёт везёт несёт принесёт живёт живём даёт даём ждёт ждём берёт берём поёт пьёт льёт бьёт растёт зовёт пришлёт начнёт начнём возьмёт возьмём поймёт поймём займёт вернёт вернётся начнётся найдётся придётся обойдётся остаётся остаёмся даётся удаётся создаёт отдаёт передаёт продаёт продаётся сдаёт подаёт встаёт упадёт попадёт шёл пошёл пришёл нашёл ушёл вошёл прошёл дошёл зашёл подошёл перешёл произошёл привёл провёл вёл ввёл привёз довёз принёс включён отключён подключён включённый закреплён сохранён завершён решён разрешён запрещён запрещённый утверждён приведён проведён введён определён счёт счёта счёту счётом счёте счётчик расчёт расчёта учёт учёта отчёт отчёта зачёт полёт полёта полёты самолёт самолёта самолёты самолётов вертолёт перелёт взлёт взлёта лёд гололёд гололёда гололёдом мёд мёда ребёнок ребёнка ребёнку ребёнком жёлтый жёлтая жёлтое жёлтые жёлтого жёлтой жёлтым зелёный зелёная зелёное зелёные зелёного зелёной зелёным чёрный чёрная чёрное чёрные чёрного чёрной чёрным тёплый тёплая тёплое тёплые тёплого тёплой лёгкий лёгкая лёгкое лёгкие лёгкого лёгкой твёрдый твёрдая тёмный тёмная тёмное тёмные тёмного тёмной дешёвый дешёвая дешёвое дешёвые далёкий далёкая далёкое далёкие серьёзный серьёзная серьёзное серьёзные серьёзно учёный учёные учёных учёного надёжный надёжная надёжно чёткий чётко объём объёма приём приёма подъём подъёма съёмка партнёр партнёры партнёра режиссёр режиссёра актёр актёра актёры шофёр орёл ёлка ёлки ёмкость ёмкости ёмкостью щётка щётки щёток щётками манёвр манёвра берёза костёр учёба приёмник Пётр Семён Артём Алёна Фёдор Хрущёв Горбачёв Королёв"

    private fun pairs(s: String) = s.split(';').map { it.substringBefore('=') to it.substringAfter('=') }
    private val NAME_RE = pairs(NAMES).map { (k, v) -> Regex("(?<![$L])(?:$k)$END", RegexOption.IGNORE_CASE) to v }
    private val CAPS_MAP = pairs(CAPS).toMap()
    private val ABBR_MAP = pairs(ABBR).toMap()
    private val YO_MAP = YO.split(' ').associateBy { it.lowercase().replace('ё', 'е') }
    private val LATIN = ("A эй B би C си D ди E и F эф G джи H эйч I ай J джей K кей L эл M эм N эн O оу P пи Q кью R ар S эс T ти U ю V ви W дабл-ю X икс Y вай Z зет")
        .split(' ').chunked(2).associate { it[0][0] to it[1] }
    private val LETTERS = ("А а Б бэ В вэ Г гэ Д дэ Е е Ё ё Ж жэ З зэ И и Й й К ка Л эл М эм Н эн О о П пэ Р эр С эс Т тэ У у Ф эф Х ха Ц цэ Ч че Ш ша Щ ща Ъ ъ Ы ы Ь ь Э э Ю ю Я я")
        .split(' ').chunked(2).associate { it[0][0] to it[1] }
    private val LATIN_CAPS = Regex("(?<![$L])[A-Z]{2,}$END")
    private val RUSSIAN_CAPS = Regex("(?<![$L])[А-ЯЁ]{2,}$END")
    private val CENTURY = Regex("(?<![$L])([IVX]{1,5})[\\s-]+(век(?:ом|а|е|у)?)$END")
    private val WORD = Regex("[А-Яа-яЁё]+")

    fun letter(ch: Char) = LATIN[ch] ?: LETTERS[ch] ?: ""
    private fun letters(w: String, names: Map<Char, String>) = w.map { names[it] ?: "" }.joinToString("-")

    /** Заглавные TTS выкрикивает или читает по слогам: сокращения идут по буквам, остальное обычным словом. */
    private fun caps(src: String): String = RUSSIAN_CAPS.replace(
        LATIN_CAPS.replace(src) { m ->
            val w = m.value
            CAPS_MAP[w] ?: if (w.length <= 3 || w.length <= 5 && w.none { it in "AEIOUY" }) letters(w, LATIN) else w
        },
    ) { m ->
        val w = m.value
        ABBR_MAP[w] ?: if (w.length <= 5 && w.none { it in "АЕЁИОУЫЭЮЯ" }) letters(w, LETTERS) else if (w.length <= 3) w.lowercase() else w.take(1) + w.drop(1).lowercase()
    }

    private fun roman(s: String): Int {
        var sum = 0
        for ((i, ch) in s.withIndex()) {
            val v = "I1V5X".indexOf(ch).let { if (it == 0) 1 else if (it == 2) 5 else 10 }
            val next = s.getOrNull(i + 1)
            sum += if (ch == 'I' && (next == 'V' || next == 'X')) -v else v
        }
        return sum
    }

    private fun yo(t: String) = WORD.replace(t) { m ->
        val w = m.value
        val hit = YO_MAP[w.lowercase()]
        when { hit == null || w.any { it == 'ё' || it == 'Ё' } -> w; w[0].isUpperCase() -> hit.take(1).uppercase() + hit.drop(1); else -> hit }
    }

    private fun strip(src: String): String {
        val t = StringBuilder()
        for (ch in src) {
            val k = ch.code
            when {
                ch.isSurrogate() || k in 0xFE00..0xFE0F || k in 0x200B..0x200F || k == 0x20E3 -> {}
                k in 0x2190..0x21FF || k in 0x2300..0x23FF || k in 0x2500..0x27BF || k in 0x2B00..0x2BFF -> t.append(' ')
                k == 0xA0 || k == 0x202F || k == 0x2009 -> t.append(' ')
                else -> t.append(ch)
            }
        }
        return t.toString()
            .replace(Regex("!?\\[([^\\]]*)\\]\\((?:https?://|www\\.)[^)\\s]*\\)"), "$1")
            .replace(Regex("(?:https?://|www\\.)[^\\s)]+"), "")
            .replace(Regex("\\s*(?:\\[\\d+(?:\\s*,\\s*\\d+)*\\]|【[^】]*】|\\(\\d{1,2}\\))"), "")
            .replace(Regex("\\(\\s*\\)"), "")
            .replace(Regex("(?m)^\\s*(?:[-•*–—]|#{1,6}|>)\\s+(?!\\d+\\s*$)"), "")
            // Угловые скобки Gemini TTS понимает как команду диктору: в тексте их не остаётся.
            .replace(Regex("</?[A-Za-z][^<>]{0,40}>"), " ").replace(Regex(">=?\\s*(?=\\d)"), " больше ").replace(Regex("<=?\\s*(?=\\d)"), " меньше ").replace(Regex("[<>]+"), " ")
            .replace(Regex("([^\\s.!?:;,])\\s*\\n+\\s*"), "$1. ").replace(Regex("\\s*\\n+\\s*"), " ")
            .replace(Regex("[*_`#|~]+"), " ")
    }

    private val TERMS = listOf(
        Regex("(?:PM|РМ|pm)\\s?2[.,]5") to "очистка воздуха", Regex("auto\\s?hold", RegexOption.IGNORE_CASE) to "автоудержание", Regex("2\\s?[ГгG][ИиI][СсS]$END") to "дубль гис",
        Regex("(?<![$L])[тТ]\\.\\s?е\\.") to "то есть", Regex("(?<![$L])[тТ]\\.\\s?к\\.") to "так как",
        Regex("(?<![$L])и т\\.\\s?[дп]\\.") to "и так далее", Regex("(?<![$L])и др\\.") to "и другие", Regex("(?<![$L])[Нн]апр\\.") to "например",
        Regex("(?<![$L])ул\\.\\s*(?=[$L])") to "улица ", Regex("(?<![$L])г\\.\\s*(?=[А-ЯЁ])") to "город ", Regex("(?<![$L])д\\.\\s*(?=\\d)") to "дом ",
        Regex("(?<![$L])пр(?:-т|осп\\.)\\s*(?=[$L])") to "проспект ", Regex("(?<![$L])пл\\.\\s*(?=[А-ЯЁ])") to "площадь ", Regex("(?<![$L])р-н$END") to "район", Regex("(?<![$L])обл\\.") to "область",
        Regex("(?:₽|руб\\.?)\\s*/\\s*л$END") to "₽ за литр", Regex("½|(?<![\\d/])1/2(?![\\d/])") to "одна вторая", Regex("¼|(?<![\\d/])1/4(?![\\d/])") to "одна четвёртая", Regex("¾|(?<![\\d/])3/4(?![\\d/])") to "три четверти",
        Regex("№\\s*") to "номер ", Regex("[≈~]\\s*(?=\\d)") to "примерно ", Regex("\\s*&\\s*") to " и ",
    )
    private const val NUM = "\\d+(?:[.,]\\d+)?"
    private val RANGE = Regex("(?<![\\d.,/:$L-])((?:[Оо]т|[Сс]) )?([-−+]?$NUM)\\s*(?:\\.{2,3}|…|[–—-])\\s*([-−+]?$NUM)(?=\\s*(?:[°%₽\$€]|градус|процент|километр|рубл|минут|час|метр|литр|дн[яе]|недел|месяц|лет$END|год|раз|человек|балл|км$END|м/с|мин$END|руб$END|бар))")
    private val HOURS = Regex("(?:[Сс] )?((?:[01]?\\d|2[0-3]):[0-5]\\d)\\s*[–—-]\\s*((?:[01]?\\d|2[0-3]):[0-5]\\d)(?!\\d)")

    private fun signs(src: String): String {
        var t = src
        for ((re, to) in TERMS) t = re.replace(t, to)
        if (t.any { it in 'A'..'Z' || it in 'a'..'z' }) {
            t = CENTURY.replace(t) { m ->
                ordinal(roman(m.groupValues[1]), when (m.groupValues[2]) { "век" -> "ый"; "века" -> "ого"; "веке" -> "ом"; "веку" -> "ому"; else -> "ым" }) + " " + m.groupValues[2]
            }
            for ((re, to) in NAME_RE) t = re.replace(t, to)
        }
        return caps(t)
            .replace(HOURS) { m -> "с " + m.groupValues[1] + " до " + m.groupValues[2] }
            .replace(Regex("(?<!\\d)(\\d{1,3})((?: \\d{3})+)(?!\\d)")) { m -> m.groupValues[1] + m.groupValues[2].replace(" ", "") }
            .replace(Regex("([$€])\\s*(\\d+(?:[.,]\\d+)*)(\\s*(?:тыс|млн|млрд|трлн)$END)?")) { m -> m.groupValues[2] + m.groupValues[3] + " " + m.groupValues[1] }
            .replace(RANGE) { m -> "от " + m.groupValues[2] + " до " + m.groupValues[3] }
            .replace(Regex("([$L])-?(?=\\d)"), "$1 ")
            .replace(Regex("(^|[\\s(,:;])[-−–]0(?![\\d.,])"), "$10").replace(Regex("(^|[\\s(,:;])[-−–](?=\\d)"), "$1минус ")
            .replace(Regex("(^|[\\s(,:;])\\+(?=\\d)(?!7[\\s(-]*\\d{3})"), "$1плюс ")
            .replace(Regex("(?<=\\d)\\s*/\\s*(?=\\d)"), " на ")
    }

    private fun numbers(t: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < t.length) {
            val ch = t[i]
            if (ch !in '0'..'9' && !(ch == '+' && PHONE.find(t.substring(i)) != null)) { out.append(ch); i++; continue }
            val rest = t.substring(i)
            val (said, used) = take(rest, context(out))
            out.append(said)
            i += used
            if (i < t.length && (t[i] in 'А'..'я' || t[i] in 'A'..'z')) out.append(' ')
        }
        return out.toString()
    }

    /** Последнее слово перед числом, без «минус» и «плюс». */
    private fun context(out: CharSequence): String =
        Regex("([$L]+)[\\s,]*$").find(out.toString().replace(Regex("(минус|плюс) $"), ""))?.groupValues?.get(1)?.lowercase() ?: ""

    private fun take(t: String, before: String): Pair<String, Int> {
        val genitive = before in GENITIVE
        val c = if (genitive) Case.G else if (before == "к" || before == "ко") Case.D else Case.N
        PHONE.find(t)?.let { m ->
            val g = m.groupValues
            return ((if (t[0] == '+') "плюс семь" else "восемь") + ", " + g.drop(1).joinToString(", ") { digits(it) }) to m.value.length
        }
        DATE.find(t)?.let { m ->
            val (d, mo, y) = m.destructured
            if (d.toInt() in 1..31 && mo.toInt() in 1..12)
                return (ordinal(d.toInt(), dayForm(before)) + " " + MONTHS[mo.toInt() - 1] + " " + ordinal(y.toInt(), "ого") + " года") to m.value.length
        }
        DAY.find(t)?.let { m ->
            val d = m.groupValues[1].toInt()
            if (d in 1..31) return (ordinal(d, dayForm(before)) + " " + m.groupValues[2]) to m.value.length
        }
        YEAR.find(t)?.let { m ->
            val y = m.groupValues[1].toInt()
            val w = m.groupValues[2]
            if (y in 1000..2999) return when (w) {
                "году" -> ordinal(y, "ом") + " году"
                "год" -> ordinal(y, "ый") + " год"
                else -> ordinal(y, "ого") + " года"
            } to m.value.length
        }
        TIME.find(t)?.let { m ->
            val h = m.groupValues[1].toLong()
            val min = m.groupValues[2].toLong()
            // «В девять часов», «в час», «с девяти до восемнадцати часов»: «ноль ноль» говорят только дикторы на вокзале.
            val goes = UNTIL.containsMatchIn(t.substring(m.value.length))
            val said = if (min > 0) words(h, c) + (if (min < 10) " ноль " else " ") + words(min, c)
            else if (h == 1L) noun(h, c, HOUR) else words(h, c) + if (goes) "" else " " + noun(h, c, HOUR)
            return said to m.value.length
        }
        SCORE.find(t)?.let { m -> return words(m.groupValues[1].toLong(), Case.N) + " " + words(m.groupValues[2].toLong(), Case.N) to m.value.length }
        SUFFIX.find(t)?.let { m -> return ordinal(m.groupValues[1].toInt(), SUFFIX_FORM.getValue(m.groupValues[2])) to m.value.length }
        val raw = NUMBER.find(t)!!.value
        val whole = raw.takeWhile { it in '0'..'9' }
        // Код, номер или счёт: читаем по цифрам.
        if (raw == whole && (whole.length > 12 || whole.length > 1 && whole[0] == '0')) return digits(raw) to raw.length
        if (whole.length > 12) return digits(whole) to whole.length
        val after = t.substring(raw.length)
        val value = Value.of(raw)
        SCALE.find(after)?.let { m ->
            val money = m.groupValues[2]
            val cur = when { money.isEmpty() -> ""; money == "$" -> " долларов"; money == "€" -> " евро"; else -> " рублей" }
            return say(value, c, SCALES.getValue(m.groupValues[1])) + cur to raw.length + m.value.length
        }
        for (u in MEASURES) {
            val m = u.re.find(after) ?: continue
            val used = raw.length + m.value.length
            val cents = if (u === RUB && !genitive) value.cents() else null
            if (cents != null) return say(Value(value.whole, 0, 0), c, u) + (if (cents > 0) " " + say(Value(cents.toLong(), 0, 0), c, KOP) else "") to used
            return say(value, if (c == Case.N && (before == "в" || before == "во") && (u === KM || u === M)) Case.P else c, u) to used
        }
        val next = Regex("^\\s+([а-яё]+)").find(after)?.groupValues?.get(1) ?: ""
        return plain(value, next, c) to raw.length
    }

    private val KOP = Measure("", "копейка", "копейки", "копеек", true)

    private fun dayForm(before: String) = if (before in DAY_NOMINATIVE) "ое" else "ого"

    /** Группы цифр телефона и кодов: «067» → «ноль шестьдесят семь». */
    private fun digits(s: String): String {
        if (s.length > 3) return s.map { words((it - '0').toLong(), Case.N) }.joinToString(" ")
        val zeros = s.takeWhile { it == '0' }.length
        val rest = s.drop(zeros)
        return (List(zeros) { "ноль" } + if (rest.isEmpty()) emptyList() else listOf(words(rest.toLong(), Case.N))).joinToString(" ")
    }

    /** Число: целая часть и дробь из [digits] знаков. */
    private class Value(val whole: Long, val frac: Int, val digits: Int) {
        fun cents(): Int? = if (digits == 2) frac else null

        companion object {
            fun of(raw: String): Value {
                val (a, b) = (raw.replace(',', '.') + ".").split('.')
                var w = a.toLong()
                var f = b
                if (f.length > 3) { // «78,3412»: сотых достаточно
                    val r = Math.round("0.$f".toDouble() * 100).toInt()
                    if (r == 100) { w++; f = "" } else f = r.toString().padStart(2, '0')
                }
                if (f.length == 2 && f.toInt() > 0) return Value(w, f.toInt(), 2)
                f = f.trimEnd('0')
                return if (f.isEmpty()) Value(w, 0, 0) else Value(w, f.toInt(), f.length)
            }
        }
    }

    private fun half(v: Value) = v.digits == 1 && v.frac == 5 || v.digits == 2 && v.frac == 50

    private fun say(v: Value, c: Case, u: Measure): String {
        val one = if (u.fem) femOne(c) else UNITS.getValue(c)[1]
        val two = if (u.fem) "две" else "два"
        if (v.frac == 0) return words(v.whole, c, one, two) + " " + noun(v.whole, c, u)
        if (half(v) && v.whole == 1L && c == Case.N) return (if (u.fem) "полторы " else "полтора ") + u.few
        if (half(v) && v.whole > 1) return words(v.whole, c, one, two) + " с половиной " + noun(v.whole, c, u)
        return fraction(v, if (c == Case.N) c else Case.G) + " " + u.few
    }

    private fun noun(n: Long, c: Case, u: Measure) = when {
        c == Case.N -> if (ends1(n)) u.one else if (ends234(n)) u.few else u.many
        c != Case.G && u.many in OBLIQUE -> OBLIQUE.getValue(u.many)[(if (c == Case.P) 2 else 0) + if (ends1(n)) 0 else 1]
        ends1(n) -> u.few
        else -> u.many
    }

    /** «две целых четыре десятых»; «до двух целых четырёх десятых». */
    private fun fraction(v: Value, c: Case): String {
        var f = v.frac
        var d = v.digits
        if (d == 2 && f % 10 == 0) { f /= 10; d = 1 }
        val name = when (d) { 1 -> "десят"; 2 -> "сот"; else -> "тысячн" }
        val end = if (c == Case.N) "ая" else "ой"
        fun w(n: Long) = words(n, c, femOne(c), "две")
        return w(v.whole) + " цел" + (if (ends1(v.whole)) end else "ых") + " " + w(f.toLong()) + " " + name + if (ends1(f.toLong())) end else "ых"
    }

    /** Число без знака единицы: род и падеж подсказывает следующее слово. */
    private fun plain(v: Value, nextWord: String, base: Case): String {
        val next = if (nextWord.length < 3 || nextWord in NOT_NOUN) "" else nextWord
        fun ends(vararg e: String) = next.isNotEmpty() && e.any { next.endsWith(it) }
        val c = when {
            ends("ами", "ями") -> Case.I
            ends("ам", "ям") -> Case.D
            ends("ах", "ях") -> Case.P
            else -> base
        }
        val fem = if (c == Case.N) ends("ы", "и", "ые", "ие") else false
        if (half(v) && v.whole == 1L && c == Case.N) return if (fem) "полторы" else "полтора"
        val one = when {
            c == Case.N && ends("а", "я") -> "одна"
            c == Case.N && ends("у", "ю") -> "одну"
            c == Case.N && ends("о", "е") -> "одно"
            c == Case.G && ends("ы", "и", "ой", "ей") -> "одной"
            else -> UNITS.getValue(c)[1]
        }
        if (v.frac == 0) return words(v.whole, c, one, if (fem) "две" else "два")
        if (half(v) && v.whole > 1) return words(v.whole, c, one, if (fem) "две" else "два") + " с половиной"
        return fraction(v, if (c == Case.N) c else Case.G)
    }

    private fun tidy(src: String) = src
        .replace(Regex("[\"«»“”„]"), "")
        .replace(Regex("\\s*\\(\\s*"), ", ").replace(Regex("\\s*\\)"), ",")
        .replace(Regex("\\s+[—–-]+\\s+"), ", ").replace(Regex("\\s*—\\s*"), ", ")
        .replace(Regex("\\s*=\\s*"), " равно ").replace(Regex("(?<=[$L])/(?=[$L])"), " ")
        .replace(Regex("\\s+([,.!?:;…])"), "$1")
        .replace(Regex(",(?:\\s*,)+"), ",").replace(Regex(",\\s*([.!?:;])"), "$1")
        .replace(Regex("(?<=[.!?])\\s*\\.(?!\\.)"), "")
        .replace(Regex("^[\\s,.;:]+|[\\s,;:]+$"), "")
        .replace(Regex("\\s+"), " ").trim()
}
