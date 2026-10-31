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
}
