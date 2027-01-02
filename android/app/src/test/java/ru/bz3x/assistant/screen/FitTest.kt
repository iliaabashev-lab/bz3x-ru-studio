package ru.bz3x.assistant.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FitTest {
    private val screen = Box(0, 0, 1920, 1080)
    private fun word(ink: Box, home: Box = screen, box: Box = ink, button: Box? = null, id: String = "", size: Float = 28f, state: Int = Word.ON, exact: Boolean = true) =
        Word("座椅加热", box, ink, size, 33f, home, "app", id, "android.widget.TextView", state, button, "Подогрев сидений", exact)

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
        assertEquals("до края кнопки остаётся поле", 180, c.cell.w)
    }

    /** Подложка не выходит за кнопку: её край и скругление остаются видны. */
    @Test fun staysInsideButton() {
        val card = Box(0, 0, 900, 400)
        val btn = Box(100, 100, 208, 172)
        val p = Fit.place(word(Box(126, 122, 182, 150), card, btn, btn), emptyList(), emptyList(), screen)
        assertEquals(Fit.Side.CENTER, p.side)
        assertTrue("${p.cell}", p.cell.l >= 104 && p.cell.r <= 204)
        assertEquals(154, p.cell.cx)
        // Кнопка шире карточки не делает места больше.
        assertTrue(Fit.place(word(Box(126, 122, 182, 150), btn, btn, btn), emptyList(), emptyList(), screen).cell.w in 90..104)
    }

    /** Элемент не сказал, где буквы: в кнопке они по центру, в строке слева. */
    @Test fun unknownInk() {
        val btn = Box(60, 234, 320, 322)
        assertEquals(Fit.Side.CENTER, Fit.place(word(btn, screen, btn, btn, exact = false), emptyList(), emptyList(), screen).side)
        val line = Box(60, 400, 320, 440)
        assertEquals(Fit.Side.START, Fit.place(word(line, screen, line, exact = false), emptyList(), emptyList(), screen).side)
    }

    /** Значок с одной стороны надписи по центру убавляет место с обеих, центр не съезжает. */
    @Test fun centreStaysCentred() {
        val btn = Box(60, 234, 320, 322)
        val ink = Box(158, 262, 222, 294)
        val p = Fit.place(word(ink, screen, btn, btn), emptyList(), emptyList(), screen)
        val c = Fit.cell(p, ink, Box(140, 236, 318, 320))
        assertEquals(190, c.cx)
        assertEquals(140, c.l)
        assertTrue(c.holds(ink))
        // Слева направо места столько, сколько есть.
        val row = Fit.place(word(Box(20, 20, 132, 53), Box(0, 0, 800, 80)), emptyList(), emptyList(), screen)
        assertEquals(300, Fit.cell(row, Box(20, 20, 132, 53), Box(4, 10, 300, 70)).r)
    }

    @Test fun shortForms() {
        assertEquals("Выкл.", Fit.short("Выключить"))
        assertEquals(null, Fit.short("Сиденья"))
    }

    @Test fun sizeByInk() {
        assertEquals(32f, Fit.size("座椅", Box(0, 0, 62, 30)), 1.5f)
        assertEquals(28f, Fit.size("5G网络", Box(0, 0, 86, 27)), 2.5f)
        // Две строки по четыре знака.
        assertEquals(30f, Fit.size("智能座椅通风加热", Box(0, 0, 118, 68)), 4f)
    }

    /** Строки одна под другой делятся по высоте: длинному переводу остаётся вся ширина. */
    @Test fun linesKeepWidth() {
        val a = word(Box(36, 160, 164, 192))
        val b = word(Box(36, 212, 108, 236))
        assertEquals(1920, Fit.room(a, listOf(a, b), screen).r)
        assertEquals(1920, Fit.room(b, listOf(a, b), screen).r)
        assertEquals(202, Fit.room(a, listOf(a, b), screen).b)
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

    /** Поверх картинки с камеры место только у самих иероглифов. */
    @Test fun nearOverCamera() {
        val ink = Box(900, 500, 980, 530)
        val c = Fit.near(Box(100, 400, 1800, 700), ink)
        assertTrue(c.holds(ink))
        assertTrue(c.w <= ink.w * 2 && c.h <= ink.h * 2)
        assertEquals(ink, Fit.near(ink, ink))
    }
}
