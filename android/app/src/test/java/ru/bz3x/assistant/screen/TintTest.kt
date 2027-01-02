package ru.bz3x.assistant.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Цвета снимаются с нарисованного здесь же экрана, поэтому верный ответ известен точно. */
class TintTest {
    private class Canvas(val w: Int, val h: Int, back: Int) {
        val px = IntArray(w * h) { back }
        fun rect(b: Box, c: Int) { for (y in b.t until b.b) for (x in b.l until b.r) px[y * w + x] = c }
        fun round(b: Box, r: Int, c: Int) {
            for (y in b.t until b.b) for (x in b.l until b.r) {
                val dx = maxOf(b.l + r - x, x - (b.r - 1 - r), 0)
                val dy = maxOf(b.t + r - y, y - (b.b - 1 - r), 0)
                if (dx * dx + dy * dy <= r * r) px[y * w + x] = c
            }
        }
        /** Похоже на иероглифы: штрихи в 3 точки со сглаженными краями. */
        fun glyphs(b: Box, c: Int) {
            for (y in b.t until b.b) for (x in b.l until b.r) {
                val k = when ((x - b.l) % 11) { 4, 5, 6 -> 1f; 3, 7 -> 0.4f; else -> if ((y - b.t) % 13 in 5..6) 1f else 0f }
                if (k > 0f) px[y * w + x] = Tint.mix(px[y * w + x], c, k)
            }
        }
        fun grid() = Grid(0, 0, w, h, px)
    }

    private val night = 0xFF22252E.toInt()
    private val blue = 0xFF0078D4.toInt()
    private val white = Tint.WHITE
    private fun word(ink: Box, box: Box = ink, button: Box? = null) = Word("座椅加热", box, ink, 28f, 33f, box, "app", button = button, ru = "Подогрев")
    private fun near(a: Int, b: Int, d: Int = 9) = assertTrue("%08x и %08x".format(a, b), Tint.far(a, b) <= d)

    @Test fun realColours() {
        val s = Canvas(400, 120, night)
        val btn = Box(40, 20, 240, 100)
        val ink = Box(84, 44, 196, 77)
        s.round(btn, 20, blue)
        s.glyphs(ink, white)
        val look = Tint.look(s.grid(), word(ink, button = btn), btn)!!
        assertTrue(look.seen)
        near(look.style.bg, blue)
        near(look.style.fg, white, 24)
        assertEquals(look.style.bg, look.style.bg2)
        assertTrue("радиус ${look.style.radius}", look.style.radius in 16..24)
        assertTrue(look.style.sure)
        assertTrue("чистый фон тянется до края кнопки", look.free.l <= 48 && look.free.r >= 232)
    }

    @Test fun dimText() {
        // Подпись 60 % белого остаётся подписью, а не становится ярко-белой.
        val note = Tint.over(0x99FFFFFF.toInt(), night)
        val s = Canvas(300, 80, night)
        val ink = Box(20, 20, 200, 53)
        s.glyphs(ink, note)
        val look = Tint.look(s.grid(), word(ink), Box(10, 10, 290, 70))!!
        near(look.style.bg, night)
        near(look.style.fg, note, 20)
    }

    @Test fun gradient() {
        val s = Canvas(400, 80, 0)
        val a = 0xFF0078D4.toInt()
        val b = 0xFF20A0E0.toInt()
        for (x in 0 until 400) s.rect(Box(x, 0, x + 1, 80), Tint.mix(a, b, x / 400f))
        val ink = Box(40, 22, 360, 55)
        s.glyphs(ink, white)
        val st = Tint.look(s.grid(), word(ink, Box(0, 0, 400, 80)), Box(0, 0, 400, 80))!!.style
        assertFalse(st.down)
        near(st.bg, Tint.mix(a, b, 0.14f), 20)
        near(st.bg2, Tint.mix(a, b, 0.86f), 20)
        assertTrue(Tint.same(Tint.mix(a, b, 0.5f), st))
    }

    @Test fun hiddenUnderHeader() {
        val s = Canvas(300, 80, night)
        val ink = Box(20, 20, 200, 53)
        assertFalse("букв на снимке нет", Tint.look(s.grid(), word(ink), ink)!!.seen)
    }

    @Test fun iconStopsTheText() {
        val s = Canvas(500, 80, night)
        val ink = Box(20, 22, 132, 55)
        s.glyphs(ink, white)
        s.rect(Box(440, 25, 460, 50), white)
        val box = Box(0, 0, 480, 80)
        val look = Tint.look(s.grid(), word(ink, box), box)!!
        assertTrue("место до значка: ${look.free}", look.free.r in 425..439)
        assertTrue(look.style.padR >= 41)
    }

