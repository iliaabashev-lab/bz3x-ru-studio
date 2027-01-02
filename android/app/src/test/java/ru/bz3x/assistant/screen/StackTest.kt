package ru.bz3x.assistant.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Порядок окон: задний экран переводится вместе с передним, но на передний не заходит. */
class StackTest {
    private val screen = Box(0, 0, 1920, 1080)
    private fun word(text: String, b: Box) = Word(text, b, b, 28f, 33f, b, "app", ru = text)
    private fun app(id: Int, layer: Int, box: Box = screen, focused: Boolean = true, veil: Boolean? = false, seen: Long = 1, words: List<Word> = emptyList(), cards: List<Box> = emptyList(), touch: List<Box> = listOf(box)) =
        Plane(id, layer, Kind.APP, "app", box, focused, touch, cards, veil, words, seen = seen)

    @Test fun minus() {
        val b = Box(0, 0, 100, 100)
        assertEquals(1f, b.seen(emptyList()), 0f)
        assertEquals(0f, b.seen(listOf(Box(-5, -5, 200, 200))), 0f)
        assertEquals(0.75f, b.seen(listOf(Box(0, 0, 50, 50))), 0.001f)
        // Пересечение двух закрывающих окон не вычитается дважды.
        assertEquals(0.5f, b.seen(listOf(Box(0, 0, 50, 60), Box(0, 40, 50, 100))), 0.001f)
        val parts = b.minus(listOf(Box(30, 30, 60, 60)))
        assertEquals(4, parts.size)
        for (x in parts) for (y in parts) if (x !== y) assertFalse(x.hits(y))
        assertEquals(0L, Box(5, 5, 5, 9).area)
    }

    @Test fun bothWindowsAtOnce() {
        val panel = app(2, 5, Box(1200, 0, 1920, 1080), words = listOf(word("空调", Box(1300, 100, 1400, 140))))
        val back = app(1, 1, focused = false, words = listOf(word("设置", Box(100, 100, 200, 140)), word("座椅", Box(1250, 300, 1350, 340)), word("大灯", Box(1150, 500, 1250, 540))))
        val s = Stack.build(listOf(back, panel), emptyList(), emptySet(), screen)
        assertEquals(listOf(2, 1), s.layers.map { it.plane.id })
        assertTrue(s.layers[0].covers.isEmpty())
        val (left, under, half) = s.layers[1].plane.words
        val covers = s.layers[1].covers
        assertEquals(1f, left.ink.seen(covers), 0f)
        assertEquals("под панелью перевода нет", 0f, under.ink.seen(covers), 0f)
        assertEquals("задетая краем видна до границы панели", 0.5f, half.ink.seen(covers), 0.01f)
        for (part in half.ink.minus(covers)) assertFalse(part.hits(panel.box))
    }

    /** Android 11 убирает из списка окно под диалогом. Его надписи остаются, но только вокруг диалога. */
    @Test fun backScreenStaysUnderDialog() {
        val back = app(1, 1, words = listOf(word("设置", Box(100, 100, 200, 140)), word("确定", Box(900, 500, 1000, 540))), seen = 7)
        val dialog = app(9, 3, Box(600, 300, 1320, 780), veil = null, words = listOf(word("取消", Box(700, 700, 800, 740))), seen = 8)
        val s = Stack.build(listOf(dialog), listOf(back), setOf(1, 9), screen)
        assertEquals(listOf(9, 1), s.layers.map { it.plane.id })
        assertFalse(s.layers[0].kept)
        assertTrue(s.layers[1].kept)
        assertEquals(1f, back.words[0].ink.seen(s.layers[1].covers), 0f)
        assertEquals(0f, back.words[1].ink.seen(s.layers[1].covers), 0f)
        assertNull(s.doubt)
        // Второй диалог поверх первого: видны все три.
        val top = app(11, 3, Box(700, 400, 1200, 600), veil = null, seen = 9)
        val three = Stack.build(listOf(top), listOf(back, dialog), setOf(1, 9, 11), screen)
        assertEquals(listOf(11, 9, 1), three.layers.map { it.plane.id })
        assertEquals(listOf(top.box, dialog.box), three.layers[2].covers)
    }

