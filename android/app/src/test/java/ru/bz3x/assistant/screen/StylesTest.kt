package ru.bz3x.assistant.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StylesTest {
    private val b = Box(0, 0, 100, 30)
    private fun word(text: String, state: Int = Word.ON, id: String = "com.gxa:id/tab") = Word(text, b, b, 28f, 33f, b, "app", id, "TextView", state)
    private val grey = Style(0xFF2C303A.toInt(), 0xFF999999.toInt(), radius = 12)
    private val blue = Style(0xFF0078D4.toInt(), Tint.WHITE, radius = 12)

    /** Вид берётся только у самой надписи: соседняя, даже того же элемента, своих цветов не одалживает. */
    @Test fun onlyOwnLook() {
        val s = Styles()
        assertNull(s.find(word("座椅"), true))
        s.learn(word("座椅"), true, grey)
        assertEquals(grey, s.find(word("座椅"), true))
        assertNull("чужие цвета за свои не выдаются", s.find(word("灯光"), true))
        assertNull(s.again(word("灯光"), true, grey.bg))
        assertNull("выбранная выглядит иначе", s.find(word("座椅", Word.ON or Word.SELECTED), true))
        assertNull("и ночь с днём тоже", s.find(word("座椅"), false))
    }

    /** Приложение не сообщает, что вкладка выбрана: помнятся оба её вида. */
    @Test fun bothLooksOfOneTab() {
        val s = Styles()
        s.learn(word("座椅"), true, grey)
        s.learn(word("座椅"), true, blue)
        assertEquals(blue, s.find(word("座椅"), true))
        assertEquals(grey, s.again(word("座椅"), true, grey.bg))
        assertEquals(blue, s.again(word("座椅"), true, blue.bg))
        assertNull(s.again(word("座椅"), true, Tint.WHITE))
        s.learn(word("座椅"), true, grey)
        assertEquals(blue, s.again(word("座椅"), true, blue.bg))
    }

    @Test fun survivesRestart() {
        val s = Styles()
        s.learn(word("座椅"), true, Style(0xFF102030.toInt(), 0xFFAABBCC.toInt(), 0xFF203040.toInt(), true, 14, 3, 44, bold = true))
        assertTrue(s.dirty)
        val text = s.dump()
        assertFalse(s.dirty)
        val t = Styles()
        t.load((text + "\nоборванная стр\nx\tzz\tyy\t1\t1\t1\t1\t1\t1\t1").lineSequence())
        assertEquals(s.find(word("座椅"), true), t.find(word("座椅"), true))
        assertEquals(1, t.size)
    }

    @Test fun bounded() {
        val s = Styles(50)
        for (i in 0 until 500) s.learn(word("字", id = "id$i"), true, grey)
        assertEquals(50, s.size)
    }
}