    @Test fun contrastIsProtected() {
        for (bg in listOf(night, blue, white, 0xFF31CCBB.toInt(), 0xFF808080.toInt(), 0xFFF5F6FA.toInt())) {
            for (fg in listOf(bg, night, white, blue)) assertTrue(Tint.ratio(Tint.legible(fg, bg, 3.0), bg) >= 3.0)
            assertTrue(Tint.ratio(Tint.text(bg), bg) >= 3.0)
        }
        // Читаемый цвет не меняется.
        assertEquals(white, Tint.legible(white, night, 3.0))
        assertEquals(21.0, Tint.ratio(white, 0xFF000000.toInt()), 0.01)
    }

    @Test fun fallbackPalette() {
        for (night in listOf(true, false)) for (panel in listOf(true, false)) for (role in Role.values()) for (active in listOf(true, false)) {
            val s = Tint.fallback(role, night, panel, active, true)
            assertTrue("$role $night", Tint.ratio(s.fg, s.bg) >= 3.9)
            assertFalse("палитра это не настоящий цвет", s.sure)
        }
        assertEquals(blue, Tint.fallback(Role.BUTTON, true, true, true, true).bg)
        near(Tint.fallback(Role.BUTTON, true, true, false, true).bg, 0xFF2F333E.toInt(), 6)
        val off = Tint.fallback(Role.BODY, true, true, false, false)
        assertTrue("выключенное бледнее", Tint.ratio(off.fg, off.bg) < Tint.ratio(Tint.fallback(Role.NOTE, true, true, false, true).fg, night))
    }

    @Test fun ringSeesNewBackground() {
        val s = Canvas(300, 100, blue)
        val patch = Box(60, 30, 200, 70)
        s.rect(patch, night)
        val (bg, share) = Tint.ring(s.grid(), patch, Box(0, 0, 300, 100))!!
        near(bg, blue)
        assertTrue(share > 0.9f)
        val old = Style(night, Tint.over(0x99FFFFFF.toInt(), night))
        assertFalse(Tint.same(bg, old))
        val now = Tint.recolor(old, bg, null)
        assertFalse(now.sure)
        assertTrue(Tint.ratio(now.fg, now.bg) >= 3.9)
        assertEquals(white, Tint.recolor(old, bg, Style(blue, white)).fg)
    }

    /** Буквы находятся внутри кнопки сами, без подсказки элемента. */
    @Test fun findsGlyphs() {
        val s = Canvas(400, 120, night)
        val btn = Box(40, 20, 300, 108)
        s.round(btn, 14, 0xFF2C303A.toInt())
        val ink = Box(138, 48, 204, 80)
        s.glyphs(ink, white)
        val found = Tint.glyphs(s.grid(), btn)!!
        assertTrue("$found", abs(found.cx - ink.cx) <= 4 && found.grow(5).holds(ink) && ink.grow(5).holds(found))
        assertNull("пустая кнопка", Tint.glyphs(Canvas(400, 120, night).grid(), btn))
    }

    /** Подложка на переходе цвета длиннее китайской надписи: её концы совпадают с фоном под ними. */
    @Test fun longPatchOnGradient() {
        val s = Canvas(800, 100, 0)
        val (a, c) = 0xFF0B3C6F.toInt() to 0xFF1E8FCB.toInt()
        for (x in 0 until 800) s.rect(Box(x, 0, x + 1, 100), Tint.mix(a, c, x / 800f))
        val patch = Box(40, 30, 440, 70)
        val ink = Box(42, 34, 128, 66)
        s.glyphs(ink, white)
        val e = Tint.ends(s.grid(), Style(Tint.mix(a, c, 0.05f), white, Tint.mix(a, c, 0.15f)), patch, ink)
        near(Tint.mix(a, c, 40 / 800f), e.bg)
        near(Tint.mix(a, c, 440 / 800f), e.bg2)
        assertTrue(Tint.match(s.grid(), patch, Box(0, 0, 800, 100), e) > 0.95f)
        assertTrue("чужой фон виден сразу", Tint.match(s.grid(), patch, Box(0, 0, 800, 100), Style(night, white)) < 0.3f)
        // На ровном фоне ничего не меняется.
        val flat = Style(night, white)
        assertEquals(flat, Tint.ends(Canvas(800, 100, night).grid(), flat, patch, ink))
        // Верхушки самих букв за переход не принимаются.
        val light = Canvas(800, 100, 0xFFF0F2F6.toInt())
        light.glyphs(ink, 0xFF0A1532.toInt())
        val plain = Style(0xFFF0F2F6.toInt(), 0xFF0A1532.toInt())
        assertEquals(plain, Tint.ends(light.grid(), plain, Box(40, 33, 190, 67), ink))
    }

    /** Пока перевод не исчез с экрана, цвета с него не снимаются. */
    @Test fun ownTextIsNotSampled() {
        val patch = Box(20, 20, 220, 60)
        val drawn = Canvas(300, 100, night).apply { glyphs(Box(24, 26, 200, 56), white) }.grid()
        val f = Tint.face(drawn, patch, Style(night, white))!!
        assertTrue(Tint.still(f) { x, y -> drawn[x, y] })
        val gone = Canvas(300, 100, night).apply { glyphs(Box(29, 22, 110, 58), white) }.grid()
        assertFalse(Tint.still(f) { x, y -> gone[x, y] })
        assertNull("пустая подложка", Tint.face(Canvas(300, 100, night).grid(), patch, Style(night, white)))
    }

