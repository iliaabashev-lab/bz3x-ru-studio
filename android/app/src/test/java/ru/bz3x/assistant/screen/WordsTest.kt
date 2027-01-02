package ru.bz3x.assistant.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.bz3x.assistant.Zh

class WordsTest {
    private val zh = Zh(sequenceOf("座椅\tСиденья", "香氛\tАроматизация", "开启\tВключить", "请稍后\tПодождите", "蓝牙\tBluetooth", "已连接%s\tПодключено: %s", "高\tВысокий"))
    private val learned = Learned { 1_800_000_000_000L }
    private val sounds = mapOf('周' to "zhōu", '杰' to "jié", '伦' to "lún", '月' to "yuè", '亮' to "liàng", '代' to "dài", '表' to "biǎo", '我' to "wǒ", '心' to "xīn")
    private val w = Words(zh, learned) { s -> s.map { sounds[it] ?: "xué" }.joinToString(" ") }
    private val car = "com.gxatek.cockpit.carsettings"
    private val songs = "com.gxatek.cockpit.mediax.localmusic"

    @Test fun readyFirst() {
        assertEquals("Сиденья", w.ru(car, "座椅").text)
        assertTrue(w.ru(car, "座椅").known)
        assertEquals("Подождите", w.ru(songs, "请稍后").text)
        assertFalse(learned.waiting)
    }

    /** Ни одного иероглифа: пока облако не ответило, надпись собрана из известных слов. */
    @Test fun roughUntilCloudAnswers() {
        val r = w.ru(car, "座椅香氛")
        assertEquals("Сиденья ароматизация", r.text)
        assertFalse(r.known)
        assertTrue("облако переведёт как следует", learned.waiting)
        learned.accept(listOf("座椅香氛"), listOf("Аромат сидений"))
        assertEquals("Аромат сидений", w.ru(car, "座椅香氛").text)
        assertEquals("Bluetooth сюэсюэ", w.ru(car, "蓝牙蓝牙学学").text.replace("Bluetooth Bluetooth", "Bluetooth"))
    }

    /** Имена и песни в облако не уходят, пишутся по звучанию. */
    @Test fun namesBySound() {
        assertEquals("Чжоуцзелунь", w.ru(songs, "周杰伦").text)
        assertEquals("Юэ лян дай бяо во синь 2", w.ru(songs, "月亮代表我心2").text)
        assertEquals("«Юэлян», LIVE", w.ru(songs, "《月亮》，LIVE").text)
        assertFalse(learned.waiting)
    }

    @Test fun sentences() {
        assertEquals("Подождите Сиденья Сюэсюэ", w.ru(car, "请稍后。座椅。学学").text.replace(".", ""))
        assertEquals("Сиденья\nАроматизация", w.ru(car, "座椅\n香氛").text)
        for (t in listOf("学".repeat(300), "学".repeat(900), "座椅（学）【高】", "学", "座椅%学", "\u3000学\n\n学")) w.ru(car, t).text.let { assertFalse(it, Zh.has(it) || it.isBlank()) }
        assertEquals(Words.NOTE, w.ru(car, "学".repeat(900)).text)
    }

    @Test fun palladius() {
        for ((p, r) in listOf("běi" to "бэй", "jīng" to "цзин", "shàng" to "шан", "hǎi" to "хай", "xī" to "си", "ān" to "ань", "guǎng" to "гуан", "zhōu" to "чжоу", "qù" to "цюй", "xué" to "сюэ",
            "nǚ" to "нюй", "lüè" to "люэ", "zi" to "цзы", "shì" to "ши", "huí" to "хуэй", "duō" to "до", "yuán" to "юань", "wén" to "вэнь", "xióng" to "сюн", "r" to "р", "chuāng" to "чуан", "jiǔ" to "цзю", "abc" to "abc", "" to ""))
            assertEquals(p, r, Pinyin.ru(p))
    }
}
