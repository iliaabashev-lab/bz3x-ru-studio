package ru.bz3x.assistant.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LearnedTest {
    private var now = 1_800_000_000_000L
    private val w = Learned { now }
    private val car = "com.gxatek.cockpit.carsettings"

    @Test fun batchAndCache() {
        assertTrue(w.want(car, "座椅迎宾"))
        assertFalse("второй раз не ставится", w.want(car, "座椅 迎宾"))
        assertTrue(w.want(car, "剩余80公里"))
        assertTrue("сначала копится", w.batch().isEmpty())
        now += 5_000
        val sent = w.batch()
        assertEquals(listOf("座椅迎宾", "剩余{1}公里"), sent)
        assertEquals(2, w.accept(sent, listOf("Приветствие сиденья", "Осталось {1} км")))
        assertEquals("Приветствие сиденья", w.tr("座椅迎宾"))
        assertEquals("другое число, запроса нет", "Осталось 35 км", w.tr("剩余 35 公里"))
        assertFalse(w.want(car, "剩余12公里"))
        // После перезагрузки перевод берётся с диска.
        val t = Learned { now }
        t.load(w.dump().lineSequence())
        assertEquals("Осталось 7 км", t.tr("剩余7公里"))
        assertFalse(t.want(car, "座椅迎宾"))
    }

    @Test fun badAnswersStayChinese() {
        val list = listOf("迎宾灯", "座椅", "剩余5公里", "香氛")
        list.forEach { w.want(car, it) }
        now += 5_000
        assertEquals(0, w.accept(w.batch(), listOf("迎宾灯", "Сиденье водителя переднего ряда с полной регулировкой", "Осталось км", null)))
        for (x in list) assertNull(w.tr(x))
        assertFalse("неделю не переспрашивается", w.want(car, "迎宾灯"))
        now += 8 * 86_400_000L
        assertTrue(w.want(car, "迎宾灯"))
    }

    @Test fun nothingPrivateLeaves() {
        for (p in listOf("com.gxatek.cockpit.btcall", "com.tencent.mm", "com.gxatek.cockpit.messagecenter", "com.syncore.localmusic", "com.iflytek.autofly.accountcenter", "ru.yandex.yandexnavi", "com.gxatek.cockpit.gallery"))
            assertFalse(p, w.want(p, "座椅迎宾"))
        assertFalse("номер телефона", w.want(car, "拨打13800138000"))
        assertFalse("слишком длинно", w.want(car, "座".repeat(61)))
        assertFalse("два абзаца", w.want(car, "座椅\n迎宾"))
        assertFalse("иероглифов нет", w.want(car, "Сиденье 5"))
    }

    @Test fun limits() {
        for (i in 0 until 45) w.want(car, "座椅" + (0x4e00 + i).toChar())
        now += 5_000
        assertEquals(Learned.BATCH, w.batch().size)
        assertTrue("не чаще раза в минуту", w.batch().isEmpty())
        val long = Learned { now }
        for (i in 0 until 20) long.want(car, "座".repeat(59) + (0x4e00 + i).toChar())
        now += 5_000
        assertTrue("порция не длиннее, чем примет облако", long.batch().let { it.size in 10..14 && it.sumOf(String::length) <= 850 })
        now += 60_000
        assertEquals(Learned.BATCH, w.batch().size)
        w.failed()
        now += 299_000
        assertTrue("после отказа пауза", w.batch().isEmpty())
        now += 2_000
        assertFalse(w.batch().isEmpty())
        w.failed(7200)
        now += 3_600_000
        assertTrue("облако попросило два часа", w.batch().isEmpty())
        var n = 0
        repeat(3000) { now += 60_000; if (now % 86_400_000L < 60_000) n = 0; if (w.batch().isNotEmpty()) n++; assertTrue("в сутки не больше 40", n <= 40) }
    }
}