    /** Мелкая надпись среди пустого места: прошлый снимок застал другой экран. Рядом со значком всё верно. */
    @Test fun roomIsRechecked() {
        val s = Canvas(600, 100, night)
        val patch = Box(20, 20, 120, 60)
        s.glyphs(Box(24, 26, 116, 56), white)
        val style = Style(night, white)
        assertTrue(Tint.wider(s.grid(), patch, Box(20, 10, 590, 90), style))
        s.rect(Box(126, 20, 166, 60), blue)
        assertFalse(Tint.wider(s.grid(), patch, Box(20, 10, 590, 90), style))
    }

    /** Отпечатка нет: экран под диалогом узнаётся по иероглифам, другой экран за него не принимается. */
    @Test fun knowsScreenByItsWords() {
        val k = 0.4f
        val boxes = List(4) { Box(40, 20 + it * 60, 170, 50 + it * 60) }
        fun looks(draw: Boolean, back: Int = night): List<Tint.Look?> {
            val s = Canvas(400, 280, Tint.dim(back, k))
            if (draw) for (b in boxes) s.glyphs(b, Tint.dim(white, k))
            return boxes.map { Tint.look(s.grid(), word(it), it) }
        }
        val was = Style(night, white)
        assertEquals(k, Tint.under(looks(true).map { it to was }, 1f)!!, 0.03f)
        assertNull("надписей на местах нет", Tint.under(looks(false).map { it to was }, 1f))
        assertNull("фон совсем другой", Tint.under(looks(true, 0xFFF5F6FA.toInt()).map { it to was }, 1f))
        assertEquals("цвета неизвестны, но все надписи на местах", 0.5f, Tint.under(looks(true).map { it to null }, 0.5f)!!, 0f)
        assertNull("по одной надписи без цветов не судят", Tint.under(looks(true).take(1).map { it to null }, 0.5f))
        near(0xFF336699.toInt(), Tint.dim(Tint.undim(0xFF336699.toInt(), 0.7f), 0.7f))
    }

    /** Бледный и синий текст под затемнением: цвет снимается как без него, правило о контрасте его не осветляет. */
    @Test fun dimmedTextKeepsItsColour() {
        val k = 0.4017f; val back = 0xFF22252E.toInt(); val b = Box(40, 20, 170, 50)
        for (fg in listOf(0xFFA7A8AB.toInt(), 0xFF4DA3E8.toInt(), 0xFF6A6E78.toInt())) {
            val s = Canvas(400, 80, Tint.dim(back, k)); s.glyphs(b, Tint.dim(fg, k))
            val look = Tint.look(s.grid().light(k), word(b), b)!!
            near(Tint.dim(back, k), Tint.dim(look.style.bg, k)); near(Tint.dim(fg, k), Tint.dim(look.style.fg, k))
        }
    }

    @Test fun dialogShade() {
        val a = Canvas(960, 540, night)
        for (i in 0 until 30) a.rect(Box(i * 31, 40 + i * 14, i * 31 + 60, 90 + i * 14), if (i % 2 == 0) blue else white)
        val area = Box(0, 0, 960, 540)
        val print = Tint.print(area, emptyList()) { x, y -> a.px[y * 960 + x] }!!
        assertTrue(print.marks >= 20)
        val dialog = Box(300, 150, 660, 390)
        val k = Tint.through(print, listOf(dialog)) { x, y -> Tint.dim(a.px[y * 960 + x], 0.4f) }
        assertNotNull(k)
        assertEquals(0.4f, k!!, 0.03f)
        assertEquals(1f, Tint.through(print, listOf(dialog)) { x, y -> a.px[y * 960 + x] }!!, 0.01f)
        // Другой экран с тем же фоном: рисунок не совпал, прежние надписи к нему не относятся.
        assertNull(Tint.through(print, listOf(dialog)) { _, _ -> night })
    }

    /** Жирность берётся у самих иероглифов: штрих 5 точек при кегле 44 жирный, 3 точки нет. */
    @Test fun strokeWeight() {
        fun look(stroke: Int): Style {
            val px = IntArray(200 * 60) { 0xFF101010.toInt() }
            for (y in 8 until 52) for (x in 20 until 180) if ((x - 20) % 14 < stroke) px[y * 200 + x] = Tint.WHITE
            val ink = Box(20, 8, 180, 52)
            return Tint.look(Grid(0, 0, 200, 60, px), Word("车辆设置", ink, ink, 44f, 50f, ink, "app"), ink)!!.style
        }
        assertTrue(look(5).bold)
        assertFalse(look(3).bold)
    }
}
