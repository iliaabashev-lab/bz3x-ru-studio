package ru.bz3x.assistant.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.bz3x.assistant.voice.Lines

class CarLogicTest {
    private fun a(name: String, v: Double? = null, on: Boolean? = null, zone: String = "", text: String = "") = CarAction(name, v, on, zone, text)

    @Test fun rangesAreStrict() {
        assertNull(CarActions.check(a("climate_temp", 22.0)))
        assertNotNull(CarActions.check(a("climate_temp", 15.0)))
        assertNotNull(CarActions.check(a("climate_temp", 33.0)))
        assertNotNull(CarActions.check(a("climate_temp")))
        assertNotNull(CarActions.check(a("seat_heat", 4.0)))
        assertNotNull(CarActions.check(a("window", 101.0)))
        assertNotNull(CarActions.check(a("window", 50.0, zone = "roof")))
        assertNotNull(CarActions.check(a("climate_ac")))
        assertNotNull(CarActions.check(a("reboot")))
        assertNotNull(CarActions.check(a("trunk", text = "explode")))
        assertNotNull(CarActions.check(a("navigate")))
    }

    @Test fun movingCarRefusesDangerousThings() {
        val danger = listOf(
            a("trunk", text = "open"), a("trunk", text = "close"), a("mirrors_fold", on = true), a("seat_memory", 1.0),
            a("doors_lock", on = false), a("charge_port_open"), a("headlights", text = "off"),
        )
        for (x in danger) {
            assertEquals("$x", Lines.PARK, SafetyGate.refuse(x, 4))
            assertNull("$x", SafetyGate.refuse(x, 3))
            assertNull("$x", SafetyGate.refuse(x, 0))
            assertEquals("$x", Lines.NO_SPEED, SafetyGate.refuse(x, null))
        }
        for (x in listOf(a("trunk", text = "stop"), a("mirrors_fold", on = false), a("doors_lock", on = true), a("climate_ac", on = true), a("window", 100.0)))
            assertNull("$x", SafetyGate.refuse(x, 90))
    }

    @Test fun unitsFollowTheFirmware() {
        assertEquals(0, Units.tempByte(18.0).toInt())
        assertEquals(8, Units.tempByte(22.0).toInt())
        assertEquals(9, Units.tempByte(22.5).toInt())
        assertEquals(28, Units.tempByte(32.0).toInt())
        assertEquals(0, Units.tempByte(16.0).toInt())
        assertEquals(200f, Units.windowPos(100.0), 0f)
        assertEquals(60f, Units.windowPos(30.0), 0f)
        assertEquals(10, Units.brightness(0.0))
        assertEquals(255, Units.brightness(100.0))
        assertEquals(50, Units.brightnessPercent(Units.brightness(50.0)))
        assertEquals(1, Units.ambientLevel(1.0))
        assertEquals(8, Units.ambientLevel(100.0))
        assertEquals(2.4, Units.tireBar(240f)!!, 0.01)
        assertEquals(2.4, Units.tireBar(2.4f)!!, 0.01)
        assertEquals(2.48, Units.tireBar(36f)!!, 0.01)
        assertNull(Units.tireBar(0f))
    }

    @Test fun oneKeyPressIsOneAnswer() {
        val f = KeyFilter()
        assertTrue(f.accept(0, 1000, 0, 1000))       // вниз
        assertFalse(f.accept(0, 1000, 0, 1020))      // то же нажатие через вторую службу
        assertFalse(f.accept(0, 1000, 1, 1500))      // автоповтор
        assertFalse(f.accept(1, 1000, 0, 1900))      // отпустили через 900 мс: не второе нажатие
        assertFalse(f.accept(0, 2100, 0, 1900 + 100 - 750)) // раньше 350 мс после первого
        assertTrue(f.accept(0, 2600, 0, 2600))
        assertTrue(f.accept(1, 4000, 0, 4100))       // служба прислала только отпускание
        assertFalse(f.accept(2, 5000, 0, 6000))
    }

    /** Служба клавиш прислала события без времени нажатия: отпускание узнаётся по порядку. */
    @Test fun releaseWithoutDownTimeIsNotASecondPress() {
        val f = KeyFilter()
        assertTrue(f.accept(0, 0, 0, 1000))
        assertFalse("держал 900 мс", f.accept(1, 0, 0, 1900))
        assertFalse("то же отпускание из второй службы", f.accept(1, 0, 0, 1920))
        assertTrue(f.accept(0, 0, 0, 3000))
        assertFalse(f.accept(1, 0, 0, 3080))
        assertTrue("быстрое второе нажатие", f.accept(0, 0, 0, 3400))
    }

    @Test fun zeroSpeedIsNotTrustedBlindly() {
        // Пустое свойство: сервис отдаёт «0 км/ч» и признак «неверно».
        assertNull(SpeedGate.speed(0, false, null, null))
        assertNull(SpeedGate.speed(0, null, false, null))
        assertNull(SpeedGate.speed(null, null, null, null))
        assertNull(SpeedGate.speed(-9004, true, null, null))
        assertNull("передача D, признака нет", SpeedGate.speed(0, false, false, null))
        assertEquals(0, SpeedGate.speed(0, true, false, null))
        assertEquals(0, SpeedGate.speed(null, null, true, null))
        assertEquals(0, SpeedGate.speed(0, false, null, 0))
        assertEquals("любой источник с движением важнее", 60, SpeedGate.speed(0, true, true, 60))
        assertEquals(50, SpeedGate.speed(50, false, true, 0))
        val open = CarAction("trunk", text = "open")
        assertEquals(Lines.NO_SPEED, SafetyGate.refuse(open, SpeedGate.speed(0, false, null, null)))
        assertEquals(Lines.PARK, SafetyGate.refuse(open, SpeedGate.speed(4, true, null, null)))
        assertNull("климат и музыка скорость не ждут", SafetyGate.refuse(CarAction("climate_temp", 22.0), null))
    }

    @Test fun wireConstants() {
        assertEquals(19, Aidl.Common.ACTIVE)
        assertEquals(3, Aidl.Common.COMMON_SUCCEED)
        assertEquals(9, Aidl.COLORS.size)
        assertEquals(CarActions.ALL.getValue("ambient_color").words, Aidl.COLORS.keys)
    }

    @Test fun backoffGrowsToAMinute() {
        var p = Backoff.FIRST
        val seen = (1..8).map { p.also { x -> p = Backoff.next(x) } }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), seen)
    }
}
