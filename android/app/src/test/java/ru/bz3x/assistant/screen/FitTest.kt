package ru.bz3x.assistant.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FitTest {
    private val screen = Box(0, 0, 1920, 1080)
    private fun word(ink: Box, home: Box = screen, box: Box = ink, button: Box? = null, id: String = "", size: Float = 28f, state: Int = Word.ON) =
        Word("座椅加热", box, ink, size, 33f, home, "app", id, "android.widget.TextView", state, button, "Подогрев сидений")

    /** Замена StaticLayout: знак шириной 0,55 кегля, строка высотой 1,17 кегля, перенос только по пробелам. */
    private fun fits(text: String, w: Int, h: Int) = { size: Float, rows: Int ->
        val at = size * 0.55f
        var lines = 1
        var x = 0f
        for (p in text.split(' ')) { val need = p.length * at; if (x > 0 && x + at + need > w) { lines++; x = need } else x += need + if (x > 0) at else 0f }
        text.split(' ').all { it.length * at <= w } && lines <= rows && rows.coerceAtMost(lines) * size * 1.17f <= h * 1.04f
    }

    @Test fun longTextInNarrowBox() {
        // Одна строка при полном кегле не входит: две строки крупнее, чем одна мелкая.
        val two = Fit.best(28f, 16f, 3, fits("Подогрев сидений", 150, 70))
        assertEquals(2, two.rows)
        assertFalse(two.cut)
        assertTrue(two.size > 25f)
        // Высоты на вторую строку нет: уменьшается кегль.
        val one = Fit.best(28f, 16f, 1, fits("Подогрев сидений", 170, 36))
        assertEquals(1, one.rows)
        assertTrue(one.size in 18.5f..19.4f)
        // Не входит совсем: наименьший кегль и многоточие, за рамку текст не выйдет.
        val cut = Fit.best(28f, 16f, 1, fits("Вентиляция сидений водителя", 90, 36))
        assertTrue(cut.cut)
        assertEquals(16f, cut.size, 0f)
        // Короткое остаётся в размере завода.
        assertEquals(28f, Fit.best(28f, 16f, 3, fits("Звук", 150, 40)).size, 0f)
    }

    @Test fun sides() {
        val row = Box(100, 100, 900, 180)
        assertEquals(Fit.Side.START, Fit.place(word(Box(130, 125, 242, 158), row), emptyList(), emptyList(), screen).side)
        assertEquals(Fit.Side.END, Fit.place(word(Box(770, 125, 882, 158), row), emptyList(), emptyList(), screen).side)
        val btn = Box(100, 100, 300, 180)
        val c = Fit.place(word(Box(144, 123, 256, 156), btn, button = btn), emptyList(), emptyList(), screen)
        assertEquals(Fit.Side.CENTER, c.side)
        assertTrue("место берётся внутри кнопки", btn.holds(c.cell))
        assertEquals("центр не съехал", 200, c.cell.cx)
        assertTrue(c.cell.w > 180)
    }

    @Test fun neighboursStop() {
        val row = Box(0, 0, 800, 80)
        val w = word(Box(20, 20, 132, 53), row)
        val switch = Box(300, 10, 400, 70)
        assertEquals(296, Fit.place(w, listOf(w.box, switch), emptyList(), screen).cell.r)
        // Стрелка внутри самого элемента снята со снимка и остаётся открытой.
        val spin = word(Box(20, 20, 132, 53), row, box = Box(0, 0, 260, 80))
        assertTrue(Fit.place(spin, emptyList(), emptyList(), screen, padR = 50).cell.r <= 210)
        // За край своего окна перевод не выходит.
        assertEquals(200, Fit.place(word(Box(20, 20, 132, 53), screen), emptyList(), emptyList(), Box(0, 0, 200, 300)).cell.r)
    }

    /** Переводы одного окна друг на друга не ложатся, как бы тесно ни стояли надписи. */
    @Test fun neverOverlap() {
        val rnd = Random(5)
        repeat(300) {
            val words = ArrayList<Word>()
            repeat(40) {
                val l = rnd.nextInt(0, 1700)
                val t = rnd.nextInt(0, 1000)
                val b = Box(l, t, l + rnd.nextInt(20, 220), t + rnd.nextInt(20, 70))
                if (words.none { it.ink.hits(b) }) words += word(b, if (rnd.nextBoolean()) screen else b.grow(40).cut(screen))
            }
            val solid = words.map { it.box }
            val places = words.map { Fit.place(it, solid, words, screen) }
            for (i in words.indices) {
                assertTrue("китайские буквы закрыты целиком", places[i].cell.holds(words[i].ink) && places[i].room.holds(places[i].cell))
                for (j in 0 until i) assertFalse("${words[i].ink} и ${words[j].ink}", places[i].room.hits(places[j].room))
            }
        }
    }

    @Test fun sameSpotIsDrawnOnce() {
        val a = Box(10, 10, 100, 40)
        assertEquals(setOf(0), Fit.spare(listOf(a, a, Box(200, 10, 300, 40))))
        assertEquals(emptySet<Int>(), Fit.spare(listOf(a, Box(100, 10, 190, 40))))
    }

    @Test fun roles() {
        val b = Box(100, 100, 220, 133)
        assertEquals(Role.BUTTON, Fit.role(word(b, button = Box(80, 80, 240, 150))))
        assertEquals(Role.TITLE, Fit.role(word(b, id = "com.gxa:id/tv_title")))
        assertEquals(Role.NOTE, Fit.role(word(b, id = "com.gxa:id/tv_desc")))
        assertEquals(Role.BODY, Fit.role(word(b)))
    }
}
