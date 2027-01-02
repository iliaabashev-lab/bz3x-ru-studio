package ru.bz3x.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.bz3x.assistant.car.CarActions
import java.util.Calendar
import java.util.GregorianCalendar

class RouterTest {
    private val clock = GregorianCalendar(2027, Calendar.JANUARY, 2, 14, 5)

    private fun show(phrase: String): String = when (val r = OfflineCommandRouter.route(phrase, clock)) {
        is Route.Local -> r.actions.joinToString("; ")
        is Route.Say -> "say: ${r.text}"
        is Route.Cancel -> "cancel"
        is Route.TurnOff -> "off"
        is Route.Repeat -> "repeat"
        is Route.Profile -> "profile ${r.field}=${r.value}"
        is Route.Cloud -> "cloud"
        is Route.Junk -> "junk"
    }

    /** Строки «фраза => действия». Все расхождения печатаются разом. */
    private fun table(text: String) {
        val bad = text.trimIndent().lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val (phrase, want) = line.split("=>").map { it.trim() }
            val got = show(phrase)
            if (got == want) null else "$phrase\n   ждали $want\n   вышло $got"
        }
        assertTrue(bad.joinToString("\n", "\n"), bad.isEmpty())
    }

    @Test fun climate() = table("""
        Включи климат => climate_power on
        выключи климат => climate_power off
        включи печку => climate_power on
        Той, сделай двадцать два градуса => climate_temp 22
        поставь 22 => climate_temp 22
        поставь температуру двадцать три с половиной => climate_temp 23.5
        поставь водителю 21 градус => climate_temp 21 driver
        пассажиру двадцать четыре градуса => climate_temp 24 passenger
        сделай 40 градусов => say: Могу поставить от 18 до 32 градусов
        теплее => climate_temp_step 1
        сделай потеплее на три градуса => climate_temp_step 3
        похолоднее на два градуса => climate_temp_step -2
        прибавь температуру => climate_temp_step 1
        мне холодно => climate_temp_step 2
        жарко => climate_temp_step -2
        включи кондиционер => climate_ac on
        кондиционер => climate_ac on
        выруби кондей => climate_ac off
        климат на автомат => climate_auto on
        включи авто климат => climate_auto on
        синхронизируй климат => climate_sync on
        раздельный климат => climate_sync off
        включи рециркуляцию => climate_recirc on
        выключи рециркуляцию => climate_recirc off
        дай свежий воздух => climate_recirc off
        перекрой воздух с улицы => climate_recirc on
        вентилятор на пять => climate_fan 5
        вентилятор на максимум => climate_fan 7
        дуй посильнее => climate_fan_step 1
        сделай вентилятор потише => climate_fan_step -1
        обдув в ноги => climate_flow feet
        дуй в лицо и ноги => climate_flow face_feet
        направь воздух на стекло => climate_flow windshield
        включи обдув лобового => climate_defrost_front on
        стёкла запотели => climate_defrost_front on
        выключи обогрев лобового стекла => climate_defrost_front off
        включи обогрев заднего стекла => climate_defrost_rear on
        включи подогрев зеркал => climate_defrost_rear on
        очисти воздух => climate_purify on
        включи ионизатор => climate_ion on
    """)

    @Test fun seats() = table("""
        включи подогрев => seat_heat 2 driver
        включи подогрев сидений => seat_heat 2 driver
        подогрев сиденья на три => seat_heat 3 driver
        подогрев на максимум => seat_heat 3 driver
        подогрей пассажиру сиденье на единицу => seat_heat 1 passenger
        выключи подогрев сиденья => seat_heat 0 driver
        включи подогрев обоих сидений => seat_heat 2 both
        включи вентиляцию сиденья => seat_vent 2 driver
        выключи вентиляцию сидений => seat_vent 0 driver
        подогрев сиденья на пять => say: Могу поставить от одного до трёх
        включи подогрев задних сидений => say: Извините, задними сиденьями управлять не могу
        включи подогрев руля => wheel_heat on
        подогрев руля => wheel_heat on
        согрей руль => wheel_heat on
        выключи обогрев руля => wheel_heat off
        включи подогрев сиденья и руля => seat_heat 2 driver; wheel_heat on
        поставь сиденье в первое положение => seat_memory 1
        память сиденья два => seat_memory 2
        посадка номер три => seat_memory 3
    """)

    @Test fun body() = table("""
        открой окно => window 100 driver
        закрой окно => window 0 driver
        закрой все окна => window 0 all
        закрой окна => window 0 all
        открой окно пассажира => window 100 passenger
        открой задние окна => window 100 rear
        открой заднее левое окно => window 100 rear_left
        приоткрой окно => window 15 driver
        открой окно наполовину => window 50 driver
        открой окно на тридцать процентов => window 30 driver
        опусти стекло => window 100 driver
        подними стекло водителя => window 0 driver
        проветри салон => window 15 all
        открой шторку => sunshade 100
        закрой шторку => sunshade 0
        открой шторку на 40% => sunshade 40
        стоп шторка => sunshade_stop
        открой багажник => trunk open
        закрой багажник => trunk close
        закрой двери => doors_lock on
        открой двери => doors_lock off
        заблокируй машину => doors_lock on
        открой лючок => charge_port_open
        открой порт зарядки => charge_port_open
        закрой лючок => say: Лючок закрывается только рукой
        сложи зеркала => mirrors_fold on
        разложи зеркала => mirrors_fold off
        включи антиблик => mirrors_antiglare on
        включи подсветку => ambient on
        выключи подсветку => ambient off
        сделай подсветку синей => ambient_color синий
        подсветка красная => ambient_color красный
        подсветку на 50 процентов => ambient_level 50
        включи свет в салоне => cabin_light on
        выключи свет => cabin_light off
        включи фары => headlights low
        фары в авто => headlights auto
        включи габариты => headlights position
        выключи фары => headlights off
    """)

    @Test fun driveAndScreen() = table("""
        включи режим эко => drive_mode eco
        спортивный режим => drive_mode sport
        поставь комфортный режим => drive_mode comfort
        рекуперация сильная => regen high
        поставь слабую рекуперацию => regen low
        выключи рекуперацию => regen off
        включи автохолд => auto_hold on
        выключи автоудержание => auto_hold off
        покажи камеры => cameras_360 on
        включи круговой обзор => cameras_360 on
        убери камеры => cameras_360 off
        включи беспроводную зарядку => wireless_charge on
        сделай экран ярче => screen_brightness_step 20
        экран темнее => screen_brightness_step -20
        яркость экрана 70 процентов => screen_brightness 70
        яркость на максимум => screen_brightness 100
        выключи экран => screen_power off
        погаси экран => screen_power off
        включи экран => screen_power on
    """)

    @Test fun media() = table("""
        громче => volume_step 10
        сделай потише => volume_step -10
        громкость 30 => volume 30
        громкость на тридцать процентов => volume 30
        сделай громче на 20 => volume_step 20
        выключи звук => volume_mute on
        включи звук => volume_mute off
        пауза => media pause
        выключи музыку => media pause
        включи музыку => media play
        следующий трек => media next
        дальше => media next
        включи другую песню => media next
        предыдущая песня => media prev
        что играет => now_playing
        включи блютуз => bluetooth on
        выключи вай-фай => wifi off
        открой ютуб => open_app ютуб
        включи радио => open_app радио
        позвони Маше => call Маше
        Поехали домой => navigate дом
        поехали на работу => navigate работа
        проложи маршрут до улицы Кирова 12 => navigate улицы Кирова 12
        найди ближайшую заправку => navigate заправку
        найди зарядку рядом => navigate зарядку
        найди зону отдыха => navigate зону отдыха
    """)

    @Test fun status() = table("""
        какой заряд => car_status battery
        сколько осталось заряда => car_status battery
        какой запас хода => car_status range
        сколько километров проеду => car_status range
        давление в шинах => car_status tires
        какой пробег => car_status odometer
        с какой скоростью едем => car_status speed
        сколько градусов за бортом => car_status outside
        который час => say: Сейчас 14:05
        сколько времени => say: Сейчас 14:05
        какой сегодня день => say: Сегодня суббота, 2 января
        какое сегодня число => say: Сегодня суббота, 2 января
    """)

    @Test fun several() = table("""
        закрой окна и включи кондиционер => window 0 all; climate_ac on
        включи климат и подогрев руля => climate_power on; wheel_heat on
        включи кондиционер, сделай 21 градус => climate_ac on; climate_temp 21
        открой окно водителя и пассажира => window 100 front
        сделай 22 градуса и громкость 40 => climate_temp 22; volume 40
        включи подогрев руля и поставь 22 градуса => wheel_heat on; climate_temp 22
        закрой все окна и открой шторку => window 0 all; sunshade 100
        закрой все окна, а ещё открой шторку => window 0 all; sunshade 100
        Включи климат, сделай двадцать два с половиной градуса и громкость тридцать. => climate_power on; climate_temp 22.5; volume 30
        включи кондиционер сделай 21 градус => climate_ac on; climate_temp 21
        сделай 22 градуса, громкость 40 => climate_temp 22; volume 40
        закрой окна, двери => window 0 all; doors_lock on
        открой окно водителя закрой окно пассажира => window 100 driver; window 0 passenger
        включи подогрев сиденья, руля => seat_heat 2 driver; wheel_heat on
        включи, пожалуйста, кондиционер => climate_ac on
        Слушай, сделай потеплее, мне холодно => climate_temp_step 1
        громче, громче, громче => volume_step 10
        поехали домой и включи музыку => navigate дом; media play
        проложи маршрут до улицы Мира и Ленина => navigate улицы Мира и Ленина
        поставь 21,5 градуса, водителю => climate_temp 21.5 driver
        закрой окна, включи песню группы кино => cloud
        сделай 40 градусов и громкость 20 => say: Могу поставить от 18 до 32 градусов
    """)

    /** Погода никогда не трогает климат, климат никогда не ждёт сеть. */
    @Test fun weatherIsNotClimate() {
        table("""
            какая температура на улице => cloud
            сколько градусов на улице => cloud
            сколько градусов в городе => cloud
            сколько градусов снаружи => cloud
            будет ли дождь => cloud
            какая максимальная температура завтра => cloud
            завтра будет теплее => cloud
            на улице холодно => cloud
            завтра жарко => cloud
            минимальная температура ночью => cloud
            какой ветер => cloud
            а завтра => cloud
            а с каким счётом => cloud
            поставь 22 => climate_temp 22
            сделай теплее => climate_temp_step 1
            жарко => climate_temp_step -2
            сколько заряд => car_status battery
            давление в шинах => car_status tires
            температура за бортом => car_status outside
            на улице холодно, включи печку => climate_power on
            дай свежий воздух с улицы => climate_recirc off
        """)
        val r = OfflineCommandRouter.route("какая температура на улице", clock) as Route.Cloud
        assertEquals("без связи отвечает датчик машины", listOf("car_status outside"), r.local.map { it.toString() })
        assertEquals(0, (OfflineCommandRouter.route("какая завтра температура", clock) as Route.Cloud).local.size)
    }

    @Test fun cloud() = table("""
        какая погода завтра => cloud
        какой курс доллара => cloud
        кто выиграл вчерашний матч => cloud
        сколько стоит замена масла в кондиционере => cloud
        расскажи анекдот => cloud
        включи кондиционер если станет жарко => cloud
        закрой окна когда приедем => cloud
        сколько градусов завтра на улице => cloud
        сколько будет двенадцать умножить на семь => cloud
        закрой окна и расскажи новости => cloud
        почему не работает подогрев сиденья => cloud
        сколько километров до Москвы => cloud
        найди рецепт борща => cloud
        включи песню группы кино => cloud
    """)

    @Test fun dialog() = table("""
        отмена => cancel
        стоп => cancel
        не надо => cancel
        не открывай окно => cancel
        выключись => off
        повтори => repeat
        спасибо => say: Пожалуйста, обращайтесь
        эм ну => junk
        а => junk
        мой дом улица Кирова 12 => profile home=улица Кирова 12
        веди через 2гис => profile navigator=2gis
    """)

    @Test fun everyLocalActionIsValid() {
        val phrases = "включи климат|сделай 22 градуса|теплее|вентилятор на 3|обдув в ноги|включи подогрев|открой окно|открой шторку|открой багажник|закрой двери|" +
            "посадка 2|сделай подсветку синей|подсветка 50 процентов|включи фары|режим спорт|рекуперация средняя|экран ярче|громкость 20|громче|пауза|открой карты|какой заряд"
        for (p in phrases.split('|')) {
            val r = OfflineCommandRouter.route(p, clock)
            assertTrue(p, r is Route.Local)
            (r as Route.Local).actions.forEach { assertNull("$p: $it", CarActions.check(it)) }
        }
    }

    @Test fun offlineFallbackIsOfferedOnlyWithoutCondition() {
        val a = OfflineCommandRouter.route("слыш включи кондиционер братан родной", clock)
        assertTrue(a is Route.Cloud && a.local.single().name == "climate_ac")
        val b = OfflineCommandRouter.route("включи кондиционер если станет жарко", clock)
        assertEquals(0, (b as Route.Cloud).local.size)
    }
}