    /** Закрытая панель не всплывает под следующим диалогом, а экран под ним остаётся. */
    @Test fun closedPanelIsForgotten() {
        val home = app(1, 1, focused = false)
        val panel = app(2, 2, Box(1280, 0, 1920, 1080))
        val both = setOf(1, 2)
        // Панель закрыли, впереди экран, который был виден вместе с ней.
        assertEquals(setOf(2), Stack.closed(home, setOf(1), both, mapOf(1 to emptySet(), 2 to setOf(1))))
        // Открылся диалог: оба окна пропали из списка, но закрытыми не считаются.
        assertEquals(emptySet<Int>(), Stack.closed(app(3, 1, Box(560, 320, 1360, 760)), setOf(3), both, mapOf(1 to emptySet(), 2 to setOf(1))))
        // В первый миг диалог виден вместе с экраном под ним: экран от этого закрытым не становится.
        assertEquals(emptySet<Int>(), Stack.closed(app(3, 1, Box(560, 320, 1360, 760)), setOf(3), setOf(1), mapOf(1 to emptySet(), 3 to setOf(1))))
        assertEquals(emptySet<Int>(), Stack.closed(null, setOf(1), both, mapOf(2 to setOf(1))))
        assertEquals(panel.id, 2)
        // Фокус уже уходит к диалогу, но система отдаёт экран, который был под панелью: панели больше нет.
        val apps = mapOf(1 to "app", 2 to "app", 9 to "map")
        assertEquals(setOf(2), Stack.closed(null, setOf(1), both, mapOf(1 to emptySet(), 2 to setOf(1)), apps))
        // Внизу видно окно чужой программы: диалог прячет только свои, экран под ним не закрыт.
        assertEquals(emptySet<Int>(), Stack.closed(app(3, 5, Box(560, 320, 1360, 760)), setOf(3, 9), setOf(1), mapOf(1 to setOf(9)), apps))
    }

    /** Чтение с открытой панелью: надписи под ней берутся из прежнего, но только если экран тот же. */
    @Test fun wordsUnderPanelAreKept() {
        val left = word("座椅", Box(100, 200, 200, 240))
        val right = word("运动", Box(1700, 240, 1760, 280))
        val full = app(1, 1, words = listOf(left, right))
        fun read(vararg w: Word) = Plane(1, 1, Kind.APP, "app", Box(0, 0, 1280, 1080), words = w.toList(), body = screen)
        assertEquals(listOf("座椅", "运动"), Stack.whole(read(left), full).words.map { it.text })
        assertEquals(listOf("座椅", "运动"), Stack.whole(read(left), Stack.whole(read(left), full)).words.map { it.text })
        val other = word("灯光", Box(100, 200, 200, 240))
        assertEquals(listOf("灯光"), Stack.whole(read(other), full).words.map { it.text })
        assertEquals(1, Stack.whole(app(1, 1, words = listOf(left)), full).words.size)

        // Панель открывается: надписи под ней уже спрятаны, а границы экрана ещё прежние. Через миг доходят и границы.
        val past = Past(); val early = past.read(app(1, 1, words = listOf(left)), full, 1_000)
        assertEquals(1, early.words.size)
        val under = past.read(read(left), early, 1_050)
        assertEquals(listOf("座椅", "运动"), under.words.map { it.text })
        // Панель закрыта, но границы ещё прежние: надпись читается снова и не удваивается.
        assertEquals(2, past.read(read(left, right), under, 1_100).words.size)
        // Надпись исчезла с экрана сама, а панель открыли позже: старая надпись не возвращается.
        val late = Past(); val gone = late.read(app(1, 1, words = listOf(left)), full, 1_000)
        assertEquals(1, late.read(read(left), gone, 5_000).words.size)
    }

    /** Панель закрыла правую часть экрана: Android 11 укоротил его границы, но целое окно и надписи под панелью не забыты. */
    @Test fun screenUnderPanelStaysWhole() {
        val whole = app(1, 1, words = listOf(word("运动", Box(1700, 240, 1760, 280))))
        val cut = whole.moved(app(1, 1, Box(0, 0, 1280, 1080)))
        assertEquals(Box(0, 0, 1280, 1080), cut.box)
        assertEquals(screen, cut.body)
        val panel = app(2, 2, Box(1280, 0, 1920, 1080))
        val open = Stack.build(listOf(panel, cut), emptyList(), setOf(1, 2), screen).layers.last()
        assertEquals(0f, open.plane.words[0].ink.seen(open.covers), 0f)
        // Панель закрылась, открылся диалог: надпись видна и помнится.
        val dialog = app(3, 3, Box(560, 320, 1360, 760))
        val back = Stack.build(listOf(dialog), listOf(cut), setOf(1, 3), screen).layers.last()
        assertTrue(back.kept)
        assertEquals(1f, back.plane.words[0].ink.seen(back.covers), 0f)
        // Взгляд только на место панели: остальной экран закрыт.
        val only = Stack.around(panel.box, screen)
        assertEquals(1f, Box(1300, 10, 1900, 1000).seen(only), 0f)
        assertEquals(0f, Box(10, 10, 1200, 1000).seen(only), 0f)
    }

