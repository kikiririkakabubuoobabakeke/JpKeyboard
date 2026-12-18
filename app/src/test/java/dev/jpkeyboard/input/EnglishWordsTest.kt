package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Test

class EnglishWordsTest {
    private val dict = EnglishWords.load(
        """
        Hel	10
        held	158
        hello	120
        help	200
        helpful	150
        iPhone	100
        the	222
        then	180
        there	190
        """.trimIndent().replace("        ", "").byteInputStream(),
    )

    @Test fun completesByFrequency() {
        assertEquals(listOf("help", "held", "helpful"), dict.complete("hel", 3))
        // 打った語そのものは出さない
        assertEquals(listOf("there", "then"), dict.complete("the", 5))
    }

    @Test fun followsTypedCase() {
        assertEquals(listOf("Help", "Held"), dict.complete("Hel", 2))
        assertEquals(listOf("HELP", "HELD"), dict.complete("HEL", 2))
        // 固有名詞の大文字は残す。大文字・小文字だけ違う語も出す
        assertEquals(listOf("iPhone"), dict.complete("iphone", 3))
        assertEquals(listOf("iPhone"), dict.complete("iph", 3))
    }

    @Test fun currentWordBeforeCursor() {
        assertEquals("hel", EnglishWords.currentWord("Say hel"))
        assertEquals("don't", EnglishWords.currentWord("I don't"))
        assertEquals("", EnglishWords.currentWord("Hello "))
        assertEquals("quote", EnglishWords.currentWord("say 'quote"))
        assertEquals("", EnglishWords.currentWord("日本語"))
    }

    @Test fun japaneseAfterCursorIsNotPartOfWord() {
        // 日本語の文の途中で英単語を打つときは予測を出す。英単語の途中なら出さない
        assertEquals(false, EnglishWords.continuesWord("です"))
        assertEquals(false, EnglishWords.continuesWord(" world"))
        assertEquals(false, EnglishWords.continuesWord(""))
        assertEquals(true, EnglishWords.continuesWord("lo"))
    }

    @Test fun handlesMixedCaseAndNonAsciiUtf8Words() {
        val raw = listOf(
            "cafe\t180",
            "café\t200",
            "Café\t150",
            "cafeteria\t120",
            "Éclair\t90",
            "GitHub\t210",
            "github\t50",
            "naïve\t110",
            "résumé\t130",
        ).sortedWith(compareBy({ it.substringBefore('\t').lowercase() }, { it.substringBefore('\t') }))
            .joinToString("\r\n") // CRLF & no trailing newline
        val d = EnglishWords.load(raw.toByteArray(Charsets.UTF_8).inputStream())
        assertEquals(9, d.size)
        assertEquals(listOf("café", "cafe", "Café", "cafeteria"), d.complete("caf", 4))
        assertEquals(listOf("café"), d.complete("caf", 1))
        assertEquals(listOf("Café"), d.complete("café", 2))
        assertEquals(listOf("Éclair"), d.complete("écl", 2))
        assertEquals(listOf("Éclair"), d.complete("Écl", 2))
        assertEquals(listOf("GitHub", "github"), d.complete("gith", 2))
        assertEquals(listOf("GitHub"), d.complete("github", 2))
        assertEquals(listOf("naïve"), d.complete("naï", 2))
        assertEquals(listOf("résumé"), d.complete("rés", 2))
    }

    @Test fun skipsMalformedLinesAndClampsFreq() {
        val raw = "\n\t10\nbadline\nalpha\t999\nbeta\tbad\ngamma\t100"
        val d = EnglishWords.load(raw.toByteArray(Charsets.UTF_8).inputStream())
        assertEquals(3, d.size)
        assertEquals(listOf("alpha"), d.complete("a", 5))
        assertEquals(listOf("beta"), d.complete("b", 5))
        assertEquals(listOf("gamma"), d.complete("g", 5))
    }
}
