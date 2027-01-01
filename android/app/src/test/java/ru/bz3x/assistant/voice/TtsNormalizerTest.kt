package ru.bz3x.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Образцы общие с облаком: worker/test/tts_cases.tsv. Gradle запускает тесты из android/app. */
class TtsNormalizerTest {
    private val cases = File("../../worker/test/tts_cases.tsv").readLines(Charsets.UTF_8)
        .filter { it.isNotBlank() && !it.startsWith("# ") }.map { it.replace("\\n", "\n").split("\t") }

    @Test fun everyCaseSoundsRight() {
        assertTrue("образцов ${cases.size}", cases.size >= 60)
        val bad = cases.mapNotNull { (raw, want) -> TtsTextNormalizer.spoken(raw).let { if (it == want) null else "$raw\n   ждали $want\n   вышло $it" } }
        assertTrue(bad.joinToString("\n", "\n"), bad.isEmpty())
    }

    @Test fun secondPassChangesNothing() {
        for ((raw, _) in cases) { val once = TtsTextNormalizer.spoken(raw); assertEquals(once, TtsTextNormalizer.spoken(once)) }
    }

    @Test fun noDigitOrMarkupReachesTheVoice() {
        for ((raw, _) in cases) assertTrue(raw, TtsTextNormalizer.spoken(raw).none { it in '0'..'9' || it in "*#`[]|°%₽$" })
    }

    @Test fun strangeInputDoesNotCrash() {
        for (s in listOf("", " ", ".", "()", "-", "+", "°", "1", "99999999999999999999", "0", "00", "1.", "1,", "1.2.3.4", "12:99", "31.02.2026", "45.13.2026", "5-", "-5-", "1e9", "#", "https://", "😀", "1/0", "+7", "2026", "100000000000"))
            TtsTextNormalizer.spoken(s)
        assertEquals("", TtsTextNormalizer.spoken("🌞"))
    }
}