    @Test fun newScreenRemovesOld() {
        val back = app(1, 1, words = listOf(word("设置", Box(100, 100, 200, 140))))
        val next = app(2, 1, veil = false)
        assertEquals(listOf(2), Stack.build(listOf(next), listOf(back), setOf(1, 2), screen).layers.map { it.plane.id })
        // Прежний экран закрыт событием: диалог поверх нового экрана его не возвращает.
        val dialog = app(3, 4, Box(600, 300, 1320, 780), veil = null)
        assertEquals(listOf(3), Stack.build(listOf(dialog), listOf(back), setOf(3), screen).layers.map { it.plane.id })
        // Впереди никого: окно просто закрылось.
        assertTrue(Stack.build(emptyList(), listOf(back), setOf(1), screen).layers.isEmpty())
    }

    /** Окно во весь экран: сначала неизвестно, прозрачное ли оно, и перевод под ним не рисуется. */
    @Test fun fullScreenVeil() {
        val back = app(1, 1, words = listOf(word("设置", Box(100, 100, 200, 140)), word("确定", Box(900, 500, 1000, 540))))
        val card = Box(600, 300, 1320, 780)
        val unknown = app(2, 2, veil = null, cards = listOf(card))
        val first = Stack.build(listOf(unknown), listOf(back), setOf(1, 2), screen)
        assertNotNull(first.doubt)
        assertEquals(listOf(2), first.layers.map { it.plane.id })
        assertEquals(listOf(1), first.lost.map { it.id })
        val clear = Stack.build(listOf(app(2, 2, veil = true, cards = listOf(card))), listOf(back), setOf(1, 2), screen)
        assertNull(clear.doubt)
        assertEquals(listOf(card), clear.layers[1].covers)
        val blank = Stack.build(listOf(app(2, 2, veil = false, cards = listOf(card))), listOf(back), setOf(1, 2), screen)
        assertEquals(1, blank.layers.size)
        assertNull(blank.doubt)
    }

    /** Камера сама переводится, экраны под ней нет; при передаче R остаётся только она и то, что поверх неё. */
    @Test fun cameraAndKeyboard() {
        val back = app(1, 1, words = listOf(word("设置", Box(100, 100, 200, 140))))
        val cam = Plane(5, 9, Kind.CAMERA, "com.autochips.avm", screen, true, words = listOf(word("前", Box(900, 900, 940, 940))))
        val s = Stack.build(listOf(back, cam), emptyList(), emptySet(), screen)
        assertEquals(listOf(5, 1), s.layers.map { it.plane.id })
        assertTrue(s.layers[0].strict.isEmpty())
        assertEquals(listOf(screen), s.layers[1].strict)
        assertEquals(listOf(5), s.backing().map { it.plane.id })
        val tip = app(8, 12, Box(600, 300, 1320, 780))
        assertEquals(listOf(8, 5), Stack.build(listOf(back, cam, tip), emptyList(), emptySet(), screen).backing().map { it.plane.id })
        assertTrue("камера без своего окна", Stack.build(listOf(back), emptyList(), emptySet(), screen).backing().isEmpty())
        val keys = Plane(6, 9, Kind.KEYBOARD, "", Box(0, 700, 1920, 1080))
        val k = Stack.build(listOf(keys, back), emptyList(), emptySet(), screen)
        assertEquals(listOf(keys.box), k.layers.single().strict)
        assertFalse(keys.box.hits(back.words[0].ink))
        // Камера под диалогом прежние надписи тоже не возвращает.
        assertEquals(listOf(5), Stack.build(listOf(cam), listOf(back), setOf(1), screen).layers.map { it.plane.id })
    }

    /** Служебное окно во весь экран принимает касания только в своей полоске: остальное под ним видно. */
    @Test fun systemWindowTouchArea() {
        val bar = Box(0, 980, 1920, 1080)
        val sys = Plane(7, 9, Kind.SYSTEM, "com.gxa.systemui", screen, touch = listOf(bar), cards = listOf(bar))
        val back = app(1, 1, words = listOf(word("设置", Box(100, 100, 200, 140)), word("空调", Box(100, 1000, 200, 1040))))
        val s = Stack.build(listOf(sys, back), emptyList(), emptySet(), screen)
        assertEquals(1f, back.words[0].ink.seen(s.layers[1].covers), 0f)
        assertEquals(0f, back.words[1].ink.seen(s.layers[1].covers), 0f)
        val empty = Plane(8, 9, Kind.SYSTEM, "", screen)
        assertTrue(Stack.mask(empty, screen).isEmpty())
    }
}
