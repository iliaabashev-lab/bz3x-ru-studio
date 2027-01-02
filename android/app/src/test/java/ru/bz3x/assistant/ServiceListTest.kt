package ru.bz3x.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceListTest {
    private val own = "ru.bz3x.assistant/ru.bz3x.assistant.CarUi"
    private val others = "com.artconcepts.keys/.KeyService:com.gxa.car.power/com.gxa.car.power.PowerA11y"

    @Test fun othersStay() {
        assertEquals("$others:$own", ServiceList.with(others, own))
        assertEquals("повторный вызов ничего не меняет", "$others:$own", ServiceList.with("$others:$own", own))
        assertEquals("короткая запись это та же служба", "ru.bz3x.assistant/.CarUi:$others", ServiceList.with("ru.bz3x.assistant/.CarUi:$others", own))
        assertEquals(others, ServiceList.without("com.artconcepts.keys/.KeyService:ru.bz3x.assistant/.CarUi:com.gxa.car.power/com.gxa.car.power.PowerA11y", own))
    }

    @Test fun emptyList() {
        for (x in listOf(null, "", "null")) {
            assertFalse(ServiceList.has(x, own))
            assertEquals(own, ServiceList.with(x, own))
        }
        assertEquals("", ServiceList.without(own, own))
        assertTrue(ServiceList.has("a/.B:$own", own))
        assertFalse("похожее имя", ServiceList.has("ru.bz3x.assistant/.CarUi2", own))
    }
}
